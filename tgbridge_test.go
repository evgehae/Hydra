package hydra

import "testing"

func TestTGBPacketLen(t *testing.T) {
	cases := []struct {
		tag  byte
		in   []byte
		want int
	}{
		{0xef, []byte{2}, 9},
		{0xef, []byte{0x7f, 1, 0, 0}, 8},
		{0xef, []byte{0x7f, 1}, 0},
		{0xee, []byte{8, 0, 0, 0}, 12},
		{0xdd, []byte{8, 0, 0, 0x80}, 12},
		{0xdd, []byte{8, 0}, 0},
	}
	for i, c := range cases {
		if got := tgbPacketLen(c.tag, c.in); got != c.want {
			t.Fatalf("case %d: %d, want %d", i, got, c.want)
		}
	}
}
