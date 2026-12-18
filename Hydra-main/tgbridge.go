// Патч 74: «Мост Telegram» — локальный MTProto-прокси на 127.0.0.1.
// Telegram подключается к нему, а мост несёт трафик до дата-центров через WebSocket
// веб-версии Telegram (kwsN.web.telegram.org/apiws), запасной путь — прямой TCP.
// Сквозное шифрование MTProto не снимается. Туннель, стратегии и YouTube не затрагиваются.
//
// Режимы (SetTGBridgeMode):
//   "through" — WebSocket, при неудаче прямой TCP до DC (через текущий туннель).
//   "ws_only" — только WebSocket (агрессивнее, больше хостов/таймауты), без TCP-fallback.
//   "auto"    — как through, но с более подробным статусом и повторными попытками WS.
//
// Протокол — по открытому проекту Flowseal/tg-ws-proxy (MIT).
package hydra

import (
	"context"
	"bufio"
	"crypto/aes"
	"crypto/cipher"
	"crypto/rand"
	"crypto/sha256"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"encoding/hex"
	"errors"
	"fmt"
	"io"
	"net"
	"net/http"
	"strings"
	"sync"
	"sync/atomic"
	"syscall"
	"time"
)

// TGBridgePort — предпочтительный порт моста на 127.0.0.1.
const TGBridgePort = 1449

const (
	tgbWebIP    = "149.154.167.220"
	tgbMaxFrame = 32 << 20
)

// Патч 92: свои Cloudflare Workers как приоритетный путь для WebSocket-моста.
// Можно добавить несколько. Ходят только по hostname (не через tgbWebIP).
var tgbCFWorkers = []string{
	"hydra-ws.evgehae-cff.workers.dev",
}

var tgbDCIP = map[int]string{
	1: "149.154.175.50",
	2: "149.154.167.51",
	3: "149.154.175.100",
	4: "149.154.167.91",
	5: "91.108.56.130",
}

// Порты, которые пробуем, если 1449 занят.
var tgbPorts = []int{1449, 1450, 1080, 9050, 10808}

var tgb struct {
	mu      sync.Mutex
	ln      net.Listener
	port    int
	secret  string
	mode    string // through | ws_only | auto
	conns   map[net.Conn]struct{}
	skip    map[string]time.Time // WebSocket временно не пробуем (dc|media)
	said    map[string]string    // какой путь уже записан в журнал
	lastPath string
	lastErr  string
	started  time.Time
	active   int32 // atomic count of client connections
}

// TGBBindFD — если задан, вызывается на fd исходящего сокета моста до connect.
// На Android: привязать fd к VPN Network, чтобы мост шёл через туннель (приложение исключено из VPN).
var TGBBindFD func(fd int) bool

// SetTGBridgeMode задаёт режим: "through", "ws_only", "auto". Пустая строка = through.
func SetTGBridgeMode(m string) {
	m = strings.ToLower(strings.TrimSpace(m))
	switch m {
	case "ws_only", "ws", "websocket":
		m = "ws_only"
	case "auto":
		m = "auto"
	default:
		m = "through"
	}
	tgb.mu.Lock()
	tgb.mode = m
	tgb.mu.Unlock()
}

// TGBridgePortActual возвращает порт, на котором сейчас слушает мост (0 — не запущен).
func TGBridgePortActual() int {
	tgb.mu.Lock()
	defer tgb.mu.Unlock()
	if tgb.ln == nil {
		return 0
	}
	return tgb.port
}

// TGBridgeStatus — короткая строка для UI/диагностики.
func TGBridgeStatus() string {
	tgb.mu.Lock()
	defer tgb.mu.Unlock()
	if tgb.ln == nil {
		return "выключен"
	}
	mode := tgb.mode
	if mode == "" {
		mode = "through"
	}
	n := atomic.LoadInt32(&tgb.active)
	s := fmt.Sprintf("слушает 127.0.0.1:%d · %s · соединений %d", tgb.port, mode, n)
	if tgb.lastPath != "" {
		s += " · " + tgb.lastPath
	}
	if tgb.lastErr != "" && n == 0 {
		s += " · " + tgb.lastErr
	}
	return s
}

