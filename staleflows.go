package hydra

import (
	"encoding/binary"
	"net"
	"sync"
	"sync/atomic"
	"time"
)

// Патч 88: «зависание после перезапуска туннеля». После RESET / смены сети / лечения ядро поднимается заново,
// а соединения приложений, начатые ДО этого, уже мертвы (на стороне Cloudflare состояния нет). Приложение об этом
// не узнаёт: смена VPN→VPN не считается сменой сети (Chromium/Cronet в YouTube её игнорирует), поэтому оно ждёт
// таймаутов минутами, а ползунок «лечит» только потому, что на миг показывает приложению смену сети.
// Здесь делаем то же самое сразу: на пакет TCP от соединения, начала которого (SYN) этот запуск ядра не видел,
// приложению уходит RST — оно тут же открывает новое соединение. QUIC (UDP/443) в первые секунды получает
// «порт недоступен» и уходит на TCP (так же, как при включённой блокировке QUIC).
const (
	staleQuicGrace = 8 * time.Second
	staleMaxSeen   = 30000
)

type staleKey struct {
	src, dst [4]byte
	sp, dp   uint16
}

type staleGuard struct {
	mu       sync.Mutex
	start    time.Time
	seen     map[staleKey]struct{}
	rstAt    map[staleKey]time.Time
	disabled bool
	kill     map[[4]byte]*killRule // патч 127: сброс соединений одного больного сервиса
}

type killRule struct {
	until time.Time
	fresh map[staleKey]bool // соединения, открытые уже после сброса, не трогаем
}

// killDst — 20 секунд сбрасывать прежние соединения с этими адресами; остальные не трогаются.
func (g *staleGuard) killDst(ips [][4]byte) {
	g.mu.Lock()
	defer g.mu.Unlock()
	if g.kill == nil {
		g.kill = map[[4]byte]*killRule{}
	}
	now := time.Now()
	for ip, r := range g.kill {
		if now.After(r.until) {
			delete(g.kill, ip)
		}
	}
	for _, ip := range ips {
		g.kill[ip] = &killRule{until: now.Add(20 * time.Second), fresh: map[staleKey]bool{}}
	}
}

func (g *staleGuard) killed(p []byte, ihl int, now time.Time) []byte {
	var dst [4]byte
	copy(dst[:], p[16:20])
	r := g.kill[dst]
	if r == nil || now.After(r.until) {
		return nil
	}
	if p[9] == 17 {
		if binary.BigEndian.Uint16(p[ihl+2:]) == 443 && now.Sub(r.until.Add(-20*time.Second)) < staleQuicGrace {
			return buildICMPv4Unreach(p)
		}
		return nil
	}
	if p[9] != 6 || len(p) < ihl+20 {
		return nil
	}
	t := p[ihl:]
	k := staleKey{dst: dst, sp: binary.BigEndian.Uint16(t[0:]), dp: binary.BigEndian.Uint16(t[2:])}
	copy(k.src[:], p[12:16])
	if t[13]&0x02 != 0 {
		r.fresh[k] = true
		return nil
	}
	if r.fresh[k] || t[13]&0x04 != 0 {
		return nil
	}
	return buildStaleRST(p, ihl)
}

var (
	staleRSTCount  uint64
	staleQUICCount uint64
)

// reset забывает «известные» соединения: все соединения приложений снова считаются старыми и получают RST
// (так же, как после перезапуска ядра), а QUIC первые секунды получает «порт недоступен».
func (g *staleGuard) reset() {
	g.mu.Lock()
	g.start = time.Time{}
	g.seen = nil
	g.rstAt = nil
	g.disabled = false
	g.mu.Unlock()
}

