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

// Патч 109: принятый TG-порт переживает останов старой развилки и после перепривязки работает с новой.
func TestTGPortSurvivesSplitShutdownAndRebind(t *testing.T) {
	oldTun := &fakeTun{in: make(chan []byte, 8)}
	oldSplit := newTGSplit(oldTun)
	port := oldSplit.newTGPort()
	oldSplit.tg.Store(port)
	oldSplit.keepTG.Store(true)
	oldSplit.main.Close() // выключение ползунка: закрывается основной порт и настоящий TUN
	select {
	case <-port.done:
		t.Fatal("TG-порт не должен закрываться вместе со старой развилкой")
	default:
	}
	newTun := &fakeTun{in: make(chan []byte, 8)}
	ns := newTGSplit(newTun)
	port.sp.Store(ns)
	ns.tg.Store(port)
	ns.keepTG.Store(true)
	ns.route.Store(true)
	if _, err := port.Write([]byte{1, 2, 3}); err != nil {
		t.Fatal(err)
	}
	newTun.mu.Lock()
	n := len(newTun.writes)
	newTun.mu.Unlock()
	if n != 1 {
		t.Fatalf("запись TG-порта должна идти в новый TUN, записей %d", n)
	}
	// пакет Telegram из нового TUN попадает в старый TG-порт
	pkt := make([]byte, 40)
	pkt[0] = 0x45
	pkt[9] = 6
	copy(pkt[16:20], []byte{149, 154, 167, 51})
	newTun.in <- pkt
	select {
	case got := <-port.in:
		if len(got) != 40 {
			t.Fatalf("пакет искажён: %d", len(got))
		}
	case <-time.After(2 * time.Second):
		t.Fatal("пакет Telegram не дошёл до тёплого TG-порта")
	}
	// без keepTG порт закрывается вместе с развилкой, как раньше
	ns.keepTG.Store(false)
	ns.shutdown()
	select {
	case <-port.done:
	case <-time.After(time.Second):
		t.Fatal("без keepTG TG-порт должен закрываться")
	}
}

// Патч 113: ответы TG-движка считаются отдельно от ответов основного (для детектора «Telegram шлёт, ответов нет»).
func TestFromTGCounter(t *testing.T) {
	tun := &fakeTun{in: make(chan []byte, 8)}
	s := newTGSplit(tun)
	port := s.newTGPort()
	s.tg.Store(port)
	if _, err := port.Write([]byte{1}); err != nil {
		t.Fatal(err)
	}
	if _, err := s.main.Write([]byte{2}); err != nil {
		t.Fatal(err)
	}
	if got := s.fromTG.Load(); got != 1 {
		t.Fatalf("fromTG должен считать только записи TG-порта: %d", got)
	}
}