// StartTGBridge запускает мост. secretHex — 32 hex-символа (без префикса dd).
func StartTGBridge(secretHex string) error {
	secret, err := hex.DecodeString(secretHex)
	if err != nil || len(secret) != 16 {
		return errors.New("секрет моста должен быть из 32 hex-символов")
	}
	tgb.mu.Lock()
	same := tgb.ln != nil && tgb.secret == secretHex
	tgb.mu.Unlock()
	if same {
		return nil
	}
	StopTGBridge()

	var ln net.Listener
	var port int
	var lastErr error
	for _, p := range tgbPorts {
		l, err := net.Listen("tcp", fmt.Sprintf("127.0.0.1:%d", p))
		if err == nil {
			ln = l
			port = p
			break
		}
		lastErr = err
	}
	if ln == nil {
		Logf("✘ мост Telegram: все порты заняты: %v", lastErr)
		return fmt.Errorf("порты заняты: %v", lastErr)
	}

	tgb.mu.Lock()
	tgb.ln = ln
	tgb.port = port
	tgb.secret = secretHex
	if tgb.mode == "" {
		tgb.mode = "through"
	}
	tgb.conns = map[net.Conn]struct{}{}
	tgb.skip = map[string]time.Time{}
	tgb.said = map[string]string{}
	tgb.lastPath = ""
	tgb.lastErr = ""
	tgb.started = time.Now()
	tgb.mu.Unlock()
	atomic.StoreInt32(&tgb.active, 0)

	Logf("✈ мост Telegram слушает 127.0.0.1:%d (режим %s)", port, tgb.mode)
	go func() {
		defer recoverLog()
		for {
			c, err := ln.Accept()
			if err != nil {
				return
			}
			go tgbHandle(c, secret)
		}
	}()
	return nil
}

// StopTGBridge останавливает мост и рвёт его соединения.
func StopTGBridge() {
	tgb.mu.Lock()
	defer tgb.mu.Unlock()
	if tgb.ln == nil {
		return
	}
	_ = tgb.ln.Close()
	tgb.ln = nil
	tgb.port = 0
	for c := range tgb.conns {
		_ = c.Close()
	}
	tgb.conns = nil
	atomic.StoreInt32(&tgb.active, 0)
	Logf("мост Telegram остановлен")
}

func tgbTrack(c net.Conn) bool {
	tgb.mu.Lock()
	defer tgb.mu.Unlock()
	if tgb.conns == nil {
		return false
	}
	tgb.conns[c] = struct{}{}
	return true
}

func tgbDrop(c net.Conn) {
	tgb.mu.Lock()
	defer tgb.mu.Unlock()
	if tgb.conns != nil {
		delete(tgb.conns, c)
	}
	_ = c.Close()
}

func tgbSay(key, what string) {
	tgb.mu.Lock()
	prev := tgb.said[key]
	tgb.said[key] = what
	tgb.lastPath = key + ": " + what
	if strings.Contains(what, "✘") || strings.Contains(what, "не ") {
		tgb.lastErr = what
	} else {
		tgb.lastErr = ""
	}
	tgb.mu.Unlock()
	if prev != what {
		Logf("мост TG %s — %s", key, what)
	}
}

func tgbCTR(key, iv []byte) (cipher.Stream, error) {
	block, err := aes.NewCipher(key)
	if err != nil {
		return nil, err
	}
	return cipher.NewCTR(block, iv), nil
}

func tgbReverse(b []byte) []byte {
	out := make([]byte, len(b))
	for i := range b {
		out[len(b)-1-i] = b[i]
	}
	return out
}

