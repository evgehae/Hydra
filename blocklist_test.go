package hydra

import "testing"

func TestBlockList(t *testing.T) {
	defer SetBlockList("")
	if n := SetBlockList("# список\nads.example.com\n*.tracker.net\ncom\nbad line here\n"); n != 2 {
		t.Fatalf("принято %d, нужно 2", n)
	}
	for _, name := range []string{"ads.example.com", "x.ads.example.com", "a.tracker.net"} {
		if !blocked(name) {
			t.Fatalf("%s должен блокироваться", name)
		}
	}
	for _, name := range []string{"example.com", "claude.ai", "com"} {
		if blocked(name) {
			t.Fatalf("%s не должен блокироваться", name)
		}
	}
	SetBlockList("")
	if blockActive() || blocked("ads.example.com") {
		t.Fatal("пустой список выключает блокировку")
	}
}
