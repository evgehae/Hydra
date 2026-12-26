package hydra

import (
	"bytes"
	"encoding/binary"
	"io"
	"net"
	"testing"
	"time"
)

type chainTun struct {
	in, out chan []byte
}

func (f chainTun) Read(b []byte) (int, error) {
	p, ok := <-f.in
	if !ok {
		return 0, io.EOF
	}
	return copy(b, p), nil
}
func (f chainTun) Write(b []byte) (int, error) { f.out <- append([]byte(nil), b...); return len(b), nil }
func (f chainTun) Close() error                { return nil }

func TestChain(t *testing.T) {
	tun := chainTun{make(chan []byte, 4), make(chan []byte, 4)}
	c, err := NewChain(tun, net.IP{11, 1, 2, 3}, "5.6.7.8:51820")
	if err != nil {
		t.Fatal(err)
	}
	defer c.Close()
	wg, err := net.Dial("udp4", c.RelayAddr())
	if err != nil {
		t.Fatal(err)
	}
	defer wg.Close()
	wg.Write([]byte("handshake"))
	buf := make([]byte, 2048)
	n, _ := c.Read(buf)
	p := buf[:n]
	if string(p[28:]) != "handshake" || !bytes.Equal(p[16:20], []byte{5, 6, 7, 8}) || binary.BigEndian.Uint16(p[22:]) != 51820 || chainSum(p[:20], 0) != 0xffff {
		t.Fatalf("неверный наружный пакет: %v", p)
	}
	back := append([]byte(nil), p...)
	copy(back[12:16], []byte{5, 6, 7, 8})
	binary.BigEndian.PutUint16(back[20:], 51820)
	binary.BigEndian.PutUint16(back[22:], chainPort)
	c.Write(back)
	wg.SetReadDeadline(time.Now().Add(2 * time.Second))
	m, err := wg.Read(buf)
	if err != nil || string(buf[:m]) != "handshake" {
		t.Fatalf("ответ не дошёл: %v %q", err, buf[:m])
	}

	syn := make([]byte, 44)
	syn[0], syn[9], syn[32], syn[33] = 0x45, 6, 0x60, 0x02
	syn[40], syn[41] = 2, 4
	binary.BigEndian.PutUint16(syn[42:], 1460)
	tun.in <- syn
	k, _ := c.Apps().ReadPacket(buf)
	if binary.BigEndian.Uint16(buf[42:k]) != chainMSS {
		t.Fatal("MSS не уменьшен")
	}
	if chainSum(buf[20:k], uint32(k-20)+6) != 0xffff {
		t.Fatal("контрольная сумма TCP неверна")
	}

	quic := make([]byte, 40)
	quic[0], quic[9] = 0x45, 17
	binary.BigEndian.PutUint16(quic[22:], 443)
	tun.in <- quic
	select {
	case r := <-tun.out:
		if r[9] != 1 {
			t.Fatal("ждали ICMP «недоступно»")
		}
	case <-time.After(2 * time.Second):
		t.Fatal("QUIC не отклонён")
	}
}