type tgbClient struct {
	dec, enc cipher.Stream
	tag      []byte
	dcIdx    int16
}

func tgbParseInit(init, secret []byte) (*tgbClient, error) {
	if len(init) != 64 {
		return nil, errors.New("короткое рукопожатие")
	}
	key := func(pre []byte) []byte {
		h := sha256.New()
		h.Write(pre)
		h.Write(secret)
		return h.Sum(nil)
	}
	dec, err := tgbCTR(key(init[8:40]), init[40:56])
	if err != nil {
		return nil, err
	}
	rev := tgbReverse(init[8:56])
	enc, err := tgbCTR(key(rev[:32]), rev[32:])
	if err != nil {
		return nil, err
	}
	plain := make([]byte, 64)
	dec.XORKeyStream(plain, init)
	tag := append([]byte(nil), plain[56:60]...)
	if tag[0] != tag[1] || tag[0] != tag[2] || tag[0] != tag[3] || (tag[0] != 0xef && tag[0] != 0xee && tag[0] != 0xdd) {
		return nil, errors.New("неверный секрет или протокол")
	}
	return &tgbClient{dec: dec, enc: enc, tag: tag, dcIdx: int16(binary.LittleEndian.Uint16(plain[60:62]))}, nil
}

// tgbRelayInit строит рукопожатие в сторону Telegram.
func tgbRelayInit(tag []byte, dcIdx int16) (init []byte, enc, dec cipher.Stream, err error) {
	init = make([]byte, 64)
	for {
		if _, err = rand.Read(init); err != nil {
			return nil, nil, nil, err
		}
		first := binary.LittleEndian.Uint32(init[0:4])
		bad := init[0] == 0xef ||
			first == 0x44414548 || // HEAD
			first == 0x54534f50 || // POST
			first == 0x20544547 || // GET
			first == 0xeeeeeeee || first == 0xdddddddd || first == 0x02010316 ||
			binary.LittleEndian.Uint32(init[4:8]) == 0
		if !bad {
			break
		}
	}
	if enc, err = tgbCTR(init[8:40], init[40:56]); err != nil {
		return nil, nil, nil, err
	}
	rev := tgbReverse(init[8:56])
	if dec, err = tgbCTR(rev[:32], rev[32:]); err != nil {
		return nil, nil, nil, err
	}
	var tail [8]byte
	copy(tail[:4], tag)
	binary.LittleEndian.PutUint16(tail[4:6], uint16(dcIdx))
	if _, err = rand.Read(tail[6:]); err != nil {
		return nil, nil, nil, err
	}
	ct := make([]byte, 64)
	enc.XORKeyStream(ct, init)
	for i := 0; i < 8; i++ {
		init[56+i] = tail[i] ^ ct[56+i] ^ init[56+i]
	}
	return init, enc, dec, nil
}

// tgbPacketLen — длина первого пакета MTProto вместе с заголовком; 0 — данных пока мало.
func tgbPacketLen(tag byte, b []byte) int {
	if len(b) == 0 {
		return 0
	}
	var n int
	if tag == 0xef {
		if b[0]&0x7f == 0x7f {
			if len(b) < 4 {
				return 0
			}
			n = 4 + (int(b[1])|int(b[2])<<8|int(b[3])<<16)*4
		} else {
			n = 1 + int(b[0]&0x7f)*4
		}
	} else {
		if len(b) < 4 {
			return 0
		}
		n = 4 + int(binary.LittleEndian.Uint32(b)&0x7fffffff)
	}
	return n
}

type tgbWS struct {
	conn net.Conn
	br   *bufio.Reader
	mu   sync.Mutex
}

var errTGBRedirect = errors.New("перенаправление вместо WebSocket")

