package mobile

import (
	"io"
	"sync"
	"testing"
	"time"
)

type fakeTun struct {
	in     chan []byte
	mu     sync.Mutex
	writes [][]byte
}

func (f *fakeTun) Read(b []byte) (int, error) {
	p, ok := <-f.in
	if !ok {
		return 0, io.EOF
	}
	return copy(b, p), nil
}
func (f *fakeTun) Write(b []byte) (int, error) {
	f.mu.Lock()
	f.writes = append(f.writes, append([]byte(nil), b...))
	f.mu.Unlock()
	return len(b), nil
}
func (f *fakeTun) Close() error { return nil }

func v4(dst [4]byte) []byte {
	p := make([]byte, 40)
	p[0] = 0x45
	copy(p[16:20], dst[:])
	return p
}

func TestIsTGAddr(t *testing.T) {
	for _, ok := range [][]byte{{149, 154, 167, 51}, {91, 108, 56, 130}, {149, 154, 175, 100}, {185, 76, 151, 5}} {
		if !isTGAddr(ok) {
			t.Fatalf("%v должен быть Telegram", ok)
		}
	}
	for _, no := range [][]byte{{8, 8, 8, 8}, {142, 250, 1, 1}, {149, 154, 176, 1}} {
		if isTGAddr(no) {
			t.Fatalf("%v не Telegram", no)
		}
	}
}

func TestSplitRouting(t *testing.T) {
	ft := &fakeTun{in: make(chan []byte, 8)}
	s := newTGSplit(ft)
	buf := make([]byte, 2048)
	read := func(p *splitPort) bool {
		done := make(chan bool, 1)
		go func() { _, err := p.Read(buf); done <- err == nil }()
		select {
		case ok := <-done:
			return ok
		case <-time.After(300 * time.Millisecond):
			return false
		}
	}
	// по умолчанию (TG-туннеля нет) пакет Telegram идёт в основной
	ft.in <- v4([4]byte{149, 154, 167, 51})
	if !read(s.main) {
		t.Fatal("без TG-туннеля пакет Telegram должен идти в основной движок")
	}
	// TG-туннель принят: Telegram → TG-порт, остальное → основной
	tp := s.newTGPort()
	s.tg.Store(tp)
	s.route.Store(true)
	ft.in <- v4([4]byte{149, 154, 167, 51})
	if !read(tp) {
		t.Fatal("пакет Telegram должен уйти в TG-порт")
	}
	ft.in <- v4([4]byte{8, 8, 8, 8})
	if !read(s.main) {
		t.Fatal("обычный пакет должен идти в основной движок")
	}
	// запись обоих портов попадает в настоящий TUN
	tp.Write([]byte{1, 2, 3})
	s.main.Write([]byte{4, 5})
	ft.mu.Lock()
	n := len(ft.writes)
	ft.mu.Unlock()
	if n != 2 {
		t.Fatalf("в TUN должно быть записано 2 пакета, записано %d", n)
	}
	// выбывание TG-туннеля: снова всё в основной
	s.route.Store(false)
	s.tg.Store(nil)
	ft.in <- v4([4]byte{149, 154, 167, 51})
	if !read(s.main) {
		t.Fatal("после выбывания TG-туннеля пакет Telegram должен идти в основной")
	}
	s.main.Close()
}
