package hydra

import (
	"context"
	crand "crypto/rand"
	"encoding/binary"
	"errors"
	"fmt"
	"math/rand"
	"net"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Патч 39: media-check по-настоящему.
//
// Раньше «YouTube ✔» означало только «пришёл SYN-ACK». Но при живом SYN видео часто не идёт:
// крупные пакеты теряются (MTU/сессия WireGuard умерла), DPI режет TLS по SNI, поток умирает после
// рукопожатия. Здесь через тот же туннель делается настоящее начало TLS-сессии: SYN → ACK+ClientHello
// (SNI = googlevideo/ytimg) → ждём ответ сервера (ServerHello + сертификаты, это несколько КБ,
// то есть минимум два сегмента). Пришли данные — медиа-канал двусторонне живой и пропускает
// сегменты полного размера; не пришли — «ролики не пойдут», даже если TCP открывается.

// Сколько байт ответа сервера считаем доказательством живого канала: больше одного сегмента (MSS 1240).
const tlsProbeWant = 1400

// Размер ClientHello с padding: TCP-сегмент ≈1240 байт вместе с заголовками при MTU туннеля 1280.
const probeHelloSize = 1200

type tcpSeg struct {
	seq, ack uint32
	flags    byte
	payload  int
	po       int // смещение начала полезной нагрузки в пакете
}

// parseTCPFrom разбирает IPv4-TCP пакет от from:fport к нам на dport.
func parseTCPFrom(pkt []byte, from net.IP, fport, dport uint16) (tcpSeg, bool) {
	if len(pkt) < 40 || pkt[0]>>4 != 4 || pkt[9] != 6 {
		return tcpSeg{}, false
	}
	ihl := int(pkt[0]&0x0f) * 4
	if ihl < 20 || len(pkt) < ihl+20 || !net.IP(pkt[12:16]).Equal(from) {
		return tcpSeg{}, false
	}
	total := int(binary.BigEndian.Uint16(pkt[2:]))
	if total > len(pkt) || total < ihl+20 {
		total = len(pkt)
	}
	t := pkt[ihl:total]
	if len(t) < 20 {
		return tcpSeg{}, false
	}
	if binary.BigEndian.Uint16(t[0:]) != fport || binary.BigEndian.Uint16(t[2:]) != dport {
		return tcpSeg{}, false
	}
	off := int(t[12]>>4) * 4
	if off < 20 || off > len(t) {
		return tcpSeg{}, false
	}
	return tcpSeg{
		seq:     binary.BigEndian.Uint32(t[4:]),
		ack:     binary.BigEndian.Uint32(t[8:]),
		flags:   t[13],
		payload: len(t) - off,
		po:      ihl + off,
	}, true
}

// buildTCPData строит TCP-сегмент с полезной нагрузкой (без опций).
func buildTCPData(src, dst net.IP, sport, dport uint16, seq, ack uint32, flags byte, id uint16, payload []byte) []byte {
	s4, d4 := src.To4(), dst.To4()
	if s4 == nil || d4 == nil {
		return nil
	}
	total := 20 + 20 + len(payload)
	p := make([]byte, total)
	p[0] = 0x45
	binary.BigEndian.PutUint16(p[2:], uint16(total))
	binary.BigEndian.PutUint16(p[4:], id)
	binary.BigEndian.PutUint16(p[6:], 0x4000)
	p[8] = 64
	p[9] = 6
	copy(p[12:16], s4)
	copy(p[16:20], d4)
	binary.BigEndian.PutUint16(p[10:], ipChecksum(p[:20]))
	t := p[20:]
	binary.BigEndian.PutUint16(t[0:], sport)
	binary.BigEndian.PutUint16(t[2:], dport)
	binary.BigEndian.PutUint32(t[4:], seq)
	binary.BigEndian.PutUint32(t[8:], ack)
	t[12] = 5 << 4
	t[13] = flags
	binary.BigEndian.PutUint16(t[14:], 65535)
	copy(t[20:], payload)
	binary.BigEndian.PutUint16(t[16:], tcpChecksum(s4, d4, t))
	return p
}

// probeClientHello — минимальный, но настоящий TLS 1.3 ClientHello с заданным SNI.
// Открытый ключ x25519 случайный: сервер ответит ServerHello (любые 32 байта — допустимая точка).
func probeClientHello(sni string) []byte {
	var rnd [96]byte
	_, _ = crand.Read(rnd[:])
	random, sid, key := rnd[0:32], rnd[32:64], rnd[64:96]
	n := len(sni)
	var ext []byte
	// server_name
	ext = append(ext, 0x00, 0x00, byte((n+5)>>8), byte(n+5), byte((n+3)>>8), byte(n+3), 0x00, byte(n>>8), byte(n))
	ext = append(ext, sni...)
	// supported_groups: x25519, secp256r1
	ext = append(ext, 0x00, 0x0a, 0x00, 0x06, 0x00, 0x04, 0x00, 0x1d, 0x00, 0x17)
	// signature_algorithms
	ext = append(ext, 0x00, 0x0d, 0x00, 0x0a, 0x00, 0x08, 0x04, 0x03, 0x08, 0x04, 0x04, 0x01, 0x05, 0x03)
	// supported_versions: TLS 1.3, TLS 1.2
	ext = append(ext, 0x00, 0x2b, 0x00, 0x05, 0x04, 0x03, 0x04, 0x03, 0x03)
	// key_share: x25519
	ext = append(ext, 0x00, 0x33, 0x00, 0x26, 0x00, 0x24, 0x00, 0x1d, 0x00, 0x20)
	ext = append(ext, key...)

	build := func(pad int) []byte {
		e := ext
		if pad >= 0 {
			// padding (RFC 7685): добиваем ClientHello почти до полного размера, чтобы проверить и крупные пакеты
			// В ОБРАТНУЮ сторону (раньше уходил маленький пакет, и дыру по MTU вверх проба не видела)
			e = append(append([]byte(nil), ext...), 0x00, 0x15, byte(pad>>8), byte(pad))
			e = append(e, make([]byte, pad)...)
		}
		body := []byte{0x03, 0x03}
		body = append(body, random...)
		body = append(body, 32)
		body = append(body, sid...)
		body = append(body, 0x00, 0x0e, 0x13, 0x01, 0x13, 0x02, 0x13, 0x03, 0xc0, 0x2b, 0xc0, 0x2f, 0xcc, 0xa9, 0xcc, 0xa8)
		body = append(body, 0x01, 0x00)
		body = append(body, byte(len(e)>>8), byte(len(e)))
		body = append(body, e...)
		hs := []byte{0x01, byte(len(body) >> 16), byte(len(body) >> 8), byte(len(body))}
		hs = append(hs, body...)
		rec := []byte{0x16, 0x03, 0x01, byte(len(hs) >> 8), byte(len(hs))}
		return append(rec, hs...)
	}
	hello := build(-1)
	if len(hello) < probeHelloSize-4 {
		hello = build(probeHelloSize - len(hello) - 4)
	}
	return hello
}

// tlsProbe — состояние одной TLS-пробы; пакеты из туннеля попадают сюда через attemptDev.WritePacket.
type tlsProbe struct {
	mu     sync.Mutex
	dst    net.IP
	dport  uint16
	sport  uint16
	isn    uint32
	srvISN uint32
	synack bool
	rst    bool
	head   [6]byte // первые байты ответа сервера: заголовок TLS-записи и тип рукопожатия (патч 47)
	haveHd bool
	segs   map[uint32]int
	ackc   chan struct{}
	datac  chan struct{}
}

// feed забирает пакет, если он относится к пробе (тогда он не уходит в приложения).
func (p *tlsProbe) feed(pkt []byte) bool {
	sg, ok := parseTCPFrom(pkt, p.dst, p.dport, p.sport)
	if !ok {
		return false
	}
	p.mu.Lock()
	defer p.mu.Unlock()
	if sg.flags&0x12 == 0x12 {
		if sg.ack == p.isn+1 && !p.synack {
			p.synack = true
			p.srvISN = sg.seq
			select {
			case p.ackc <- struct{}{}:
			default:
			}
		}
		return true
	}
	if sg.flags&0x04 != 0 {
		p.rst = true
		select {
		case p.datac <- struct{}{}:
		default:
		}
		return true
	}
	if sg.payload > 0 {
		p.segs[sg.seq] = sg.payload
		if p.synack && sg.seq == p.srvISN+1 && sg.payload >= 6 && len(pkt) >= sg.po+6 {
			copy(p.head[:], pkt[sg.po:sg.po+6])
			p.haveHd = true
		}
		select {
		case p.datac <- struct{}{}:
		default:
		}
	}
	return true
}

// state: сколько байт ответа получено БЕЗ ПРОПУСКОВ с начала потока сервера (патч 47: раньше считалась сумма любых сегментов,
// и дыры в потоке засчитывались как успех).
func (p *tlsProbe) state() (total int, rst bool) {
	p.mu.Lock()
	defer p.mu.Unlock()
	next := p.srvISN + 1
	for {
		n, ok := p.segs[next]
		if !ok {
			break
		}
		total += n
		next += uint32(n)
	}
	return total, p.rst
}

// kind: чем начинается ответ сервера: "hello" (ServerHello), "alert" (TLS-alert), "other" (не TLS: страница блокировки,
// подмена), "" (начала потока ещё нет).
func (p *tlsProbe) kind() string {
	p.mu.Lock()
	defer p.mu.Unlock()
	if !p.haveHd {
		return ""
	}
	h := p.head
	switch {
	case h[0] == 0x16 && h[1] == 0x03 && h[5] == 0x02:
		return "hello"
	case h[0] == 0x15 && h[1] == 0x03:
		return "alert"
	}
	return "other"
}

// tlsProbeTo: настоящее начало TLS-сессии к dst:443 через эту карту. Возвращает время до первых данных,
// сколько байт ответа пришло и ошибку, если данных меньше tlsProbeWant.
func (d *attemptDev) tlsProbeTo(ctx context.Context, dst net.IP, sni string, timeout time.Duration) (time.Duration, int, error) {
	d.tcpMu.Lock()
	defer d.tcpMu.Unlock()
	e := d.e
	p := &tlsProbe{
		dst:   dst,
		dport: 443,
		sport: uint16(41000 + rand.Intn(20000)),
		isn:   rand.Uint32(),
		segs:  map[uint32]int{},
		ackc:  make(chan struct{}, 1),
		datac: make(chan struct{}, 1),
	}
	d.tlsp.Store(p)
	defer d.tlsp.Store(nil)
	nid := func() uint16 { return uint16(atomic.AddUint32(&e.nextID, 1)) }
	push := func(pkt []byte) error {
		if pkt == nil {
			return errors.New("нет IPv4-адреса туннеля")
		}
		select {
		case d.probeQ <- pkt:
			return nil
		case <-time.After(400 * time.Millisecond): // патч 44: очередь забита — ждём, а не считаем сервис мёртвым
			return errors.New("очередь проб переполнена")
		case <-ctx.Done():
			return ctx.Err()
		}
	}
	t0 := time.Now()
	if err := push(BuildTCPSynTo(e.cfg.LocalIP, dst, p.sport, 443, p.isn, nid())); err != nil {
		return 0, 0, err
	}
	deadline := time.After(timeout)
	retry := time.After(timeout / 4)
	// 1) ждём SYN-ACK (один повтор SYN)
	for done := false; !done; {
		select {
		case <-p.ackc:
			done = true
		case <-retry:
			retry = nil
			_ = push(BuildTCPSynTo(e.cfg.LocalIP, dst, p.sport, 443, p.isn, nid()))
		case <-deadline:
			return 0, 0, errors.New("нет SYN-ACK")
		case <-ctx.Done():
			return 0, 0, ctx.Err()
		}
	}
	// 2) ACK + ClientHello одним сегментом
	hello := probeClientHello(sni)
	sendHello := func() {
		_ = push(buildTCPData(e.cfg.LocalIP, dst, p.sport, 443, p.isn+1, p.srvISN+1, 0x18, nid(), hello))
	}
	sendHello()
	defer func() {
		if rst := BuildTCPRstTo(e.cfg.LocalIP, dst, p.sport, 443, p.isn+1+uint32(len(hello)), nid()); rst != nil {
			_ = push(rst)
		}
	}()
	resend := time.After(1500 * time.Millisecond)
	for {
		total, rst := p.state()
		k := p.kind()
		if k == "alert" && total >= 7 {
			return time.Since(t0), total, nil // сервер ответил TLS-alert: путь живой, данные идут
		}
		if total >= tlsProbeWant {
			if k == "other" {
				return 0, total, errors.New("ответ не похож на TLS (страница блокировки или подмена)")
			}
			return time.Since(t0), total, nil
		}
		if rst && total == 0 {
			return 0, 0, errors.New("сервер сбросил соединение после ClientHello (RST): похоже на фильтрацию по SNI")
		}
		select {
		case <-p.datac:
		case <-resend:
			resend = nil
			if t, _ := p.state(); t == 0 {
				sendHello()
			}
		case <-deadline:
			total, _ = p.state()
			if total == 0 {
				return 0, 0, errors.New("SYN-ACK есть, но на ClientHello ничего не пришло: данные через путь не идут")
			}
			return 0, total, fmt.Errorf("пришло лишь %d Б ответа (нужно ≥%d): крупные пакеты теряются", total, tlsProbeWant)
		case <-ctx.Done():
			return 0, 0, ctx.Err()
		}
	}
}

// mediaPathOK проверяет медиа-путь YouTube данными: хотя бы один из хостов должен отдать TLS-ответ.
// Единичный сбой DNS или потерю пакета не считаем отказом (по две попытки на DNS и на TLS).
func (d *attemptDev) mediaPathOK(ctx context.Context, hosts ...string) (bool, string) {
	var notes []string
	for _, h := range hosts {
		if ctx.Err() != nil {
			return false, "прервано"
		}
		ip, err := d.resolveA(ctx, h, 2*time.Second)
		if err != nil && ctx.Err() == nil {
			ip, err = d.resolveA(ctx, h, 2*time.Second)
		}
		if err != nil {
			notes = append(notes, h+": "+err.Error())
			continue
		}
		var lastErr error
		for try := 0; try < 2; try++ {
			rtt, n, perr := d.tlsProbeTo(ctx, ip, h, 3500*time.Millisecond)
			if perr == nil {
				return true, fmt.Sprintf("%s → %s: TLS %d Б за %d мс", h, ip, n, rtt.Milliseconds())
			}
			lastErr = perr
			if ctx.Err() != nil {
				return false, "прервано"
			}
			time.Sleep(400 * time.Millisecond)
		}
		notes = append(notes, fmt.Sprintf("%s → %s: %v", h, ip, lastErr))
	}
	return false, strings.Join(notes, "; ")
}