func tgbDialer(timeout time.Duration) *net.Dialer {
	return &net.Dialer{
		Timeout: timeout,
		// Патч 78: у Go на Android нет resolv.conf (ищет DNS на 127.0.0.1:53) — задаём серверы сами.
		Resolver: &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, network, _ string) (net.Conn, error) {
			d := net.Dialer{Timeout: 2 * time.Second}
			c, err := d.DialContext(ctx, "tcp", "77.88.8.8:53")
			if err != nil {
				c, err = d.DialContext(ctx, "tcp", "8.8.8.8:53")
			}
			return c, err
		}},
		Control: func(network, address string, c syscall.RawConn) error {
			if TGBBindFD == nil {
				return nil
			}
			var err error
			cerr := c.Control(func(fd uintptr) {
				if !TGBBindFD(int(fd)) {
					err = errors.New("не удалось привязать сокет моста к VPN")
				}
			})
			if cerr != nil {
				return cerr
			}
			return err
		},
	}
}

func tgbDialWS(addr, host string, timeout time.Duration) (*tgbWS, error) {
	d := tgbDialer(timeout)
	conn, err := tls.DialWithDialer(d, "tcp4", addr, &tls.Config{ServerName: host, MinVersion: tls.VersionTLS12})
	if err != nil {
		return nil, err
	}
	_ = conn.SetDeadline(time.Now().Add(timeout))
	k := make([]byte, 16)
	if _, err = rand.Read(k); err != nil {
		_ = conn.Close()
		return nil, err
	}
	req := "GET /apiws HTTP/1.1\r\nHost: " + host +
		"\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: " + base64.StdEncoding.EncodeToString(k) +
		"\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Protocol: binary\r\nOrigin: https://web.telegram.org\r\n\r\n"
	if _, err = io.WriteString(conn, req); err != nil {
		_ = conn.Close()
		return nil, err
	}
	br := bufio.NewReaderSize(conn, 64<<10)
	resp, err := http.ReadResponse(br, nil)
	if err != nil {
		_ = conn.Close()
		return nil, err
	}
	if resp.StatusCode != http.StatusSwitchingProtocols {
		_ = conn.Close()
		if resp.StatusCode >= 300 && resp.StatusCode < 400 {
			return nil, errTGBRedirect
		}
		return nil, fmt.Errorf("ответ %d", resp.StatusCode)
	}
	_ = conn.SetDeadline(time.Time{})
	return &tgbWS{conn: conn, br: br}, nil
}

// write отправляет один кадр клиента (всегда с маской).
func (w *tgbWS) write(op byte, p []byte) error {
	var mask [4]byte
	if _, err := rand.Read(mask[:]); err != nil {
		return err
	}
	f := make([]byte, 0, len(p)+14)
	f = append(f, 0x80|op)
	switch {
	case len(p) < 126:
		f = append(f, 0x80|byte(len(p)))
	case len(p) < 65536:
		f = append(f, 0x80|126)
		f = binary.BigEndian.AppendUint16(f, uint16(len(p)))
	default:
		f = append(f, 0x80|127)
		f = binary.BigEndian.AppendUint64(f, uint64(len(p)))
	}
	f = append(f, mask[:]...)
	for i, c := range p {
		f = append(f, c^mask[i&3])
	}
	w.mu.Lock()
	defer w.mu.Unlock()
	_, err := w.conn.Write(f)
	return err
}

