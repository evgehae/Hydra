package hydra

// Патч 165: голос ИИ через Worker. TCP 443 к голосовому серверу Google Cloud обрывается здесь,
// байты идут по WebSocket в Worker, он открывает настоящее соединение. Остальной трафик не трогаем.

import (
	"bufio"
	"crypto/rand"
	"crypto/tls"
	"encoding/base64"
	"encoding/binary"
	"errors"
	"io"
	"net"
	"net/http"
	"sync"
	"time"
)

const vrHost = "hydra-collect.evgehae-cff.workers.dev"
const vrMSS = 1200

type vrKey struct {
	src, dst [4]byte
	port     uint16
}

type vrConn struct {
	mu             sync.Mutex
	cond           *sync.Cond
	key            vrKey
	iss, rcv, snd  uint32
	una, wnd       uint32
	up             chan []byte
	done           chan struct{}
	dead           bool
	tun            io.Writer
	why            string // патч 166: диагностика
	got, sent      int    // байт от приложения и от сервера
}

var (
	vrMu    sync.Mutex
	vrSeen  = map[[4]byte]bool{} // адреса, куда приложение слало STUN на 3478
	vrConns = map[vrKey]*vrConn{}
)

func vrLearned(ip [4]byte) bool {
	vrMu.Lock()
	defer vrMu.Unlock()
	return vrSeen[ip]
}

// voiceRelay забирает пакет из TUN. true — в туннель его отправлять не нужно.
func voiceRelay(tun io.Writer, p []byte) bool {
	if len(p) < 28 || p[0]>>4 != 4 || (p[16] != 34 && p[16] != 35) {
		return false
	}
	h := int(p[0]&15) * 4
	total := int(binary.BigEndian.Uint16(p[2:4]))
	if h < 20 || total > len(p) || total < h+8 {
		return false
	}
	var k vrKey
	copy(k.src[:], p[12:16])
	copy(k.dst[:], p[16:20])
	l4 := p[h:total]
	dport := binary.BigEndian.Uint16(l4[2:4])
	if p[9] == 17 && dport == 3478 {
		vrMu.Lock()
		vrSeen[k.dst] = true
		vrMu.Unlock()
		return false
	}
	if p[9] != 6 || dport != 443 || len(l4) < 20 || !vrLearned(k.dst) {
		return false
	}
	off := int(l4[12]>>4) * 4
	if off < 20 || off > len(l4) {
		return false
	}
	k.port = binary.BigEndian.Uint16(l4[0:2])
	seq := binary.BigEndian.Uint32(l4[4:8])
	ack := binary.BigEndian.Uint32(l4[8:12])
	wnd := uint32(binary.BigEndian.Uint16(l4[14:16]))
	flags := l4[13]
	data := l4[off:]

	vrMu.Lock()
	c := vrConns[k]
	if c == nil && flags&0x12 == 0x02 {
		var b [4]byte
		rand.Read(b[:])
		iss := binary.BigEndian.Uint32(b[:])
		c = &vrConn{key: k, iss: iss, rcv: seq + 1, snd: iss + 1, una: iss + 1, wnd: wnd,
			up: make(chan []byte, 256), done: make(chan struct{}), tun: tun}
		c.cond = sync.NewCond(&c.mu)
		vrConns[k] = c
		go c.run()
	}
	vrMu.Unlock()
	if c == nil {
		return false // соединение началось не у нас
	}
	if flags&0x04 != 0 {
		c.note("приложение сбросило (RST)")
		c.close(false)
		return true
	}
	c.mu.Lock()
	defer c.mu.Unlock()
	if flags&0x02 != 0 {
		c.send(0x12, c.iss, []byte{2, 4, vrMSS >> 8, vrMSS & 255})
		return true
	}
	if flags&0x10 != 0 {
		c.una, c.wnd = ack, wnd
		c.cond.Broadcast()
	}
	if len(data) > 0 {
		if seq == c.rcv {
			select {
			case c.up <- append([]byte(nil), data...):
				c.rcv += uint32(len(data))
				c.got += len(data)
			default: // очередь полна: не подтверждаем, приложение повторит
			}
		}
		c.send(0x10, c.snd, nil)
	}
	if flags&0x01 != 0 && seq+uint32(len(data)) == c.rcv {
		c.rcv++
		c.send(0x11, c.snd, nil)
		c.snd++
		if c.why == "" {
			c.why = "приложение закрыло (FIN)"
		}
		go c.close(false)
	}
	return true
}

