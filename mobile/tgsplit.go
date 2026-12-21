package mobile

import (
	"io"
	"net"
	"sync"
	"sync/atomic"
)

// Патч 99: «развилка» TUN. Android отдаёт один TUN; здесь он читается один раз, и каждый пакет уходит либо
// основному движку, либо движку TG-туннеля (если пакет адресован Telegram и TG-туннель принят в работу).
// Ответы обоих движков пишутся обратно в настоящий TUN. Пока TG-туннель не принят (route=false), все пакеты
// идут основному движку, то есть всё работает как без развилки.

// Подсети Telegram (IPv4), опубликованные самим Telegram. IPv6 не нужен: Гидра по умолчанию отбрасывает IPv6.
var tgCIDRs = func() []*net.IPNet {
	var out []*net.IPNet
	for _, c := range []string{
		"91.105.192.0/23", "91.108.4.0/22", "91.108.8.0/22", "91.108.12.0/22",
		"91.108.16.0/22", "91.108.20.0/22", "91.108.56.0/22",
		"149.154.160.0/20", "185.76.151.0/24",
	} {
		if _, n, err := net.ParseCIDR(c); err == nil {
			out = append(out, n)
		}
	}
	return out
}()

// isTGAddr: 4 байта адреса назначения принадлежат Telegram.
func isTGAddr(b []byte) bool {
	if len(b) != 4 {
		return false
	}
	ip := net.IP(b)
	for _, n := range tgCIDRs {
		if n.Contains(ip) {
			return true
		}
	}
	return false
}

// splitPort — «TUN» для одного движка: читает свою очередь пакетов, пишет в настоящий TUN.
type splitPort struct {
	sp         atomic.Pointer[tgSplit] // патч 109: развилку можно сменить (тёплый TG-порт переживает перезапуск основного туннеля)
	in         chan []byte
	done       chan struct{}
	once       sync.Once
	closesReal bool // закрытие основного порта закрывает настоящий TUN (останов Гидры)
}

func (p *splitPort) Read(b []byte) (int, error) {
	select {
	case pkt := <-p.in:
		return copy(b, pkt), nil
	case <-p.done:
		return 0, io.EOF
	}
}

func (p *splitPort) Write(b []byte) (int, error) {
	s := p.sp.Load()
	if !p.closesReal { // порт TG-движка
		s.fromTG.Add(1)
	}
	return s.writeReal(b)
}

func (p *splitPort) closeSoft() { p.once.Do(func() { close(p.done) }) }

func (p *splitPort) Close() error {
	p.closeSoft()
	if p.closesReal {
		p.sp.Load().shutdown()
	}
	return nil
}

type tgSplit struct {
	real io.ReadWriteCloser
	wmu  sync.Mutex
	main *splitPort
	tg   atomic.Pointer[splitPort] // порт TG-движка; nil — TG-туннеля нет
	// Патч 109: true — TG-порт не закрывается вместе с развилкой (останов основного туннеля). Так принятый TG-туннель
	// переживает выключение и включение ползунка: менеджер сам закрывает его, когда тот больше не нужен.
	keepTG atomic.Bool
	// Патч 113: сколько пакетов вернулось из TG-движка в настоящий TUN (парный счётчик к toTG). Если Telegram шлёт, а ответов нет,
	// путь мёртв, хотя статус «зелёный»: монитор раньше узнавал об этом только по редкой проверке (до нескольких минут).
	fromTG atomic.Uint64
	route  atomic.Bool // true: пакеты Telegram уходят в TG-порт
	once   sync.Once

	toTG, toMain, dropped atomic.Uint64 // atomic.Uint64 сам выравнивается (важно для 32-битных ARM)
}

func newTGSplit(real io.ReadWriteCloser) *tgSplit {
	s := &tgSplit{real: real}
	s.main = &splitPort{in: make(chan []byte, 512), done: make(chan struct{}), closesReal: true}
	s.main.sp.Store(s)
	go s.readLoop()
	return s
}

// newTGPort создаёт порт для очередного TG-движка (у каждого движка свой: закрытый порт использовать повторно нельзя).
func (s *tgSplit) newTGPort() *splitPort {
	p := &splitPort{in: make(chan []byte, 512), done: make(chan struct{})}
	p.sp.Store(s)
	return p
}

func (s *tgSplit) writeReal(b []byte) (int, error) {
	s.wmu.Lock()
	defer s.wmu.Unlock()
	return s.real.Write(b)
}

func (s *tgSplit) shutdown() {
	s.once.Do(func() {
		s.real.Close()
		s.main.closeSoft()
		if p := s.tg.Load(); p != nil && !s.keepTG.Load() {
			p.closeSoft()
		}
	})
}

func (s *tgSplit) readLoop() {
	defer func() { _ = recover() }()
	buf := make([]byte, 2048)
	for {
		n, err := s.real.Read(buf)
		if err != nil {
			s.shutdown()
			return
		}
		pkt := append(make([]byte, 0, n), buf[:n]...) // копия точного размера: буфер чтения переиспользуется
		if s.route.Load() && n >= 20 && pkt[0]>>4 == 4 && isTGAddr(pkt[16:20]) {
			if p := s.tg.Load(); p != nil {
				select {
				case p.in <- pkt:
					s.toTG.Add(1)
				default:
					s.dropped.Add(1)
				}
				continue
			}
		}
		select {
		case s.main.in <- pkt:
			s.toMain.Add(1)
		default:
			s.dropped.Add(1)
		}
	}
}
