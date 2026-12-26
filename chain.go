package hydra

// Патч 132: «двойной VPN». Приложения ходят во внутренний WireGuard (свой .conf), а его зашифрованные
// UDP-пакеты едут внутри основного туннеля WARP. Основной движок вместо TUN видит эту оболочку:
// из неё выходят только пакеты внутреннего WireGuard, выход в интернет — страна его сервера.

import (
	"encoding/binary"
	"errors"
	"io"
	"net"
	"sync"
	"sync/atomic"
)

const (
	chainMTU  = 1220 // внутренний пакет + 32 WireGuard + 28 UDP/IP = 1280 наружного
	chainMSS  = chainMTU - 40
	chainPort = 41414
)

// Chain стоит между настоящим TUN и движком.
type Chain struct {
	tun       io.ReadWriteCloser
	src, peer net.IP
	peerPort  uint16
	relay     *net.UDPConn
	client    atomic.Pointer[net.UDPAddr]
	out, apps chan []byte
	done      chan struct{}
	once      sync.Once
	id        atomic.Uint32
}

// NewChain: src — адрес, с которым движок шлёт свои пакеты; endpoint — сервер внутреннего WireGuard.
func NewChain(tun io.ReadWriteCloser, src net.IP, endpoint string) (*Chain, error) {
	ua, err := net.ResolveUDPAddr("udp4", endpoint)
	if err != nil || ua.IP.To4() == nil || src.To4() == nil {
		return nil, errors.New("не понял адрес сервера: " + endpoint)
	}
	relay, err := net.ListenUDP("udp4", &net.UDPAddr{IP: net.IPv4(127, 0, 0, 1)})
	if err != nil {
		return nil, err
	}
	c := &Chain{tun: tun, src: src.To4(), peer: ua.IP.To4(), peerPort: uint16(ua.Port), relay: relay,
		out: make(chan []byte, 512), apps: make(chan []byte, 512), done: make(chan struct{})}
	go c.readRelay()
	go c.readTun()
	return c, nil
}

// RelayAddr — этот адрес внутренний WireGuard считает своим сервером.
func (c *Chain) RelayAddr() string { return c.relay.LocalAddr().String() }

func push(ch chan []byte, b []byte) {
	select {
	case ch <- b:
	default: // переполнено: TCP повторит сам
	}
}

func (c *Chain) readRelay() {
	buf := make([]byte, 2048)
	for {
		n, from, err := c.relay.ReadFromUDP(buf)
		if err != nil {
			return
		}
		c.client.Store(from)
		push(c.out, c.wrap(buf[:n]))
	}
}

func (c *Chain) wrap(payload []byte) []byte {
	p := make([]byte, 28+len(payload))
	p[0], p[8], p[9] = 0x45, 64, 17
	binary.BigEndian.PutUint16(p[2:], uint16(len(p)))
	binary.BigEndian.PutUint16(p[4:], uint16(c.id.Add(1)))
	copy(p[12:16], c.src)
	copy(p[16:20], c.peer)
	binary.BigEndian.PutUint16(p[10:], ^chainSum(p[:20], 0))
	binary.BigEndian.PutUint16(p[20:], chainPort)
	binary.BigEndian.PutUint16(p[22:], c.peerPort)
	binary.BigEndian.PutUint16(p[24:], uint16(8+len(payload)))
	copy(p[28:], payload) // контрольная сумма UDP в IPv4 необязательна: 0
	return p
}

// Read — движок берёт отсюда то, что отправить в основной туннель.
func (c *Chain) Read(buf []byte) (int, error) {
	select {
	case p := <-c.out:
		return copy(buf, p), nil
	case <-c.done:
		return 0, io.EOF
	}
}

