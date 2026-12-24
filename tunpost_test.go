package hydra

import (
	"bytes"
	"context"
	"crypto/x509"
	"io"
	"net"
	"net/http"
	"net/http/httptest"
	"testing"
	"time"
)

// Настоящий TLS и HTTP поверх нашего TCP, с потерей каждого 17-го пакета в обе стороны.
func TestTunPostWithLoss(t *testing.T) {
	ts := httptest.NewTLSServer(http.NotFoundHandler())
	defer ts.Close()
	ctx, cancel := context.WithTimeout(context.Background(), 40*time.Second)
	defer cancel()
	a, b := net.IP{10, 0, 0, 1}, net.IP{10, 0, 0, 2}
	toS, toC := make(chan []byte, 512), make(chan []byte, 512)
	lossy := func(ch chan []byte) func([]byte) {
		n := 0
		var mu = make(chan struct{}, 1)
		return func(p []byte) {
			mu <- struct{}{}
			n++
			drop := n%17 == 0
			<-mu
			if !drop {
				ch <- p
			}
		}
	}
	cli := newTunConn(ctx, a, b, 40000, 443, lossy(toS))
	srv := newTunConn(ctx, b, a, 443, 40000, lossy(toC))
	go func() {
		for {
			select {
			case p := <-toS:
				if p[33]&0x02 != 0 { // SYN клиента
					sg, _ := parseTCPFrom(p, a, 40000, 443)
					srv.mu.Lock()
					srv.up, srv.rcv = true, sg.seq+1
					isn := srv.una
					srv.una, srv.nxt = isn+1, isn+1
					srv.mu.Unlock()
					srv.send(0x12, isn, sg.seq+1, nil)
					continue
				}
				srv.feed(p)
			case p := <-toC:
				cli.feed(p)
			case <-ctx.Done():
				return
			}
		}
	}()
	body := bytes.Repeat([]byte("Hydra report "), 4000)
	got := make(chan int, 1)
	handler := http.HandlerFunc(func(w http.ResponseWriter, r *http.Request) {
		n, _ := io.Copy(io.Discard, r.Body)
		got <- int(n)
	})
	ln := &oneConn{c: srv, done: ctx.Done()}
	hs := &http.Server{Handler: handler, TLSConfig: ts.TLS}
	go hs.ServeTLS(ln, "", "")
	if err := cli.connect(func(seq uint32) { cli.send(0x02, seq, 0, nil) }); err != nil {
		t.Fatal(err)
	}
	roots := x509.NewCertPool()
	roots.AddCert(ts.Certificate())
	code, err := httpsPost(cli, "example.com", "/v1/report", body, roots)
	if err != nil || code != 200 {
		t.Fatalf("код %d, ошибка %v", code, err)
	}
	if n := <-got; n != len(body) {
		t.Fatalf("дошло %d из %d", n, len(body))
	}
}

type oneConn struct {
	c    net.Conn
	done <-chan struct{}
}

func (l *oneConn) Accept() (net.Conn, error) {
	if c := l.c; c != nil {
		l.c = nil
		return c, nil
	}
	<-l.done
	return nil, io.EOF
}
func (l *oneConn) Close() error   { return nil }
func (l *oneConn) Addr() net.Addr { return &net.TCPAddr{} }