func vrSum(s uint32, b []byte) uint32 {
	for i := 0; i+1 < len(b); i += 2 {
		s += uint32(binary.BigEndian.Uint16(b[i:]))
	}
	if len(b)%2 == 1 {
		s += uint32(b[len(b)-1]) << 8
	}
	return s
}

func vrFold(s uint32) uint16 {
	for s > 0xffff {
		s = s>>16 + s&0xffff
	}
	return ^uint16(s)
}

// send пишет TCP-сегмент приложению от имени сервера. Для SYN-ACK extra — опция MSS. Вызывать под c.mu.
func (c *vrConn) send(flags byte, seq uint32, extra []byte) {
	opt := 0
	if flags&0x02 != 0 {
		opt = len(extra)
	}
	p := make([]byte, 40+len(extra))
	p[0], p[8], p[9] = 0x45, 64, 6
	binary.BigEndian.PutUint16(p[2:], uint16(len(p)))
	copy(p[12:16], c.key.dst[:])
	copy(p[16:20], c.key.src[:])
	binary.BigEndian.PutUint16(p[10:], vrFold(vrSum(0, p[:20])))
	t := p[20:]
	binary.BigEndian.PutUint16(t[0:], 443)
	binary.BigEndian.PutUint16(t[2:], c.key.port)
	binary.BigEndian.PutUint32(t[4:], seq)
	binary.BigEndian.PutUint32(t[8:], c.rcv)
	t[12] = byte((20+opt)/4) << 4
	t[13] = flags
	binary.BigEndian.PutUint16(t[14:], 65535)
	copy(t[20:], extra)
	binary.BigEndian.PutUint16(t[16:], vrFold(vrSum(vrSum(uint32(6+len(t)), p[12:20]), t)))
	c.tun.Write(p)
}

func (c *vrConn) close(reset bool) {
	c.mu.Lock()
	if c.dead {
		c.mu.Unlock()
		return
	}
	c.dead = true
	if reset {
		c.send(0x14, c.snd, nil)
	}
	close(c.done)
	c.cond.Broadcast()
	c.mu.Unlock()
	vrMu.Lock()
	delete(vrConns, c.key)
	vrMu.Unlock()
}

// note запоминает первую причину закрытия.
func (c *vrConn) note(why string) {
	c.mu.Lock()
	if c.why == "" {
		c.why = why
	}
	c.mu.Unlock()
}