// Write — пакет из основного туннеля: нужен только ответ сервера внутреннего WireGuard.
func (c *Chain) Write(p []byte) (int, error) {
	if len(p) >= 28 && p[0]>>4 == 4 && p[9] == 17 {
		ihl := int(p[0]&15) * 4
		if ihl >= 20 && len(p) >= ihl+8 && c.peer.Equal(net.IP(p[12:16])) &&
			binary.BigEndian.Uint16(p[ihl:]) == c.peerPort && binary.BigEndian.Uint16(p[ihl+2:]) == chainPort {
			if to := c.client.Load(); to != nil {
				_, _ = c.relay.WriteToUDP(p[ihl+8:], to)
			}
		}
	}
	return len(p), nil
}

func (c *Chain) Close() error {
	var err error
	c.once.Do(func() {
		close(c.done)
		c.relay.Close()
		err = c.tun.Close()
	})
	return err
}

func (c *Chain) readTun() {
	buf := make([]byte, 65535)
	for {
		n, err := c.tun.Read(buf)
		if err != nil {
			c.Close()
			return
		}
		p := append([]byte(nil), buf[:n]...)
		if len(p) < 20 || p[0]>>4 != 4 {
			continue // IPv6 внутрь не пускаем: у внутреннего туннеля только IPv4
		}
		ihl := int(p[0]&15) * 4
		// QUIC требует пакеты крупнее, чем помещается в двойной туннель: отвечаем «недоступно», приложение берёт TCP
		if p[9] == 17 && len(p) >= ihl+8 && binary.BigEndian.Uint16(p[ihl+2:]) == 443 {
			if r := buildICMPv4Unreach(p); r != nil {
				_, _ = c.tun.Write(r)
			}
			continue
		}
		if len(p) > chainMTU && p[9] != 6 {
			continue
		}
		clampMSS(p)
		push(c.apps, p)
	}
}

// Apps — сторона приложений для внутреннего WireGuard.
func (c *Chain) Apps() PacketDevice { return chainApps{c} }

type chainApps struct{ c *Chain }

func (a chainApps) ReadPacket(buf []byte) (int, error) {
	select {
	case p := <-a.c.apps:
		return copy(buf, p), nil
	case <-a.c.done:
		return 0, io.EOF
	}
}

func (a chainApps) WritePacket(p []byte) error {
	clampMSS(p)
	_, err := a.c.tun.Write(p)
	return err
}

func chainSum(b []byte, s uint32) uint16 {
	for i := 0; i+1 < len(b); i += 2 {
		s += uint32(b[i])<<8 | uint32(b[i+1])
	}
	if len(b)%2 == 1 {
		s += uint32(b[len(b)-1]) << 8
	}
	for s>>16 != 0 {
		s = s&0xffff + s>>16
	}
	return uint16(s)
}

// clampMSS уменьшает MSS в SYN, чтобы сегменты TCP помещались в двойной туннель.
func clampMSS(p []byte) {
	if len(p) < 40 || p[0]>>4 != 4 || p[9] != 6 {
		return
	}
	ihl := int(p[0]&15) * 4
	if ihl < 20 || len(p) < ihl+20 || p[ihl+13]&0x02 == 0 {
		return
	}
	t := p[ihl:]
	end := int(t[12]>>4) * 4
	if end > len(t) {
		return
	}
	for i := 20; i < end; {
		switch {
		case t[i] == 0:
			return
		case t[i] == 1:
			i++
			continue
		case i+1 >= end || t[i+1] < 2 || i+int(t[i+1]) > end:
			return
		case t[i] == 2 && t[i+1] == 4:
			if binary.BigEndian.Uint16(t[i+2:]) <= chainMSS {
				return
			}
			binary.BigEndian.PutUint16(t[i+2:], chainMSS)
			t[16], t[17] = 0, 0
			ph := uint32(len(t)) + 6
			for _, k := range []int{12, 14, 16, 18} {
				ph += uint32(binary.BigEndian.Uint16(p[k:]))
			}
			binary.BigEndian.PutUint16(t[16:], ^chainSum(t, ph))
			return
		}
		i += int(t[i+1])
	}
}