// read возвращает данные очередного кадра; служебные кадры обрабатывает сам.
func (w *tgbWS) read() ([]byte, error) {
	for {
		var h [2]byte
		if _, err := io.ReadFull(w.br, h[:]); err != nil {
			return nil, err
		}
		op := h[0] & 0x0f
		n := uint64(h[1] & 0x7f)
		switch n {
		case 126:
			var x [2]byte
			if _, err := io.ReadFull(w.br, x[:]); err != nil {
				return nil, err
			}
			n = uint64(binary.BigEndian.Uint16(x[:]))
		case 127:
			var x [8]byte
			if _, err := io.ReadFull(w.br, x[:]); err != nil {
				return nil, err
			}
			n = binary.BigEndian.Uint64(x[:])
		}
		var mask [4]byte
		masked := h[1]&0x80 != 0
		if masked {
			if _, err := io.ReadFull(w.br, mask[:]); err != nil {
				return nil, err
			}
		}
		if n > tgbMaxFrame {
			return nil, errors.New("слишком большой кадр")
		}
		p := make([]byte, int(n))
		if _, err := io.ReadFull(w.br, p); err != nil {
			return nil, err
		}
		if masked {
			for i := range p {
				p[i] ^= mask[i&3]
			}
		}
		switch op {
		case 0x0, 0x1, 0x2:
			return p, nil
		case 0x8:
			return nil, io.EOF
		case 0x9:
			if err := w.write(0xA, p); err != nil {
				return nil, err
			}
		}
	}
}

// tgbOpenWS пробует WebSocket: больше хостов и более длинные таймауты в режиме ws_only.
func tgbOpenWS(dc int, media bool) *tgbWS {
	key := fmt.Sprintf("%d|%v", dc, media)
	tgb.mu.Lock()
	until := tgb.skip[key]
	mode := tgb.mode
	tgb.mu.Unlock()
	if time.Now().Before(until) {
		return nil
	}

	timeout := 4 * time.Second
	if mode == "ws_only" {
		timeout = 7 * time.Second
	}

	redirects, tries := 0, 0

	// 1) Сначала свои Cloudflare Workers (только по hostname)
	for _, host := range tgbCFWorkers {
		if host == "" {
			continue
		}
		tries++
		ws, err := tgbDialWS(net.JoinHostPort(host, "443"), host, timeout)
		if err == nil {
			return ws
		}
		if errors.Is(err, errTGBRedirect) {
			redirects++
		} else {
			Logf("   мост WS CF %s: %v", host, err)
		}
	}

	// 2) Официальные kws*.web.telegram.org
	hosts := []string{
		fmt.Sprintf("kws%d.web.telegram.org", dc),
		fmt.Sprintf("kws%d-1.web.telegram.org", dc),
		fmt.Sprintf("kws%d-2.web.telegram.org", dc),
		"web.telegram.org",
	}
	if media {
		// для медиа чуть другой порядок
		hosts[0], hosts[1] = hosts[1], hosts[0]
	}

	addrs := []string{tgbWebIP, ""}

	for _, addr := range addrs {
		for _, host := range hosts {
			target := addr
			if target == "" {
				target = host
			}
			tries++
			ws, err := tgbDialWS(net.JoinHostPort(target, "443"), host, timeout)
			if err == nil {
				return ws
			}
			if errors.Is(err, errTGBRedirect) {
				redirects++
			} else {
				Logf("   мост WS %s@%s: %v", host, target, err)
			}
		}
	}

	pause := 25 * time.Second
	if mode == "ws_only" {
		pause = 12 * time.Second // быстрее пробуем снова
	}
	if redirects == tries && tries > 0 {
		pause = 8 * time.Minute
	}
	tgb.mu.Lock()
	if tgb.skip != nil {
		tgb.skip[key] = time.Now().Add(pause)
	}
	tgb.mu.Unlock()
	return nil
}