func (c *vrConn) run() {
	start := time.Now()
	defer func() {
		c.mu.Lock()
		// «приложение приняло» — сколько байт сервера подтвердил телефон
		Logf("🎙 голос закрыт через %.1f с: от приложения %d Б, от сервера %d Б, приложение приняло %d Б, причина: %s",
			time.Since(start).Seconds(), c.got, c.sent, int(c.una-c.iss-1), c.why)
		c.mu.Unlock()
	}()
	defer func() {
		if r := recover(); r != nil {
			Logf("⚠ голос через Worker: паника: %v", r)
		}
		c.close(true)
	}()
	ip := net.IP(c.key.dst[:]).String()
	raw, err := (&net.Dialer{Timeout: 8 * time.Second}).Dial("tcp", vrHost+":443")
	if err != nil {
		Logf("✘ голос через Worker: %v", err)
		return
	}
	ws := tls.Client(raw, &tls.Config{ServerName: vrHost, RootCAs: rootPool(), NextProtos: []string{"http/1.1"}})
	defer ws.Close()
	rd, err := vrUpgrade(ws, ip)
	if err != nil {
		Logf("✘ голос через Worker: %v", err)
		return
	}
	Logf("🎙 голос %s:443 идёт через Worker", ip)

	var wmu sync.Mutex
	write := func(op byte, d []byte) error {
		wmu.Lock()
		defer wmu.Unlock()
		return vrFrame(ws, op, d)
	}
	go func() {
		for {
			select {
			case d := <-c.up:
				// патч 168: копим мелкие пакеты 40 мс — меньше сообщений для Worker
				wait := time.After(40 * time.Millisecond)
			collect:
				for len(d) < 16000 {
					select {
					case x := <-c.up:
						d = append(d, x...)
					case <-wait:
						break collect
					case <-c.done:
						break collect
					}
				}
				if write(2, d) != nil {
					c.close(true)
					return
				}
			case <-c.done:
				write(8, []byte{0x03, 0xE8})                      // патч 168: закрываемся по правилам
				ws.SetReadDeadline(time.Now().Add(2 * time.Second)) // ждём ответ Worker, не дольше
				return
			}
		}
	}()
	for {
		op, d, err := vrRead(rd)
		if err != nil {
			c.note("обрыв связи с Worker: " + err.Error())
			return
		}
		if op == 8 {
			if len(d) > 2 {
				c.note("Worker: " + string(d[2:]))
			}
			c.note("Worker закрыл без объяснения")
			write(8, []byte{0x03, 0xE8})
			return
		}
		if op == 9 {
			write(10, d)
			continue
		}
		if op == 1 {
			Logf("📊 Worker %s", d)
			continue
		}
		if op != 2 && op != 0 {
			continue
		}
		for len(d) > 0 {
			n := min(len(d), vrMSS)
			c.mu.Lock()
			for !c.dead && c.snd-c.una+uint32(n) > c.wnd {
				c.cond.Wait()
			}
			if c.dead {
				c.mu.Unlock()
				return
			}
			c.send(0x18, c.snd, d[:n])
			c.snd += uint32(n)
			c.sent += n
			c.mu.Unlock()
			d = d[n:]
		}
	}
}

func vrUpgrade(ws net.Conn, ip string) (*bufio.Reader, error) {
	var k [16]byte
	rand.Read(k[:])
	ws.SetDeadline(time.Now().Add(10 * time.Second))
	defer ws.SetDeadline(time.Time{})
	_, err := io.WriteString(ws, "GET /voice?ip="+ip+" HTTP/1.1\r\nHost: "+vrHost+
		"\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "+
		base64.StdEncoding.EncodeToString(k[:])+"\r\n\r\n")
	if err != nil {
		return nil, err
	}
	rd := bufio.NewReader(ws)
	resp, err := http.ReadResponse(rd, nil)
	if err != nil {
		return nil, err
	}
	if resp.StatusCode != 101 {
		return nil, errors.New("Worker ответил " + resp.Status)
	}
	return rd, nil
}

func vrFrame(w io.Writer, op byte, d []byte) error {
	f := []byte{0x80 | op}
	if len(d) < 126 {
		f = append(f, 0x80|byte(len(d)))
	} else {
		f = append(f, 0x80|126, byte(len(d)>>8), byte(len(d)))
	}
	var m [4]byte
	rand.Read(m[:])
	f = append(f, m[:]...)
	for i, b := range d {
		f = append(f, b^m[i%4])
	}
	_, err := w.Write(f)
	return err
}

func vrRead(r io.Reader) (byte, []byte, error) {
	var h [8]byte
	if _, err := io.ReadFull(r, h[:2]); err != nil {
		return 0, nil, err
	}
	op, n := h[0]&15, uint64(h[1]&127)
	ext := 0
	if n == 126 {
		ext = 2
	} else if n == 127 {
		ext = 8
	}
	if ext > 0 {
		if _, err := io.ReadFull(r, h[:ext]); err != nil {
			return 0, nil, err
		}
		n = 0
		for _, b := range h[:ext] {
			n = n<<8 | uint64(b)
		}
	}
	if n > 1<<20 {
		return 0, nil, errors.New("слишком большой кадр")
	}
	d := make([]byte, n)
	_, err := io.ReadFull(r, d)
	return op, d, err
}
