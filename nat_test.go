//go:build usque

package hydra

import (
	"bytes"
	"testing"
)

func TestNATStalePacketFirst(t *testing.T) {
	SetTunAddr("11.196.176.57")
	defer SetTunAddr("")
	m := &memTun{wgAddr: []byte{172, 16, 0, 2}}
	pkt := func(src, dst []byte) []byte {
		p := make([]byte, 40)
		p[0], p[9] = 0x45, 6
		copy(p[12:], src)
		copy(p[16:], dst)
		return p
	}
	srv := []byte{1, 1, 1, 1}
	m.natOut(pkt([]byte{192, 168, 0, 240}, srv)) // хвост старой сети приходит первым
	out := pkt([]byte{11, 196, 176, 57}, srv)
	m.natOut(out)
	if !bytes.Equal(out[12:16], m.wgAddr) {
		t.Fatalf("исходящий не подменён: %v", out[12:16])
	}
	in := pkt(srv, m.wgAddr)
	m.natIn(in)
	if !bytes.Equal(in[16:20], []byte{11, 196, 176, 57}) {
		t.Fatalf("ответ ушёл не туда: %v", in[16:20])
	}
}