func tgbHandle(c net.Conn, secret []byte) {
	defer recoverLog()
	if !tgbTrack(c) {
		_ = c.Close()
		return
	}
	defer tgbDrop(c)
	atomic.AddInt32(&tgb.active, 1)
	defer atomic.AddInt32(&tgb.active, -1)

	_ = c.SetReadDeadline(time.Now().Add(15 * time.Second))
	init := make([]byte, 64)
	if _, err := io.ReadFull(c, init); err != nil {
		return
	}
	_ = c.SetReadDeadline(time.Time{})
	cl, err := tgbParseInit(init, secret)
	if err != nil {
		tgbSay("?", err.Error()+" — добавь прокси заново кнопкой в Гидре")
		return
	}
	dc := int(cl.dcIdx)
	media := dc < 0
	if media {
		dc = -dc
	}
	if dc == 203 {
		dc = 2
	}
	ip, ok := tgbDCIP[dc]
	if !ok {
		tgbSay(fmt.Sprintf("%d", dc), "неизвестный дата-центр")
		return
	}
	idx := int16(dc)
	if media {
		idx = -idx
	}
	relay, enc, dec, err := tgbRelayInit(cl.tag, idx)
	if err != nil {
		return
	}
	name := fmt.Sprintf("%d", dc)
	if media {
		name += " (медиа)"
	}

	tgb.mu.Lock()
	mode := tgb.mode
	tgb.mu.Unlock()
	if mode == "" {
		mode = "through"
	}

	// Сначала всегда пробуем WebSocket
	if ws := tgbOpenWS(dc, media); ws != nil {
		if !tgbTrack(ws.conn) {
			_ = ws.conn.Close()
			return
		}
		defer tgbDrop(ws.conn)
		if ws.write(0x2, relay) != nil {
			return
		}
		tgbSay(name, "через WebSocket ✔")
		tgbPipeWS(c, ws, cl, enc, dec)
		return
	}

	// Режим ws_only — не падаем на сырой TCP
	if mode == "ws_only" {
		tgbSay(name, "WebSocket не открылся (режим только WS) ✘")
		return
	}

	// through / auto — запасной прямой TCP до DC
	r, err := tgbDialer(7 * time.Second).Dial("tcp", net.JoinHostPort(ip, "443"))
	if err != nil {
		tgbSay(name, "не доходит ни через WebSocket, ни напрямую ✘")
		return
	}
	if !tgbTrack(r) {
		_ = r.Close()
		return
	}
	defer tgbDrop(r)
	if _, err := r.Write(relay); err != nil {
		return
	}
	tgbSay(name, "напрямую по TCP (WebSocket не открылся)")
	go func() {
		defer recoverLog()
		tgbCopy(r, c, cl.dec, enc)
		_ = r.Close()
		_ = c.Close()
	}()
	tgbCopy(c, r, dec, cl.enc)
}

// tgbCopy перешифровывает поток: расшифровать ключом from, зашифровать ключом to.
func tgbCopy(dst io.Writer, src io.Reader, from, to cipher.Stream) {
	buf := make([]byte, 32<<10)
	for {
		n, err := src.Read(buf)
		if n > 0 {
			from.XORKeyStream(buf[:n], buf[:n])
			to.XORKeyStream(buf[:n], buf[:n])
			if _, werr := dst.Write(buf[:n]); werr != nil {
				return
			}
		}
		if err != nil {
			return
		}
	}
}

// tgbPipeWS: в WebSocket каждый пакет MTProto уходит отдельным кадром.
func tgbPipeWS(c net.Conn, ws *tgbWS, cl *tgbClient, enc, dec cipher.Stream) {
	go func() {
		defer recoverLog()
		defer func() {
			_ = c.Close()
			_ = ws.conn.Close()
		}()
		buf := make([]byte, 32<<10)
		var pending []byte
		for {
			n, err := c.Read(buf)
			if n > 0 {
				cl.dec.XORKeyStream(buf[:n], buf[:n])
				pending = append(pending, buf[:n]...)
				for {
					size := tgbPacketLen(cl.tag[0], pending)
					if size > tgbMaxFrame {
						return
					}
					if size == 0 || len(pending) < size {
						break
					}
					out := make([]byte, size)
					enc.XORKeyStream(out, pending[:size])
					if ws.write(0x2, out) != nil {
						return
					}
					pending = pending[size:]
				}
			}
			if err != nil {
				return
			}
		}
	}()
	for {
		p, err := ws.read()
		if err != nil {
			return
		}
		dec.XORKeyStream(p, p)
		cl.enc.XORKeyStream(p, p)
		if _, err := c.Write(p); err != nil {
			return
		}
	}
}