func (g *staleGuard) check(p []byte) []byte {
	if len(p) < 40 || p[0]>>4 != 4 {
		return nil
	}
	ihl := int(p[0]&0x0f) * 4
	if ihl < 20 || len(p) < ihl+8 {
		return nil
	}
	if binary.BigEndian.Uint16(p[6:8])&0x3fff != 0 { // фрагменты не трогаем
		return nil
	}
	g.mu.Lock()
	defer g.mu.Unlock()
	if len(g.kill) > 0 {
		if r := g.killed(p, ihl, time.Now()); r != nil {
			return r
		}
	}
	if g.disabled {
		return nil
	}
	now := time.Now()
	if g.start.IsZero() {
		g.start = now
		g.seen = map[staleKey]struct{}{}
		g.rstAt = map[staleKey]time.Time{}
	}
	switch p[9] {
	case 17: // UDP
		if now.Sub(g.start) < staleQuicGrace && binary.BigEndian.Uint16(p[ihl+2:]) == 443 {
			if r := buildICMPv4Unreach(p); r != nil {
				atomic.AddUint64(&staleQUICCount, 1)
				return r
			}
		}
		return nil
	case 6: // TCP
		if len(p) < ihl+20 {
			return nil
		}
		t := p[ihl:]
		var k staleKey
		copy(k.src[:], p[12:16])
		copy(k.dst[:], p[16:20])
		k.sp = binary.BigEndian.Uint16(t[0:])
		k.dp = binary.BigEndian.Uint16(t[2:])
		fl := t[13]
		if fl&0x04 != 0 { // RST от приложения
			delete(g.seen, k)
			return nil
		}
		if fl&0x02 != 0 { // SYN: новое соединение этого запуска
			if len(g.seen) >= staleMaxSeen { // таблица переполнена — безопаснее отключить защиту, чем сбрасывать живое
				g.disabled = true
				g.seen = nil
				return nil
			}
			g.seen[k] = struct{}{}
			return nil
		}
		if _, ok := g.seen[k]; ok {
			if fl&0x01 != 0 { // FIN: соединение закрывается
				delete(g.seen, k)
			}
			return nil
		}
		// начала этого соединения мы не видели — оно из прошлого запуска и мертво
		if t0, ok := g.rstAt[k]; ok && now.Sub(t0) < 400*time.Millisecond {
			return nil
		}
		if len(g.rstAt) > 4096 {
			g.rstAt = map[staleKey]time.Time{}
		}
		g.rstAt[k] = now
		if r := buildStaleRST(p, ihl); r != nil {
			atomic.AddUint64(&staleRSTCount, 1)
			return r
		}
	}
	return nil
}

// buildStaleRST — RST в ответ на пакет мёртвого соединения (от имени сервера).
func buildStaleRST(pkt []byte, ihl int) []byte {
	t := pkt[ihl:]
	thl := int(t[12]>>4) * 4
	total := int(binary.BigEndian.Uint16(pkt[2:4]))
	if thl < 20 || total > len(pkt) {
		total = len(pkt)
	}
	payload := total - ihl - thl
	if payload < 0 {
		payload = 0
	}
	p := make([]byte, 40)
	p[0] = 0x45
	binary.BigEndian.PutUint16(p[2:], 40)
	binary.BigEndian.PutUint16(p[6:], 0x4000)
	p[8] = 64
	p[9] = 6
	copy(p[12:16], pkt[16:20])
	copy(p[16:20], pkt[12:16])
	binary.BigEndian.PutUint16(p[10:], ipChecksum(p[:20]))
	r := p[20:]
	copy(r[0:2], t[2:4]) // порт сервера
	copy(r[2:4], t[0:2]) // порт приложения
	r[12] = 5 << 4
	if t[13]&0x10 != 0 { // у пакета есть ACK: RST с seq = его ack
		copy(r[4:8], t[8:12])
		r[13] = 0x04
	} else {
		seq := binary.BigEndian.Uint32(t[4:])
		if t[13]&0x01 != 0 { // FIN занимает один номер
			payload++
		}
		binary.BigEndian.PutUint32(r[8:], seq+uint32(payload))
		r[13] = 0x14
	}
	binary.BigEndian.PutUint16(r[16:], tcpChecksum(net.IP(pkt[16:20]), net.IP(pkt[12:16]), r))
	return p
}
