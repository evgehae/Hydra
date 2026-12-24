package hydra

// Патч 128: HTTPS-POST через туннель своим TCP. Android не пускает приложение в собственный VPN, а напрямую
// оператор может не пропускать сборщик, поэтому отчёт уходит пакетами самого ядра. TCP минимальный:
// окно из 8 сегментов, повтор по таймауту, приём только по порядку — этого хватает для одного запроса.

import (
	"bufio"
	"bytes"
	"context"
	"crypto/tls"
	"crypto/x509"
	"errors"
	"io"
	"math/rand"
	"net"
	"net/http"
	"sync"
	"sync/atomic"
	"time"
)

const (
	tunSeg = 1200
	tunWin = 8 * tunSeg
)

type tunConn struct {
	ctx          context.Context
	src, dst     net.IP
	lport, rport uint16
	push         func([]byte)
	ids          atomic.Uint32

	mu             sync.Mutex
	nxt, una, rcv  uint32
	in             []byte
	up, fin, reset bool
	sig            chan struct{}
}

func newTunConn(ctx context.Context, src, dst net.IP, lport, rport uint16, push func([]byte)) *tunConn {
	isn := rand.Uint32()
	return &tunConn{ctx: ctx, src: src, dst: dst, lport: lport, rport: rport, push: push, nxt: isn, una: isn, sig: make(chan struct{}, 1)}
}

func (c *tunConn) send(flags byte, seq, ack uint32, b []byte) {
	if p := buildTCPData(c.src, c.dst, c.lport, c.rport, seq, ack, flags, uint16(c.ids.Add(1)), b); p != nil {
		c.push(p)
	}
}

// feed — пакет из туннеля; true, если он наш.
func (c *tunConn) feed(pkt []byte) bool {
	sg, ok := parseTCPFrom(pkt, c.dst, c.rport, c.lport)
	if !ok {
		return false
	}
	c.mu.Lock()
	reply := false
	switch {
	case sg.flags&0x04 != 0:
		c.reset = true
	case sg.flags&0x02 != 0:
		if sg.flags&0x10 != 0 && sg.ack == c.una+1 && !c.up { // SYN-ACK
			c.up, c.una, c.nxt, c.rcv = true, sg.ack, sg.ack, sg.seq+1
			reply = true
		} else if c.up {
			reply = true
		}
	default:
		if sg.flags&0x10 != 0 && sg.ack-c.una <= tunWin {
			c.una = sg.ack
		}
		if sg.payload > 0 {
			if sg.seq == c.rcv && sg.po+sg.payload <= len(pkt) {
				c.in = append(c.in, pkt[sg.po:sg.po+sg.payload]...)
				c.rcv += uint32(sg.payload)
			}
			reply = true
		}
		if sg.flags&0x01 != 0 && sg.seq+uint32(sg.payload) == c.rcv {
			c.fin, reply = true, true
			c.rcv++
		}
	}
	nxt, rcv := c.nxt, c.rcv
	c.mu.Unlock()
	if reply {
		c.send(0x10, nxt, rcv, nil)
	}
	select {
	case c.sig <- struct{}{}:
	default:
	}
	return true
}

func (c *tunConn) wait(d time.Duration) (timedOut bool, err error) {
	select {
	case <-c.sig:
		return false, nil
	case <-time.After(d):
		return true, nil
	case <-c.ctx.Done():
		return false, c.ctx.Err()
	}
}

func (c *tunConn) connect(syn func(seq uint32)) error {
	for i := 0; i < 5; i++ {
		c.mu.Lock()
		up, isn := c.up, c.una
		c.mu.Unlock()
		if up {
			return nil
		}
		syn(isn)
		if _, err := c.wait(time.Second); err != nil {
			return err
		}
	}
	return errors.New("нет ответа на соединение")
}

