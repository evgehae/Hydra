package hydra

import "testing"

func TestDecodeCPS_hexTag(t *testing.T) {
	p := DecodeCPS(`<b 0xce000001>`)
	if len(p) != 4 || p[0] != 0xce || p[3] != 0x01 {
		t.Fatalf("got %x", p)
	}
}

func TestDecodeCPS_random(t *testing.T) {
	p := DecodeCPS(`<r 16>`)
	if len(p) != 16 {
		t.Fatalf("len %d", len(p))
	}
}

func TestAWGInitChain_order(t *testing.T) {
	ch := AWGInitChain(`<b 0xaa>`, ``, `<b 0xbb>`, ``, ``)
	if len(ch) != 2 || ch[0][0] != 0xaa || ch[1][0] != 0xbb {
		t.Fatalf("%v", ch)
	}
}

func TestParseWGConfig_I1(t *testing.T) {
	conf := `[Interface]
PrivateKey = 0P+TOyNuWDYkWlpUcoOlLBAkcfye6LSltwb4YsuMnk0=
Address = 172.16.0.2
Jc = 4
Jmin = 40
Jmax = 70
I1 = <b 0xdeadbeef>

[Peer]
PublicKey = bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo=
Endpoint = 162.159.192.1:2408
`
	a, err := ParseWGConfig(conf)
	if err != nil {
		t.Fatal(err)
	}
	if a.Jc != 4 || a.I1 == "" || !stringsContains(a.I1, "deadbeef") {
		t.Fatalf("jc=%d i1=%q", a.Jc, a.I1)
	}
}

func stringsContains(s, sub string) bool {
	return len(s) >= len(sub) && (s == sub || len(sub) == 0 ||
		(func() bool {
			for i := 0; i+len(sub) <= len(s); i++ {
				if s[i:i+len(sub)] == sub {
					return true
				}
			}
			return false
		})())
}