func (c *tunConn) Write(b []byte) (int, error) {
	c.mu.Lock()
	base := c.una
	c.mu.Unlock()
	end := base + uint32(len(b))
	sent, idle := base, 0
	for {
		c.mu.Lock()
		una, rcv, dead := c.una, c.rcv, c.reset
		c.mu.Unlock()
		if dead {
			return int(una - base), errors.New("соединение сброшено")
		}
		if una == end {
			return len(b), nil
		}
		if sent-base < una-base {
			sent = una
		}
		for sent != end && sent-una < tunWin {
			n := int(end - sent)
			if n > tunSeg {
				n = tunSeg
			}
			off := int(sent - base)
			c.mu.Lock()
			if sent+uint32(n)-c.nxt <= tunWin {
				c.nxt = sent + uint32(n)
			}
			c.mu.Unlock()
			c.send(0x18, sent, rcv, b[off:off+n])
			sent += uint32(n)
		}
		late, err := c.wait(700 * time.Millisecond)
		if err != nil {
			return int(una - base), err
		}
		if late {
			if idle++; idle > 12 {
				return int(una - base), errors.New("данные не подтверждаются")
			}
			sent = una // повтор
		} else {
			idle = 0
		}
	}
}

func (c *tunConn) Read(p []byte) (int, error) {
	for {
		c.mu.Lock()
		if len(c.in) > 0 {
			n := copy(p, c.in)
			c.in = c.in[n:]
			c.mu.Unlock()
			return n, nil
		}
		fin, dead := c.fin, c.reset
		c.mu.Unlock()
		if fin {
			return 0, io.EOF
		}
		if dead {
			return 0, errors.New("соединение сброшено")
		}
		if _, err := c.wait(time.Second); err != nil {
			return 0, err
		}
	}
}

func (c *tunConn) Close() error {
	c.mu.Lock()
	nxt, rcv := c.nxt, c.rcv
	c.mu.Unlock()
	c.send(0x14, nxt, rcv, nil)
	return nil
}
func (c *tunConn) LocalAddr() net.Addr              { return &net.TCPAddr{IP: c.src, Port: int(c.lport)} }
func (c *tunConn) RemoteAddr() net.Addr             { return &net.TCPAddr{IP: c.dst, Port: int(c.rport)} }
func (c *tunConn) SetDeadline(time.Time) error      { return nil } // сроки задаёт ctx
func (c *tunConn) SetReadDeadline(time.Time) error  { return nil }
func (c *tunConn) SetWriteDeadline(time.Time) error { return nil }

// httpsPost — запрос поверх готового соединения; возвращает код ответа.
func httpsPost(conn net.Conn, host, path string, body []byte, roots *x509.CertPool) (int, error) {
	t := tls.Client(conn, &tls.Config{ServerName: host, RootCAs: roots, NextProtos: []string{"http/1.1"}})
	req, err := http.NewRequest("POST", "https://"+host+path, bytes.NewReader(body))
	if err != nil {
		return 0, err
	}
	req.Header.Set("Content-Type", "text/plain; charset=utf-8")
	req.Close = true
	if err := req.Write(t); err != nil {
		return 0, err
	}
	resp, err := http.ReadResponse(bufio.NewReader(t), req)
	if err != nil {
		return 0, err
	}
	resp.Body.Close()
	return resp.StatusCode, nil
}

var tunPostMu sync.Mutex

// TunnelPost отправляет body на https://host/path через действующий туннель; ip — адрес host.
func (e *Engine) TunnelPost(ip, host, path string, body []byte) (int, error) {
	dst := net.ParseIP(ip).To4()
	d, _ := e.active.Load().(*attemptDev)
	if dst == nil || d == nil {
		return 0, errors.New("туннель не поднят")
	}
	tunPostMu.Lock()
	defer tunPostMu.Unlock()
	ctx, cancel := context.WithTimeout(context.Background(), 45*time.Second)
	defer cancel()
	c := newTunConn(ctx, e.cfg.LocalIP, dst, uint16(30000+rand.Intn(9000)), 443, func(p []byte) {
		select {
		case d.probeQ <- p:
		case <-time.After(400 * time.Millisecond): // очередь занята — повтор сделает сам TCP
		case <-ctx.Done():
		}
	})
	d.up.Store(c)
	defer d.up.Store(nil)
	if err := c.connect(func(seq uint32) { c.push(BuildTCPSynTo(c.src, dst, c.lport, 443, seq, uint16(c.ids.Add(1)))) }); err != nil {
		return 0, err
	}
	defer c.Close()
	return httpsPost(c, host, path, body, rootPool())
}
