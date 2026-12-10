package hydra

import (
	"crypto/rand"
	"encoding/binary"
	"encoding/hex"
	"strconv"
	"strings"
	"time"
)

// AmneziaWG CPS (Custom Protocol Signature) для I1–I5.
// Для WARP сервер — обычный WireGuard: S1–S4/H1–H4 на сервере не совпадают с клиентом,
// поэтому на WARP безопасны Jc + I1–I5 (только исходящие обманки). S1≠0 ломает handshake с Cloudflare.
//
// Синтаксис (подмножество Amnezia):
//
//	<b 0xDEADBEEF...>  — фиксированные байты (hex)
//	<r N> / <rc N>     — N случайных байт
//	<t>                — unix time uint32 BE
//	сырой hex без тегов — тоже байты

// DecodeCPS разбирает одну строку I1/I2/… в UDP-payload. Пустая / битая → nil.
func DecodeCPS(s string) []byte {
	s = strings.TrimSpace(s)
	if s == "" {
		return nil
	}
	var out []byte
	i := 0
	for i < len(s) {
		for i < len(s) && (s[i] == ' ' || s[i] == '\t' || s[i] == '\n' || s[i] == '\r') {
			i++
		}
		if i >= len(s) {
			break
		}
		if s[i] == '<' {
			end := strings.IndexByte(s[i:], '>')
			if end < 0 {
				break
			}
			tag := strings.TrimSpace(s[i+1 : i+end])
			i += end + 1
			low := strings.ToLower(tag)
			switch {
			case strings.HasPrefix(low, "b "):
				hx := strings.TrimSpace(tag[2:])
				hx = strings.TrimPrefix(strings.ToLower(hx), "0x")
				hx = strings.ReplaceAll(hx, " ", "")
				if len(hx)%2 == 1 {
					hx = "0" + hx
				}
				b, err := hex.DecodeString(hx)
				if err == nil {
					out = append(out, b...)
				}
			case strings.HasPrefix(low, "rc ") || strings.HasPrefix(low, "r "):
				parts := strings.Fields(tag)
				n := 0
				if len(parts) >= 2 {
					n, _ = strconv.Atoi(parts[1])
				}
				if n > 0 && n <= 2048 {
					b := make([]byte, n)
					_, _ = rand.Read(b)
					out = append(out, b...)
				}
			case low == "t":
				var tb [4]byte
				binary.BigEndian.PutUint32(tb[:], uint32(time.Now().Unix()))
				out = append(out, tb[:]...)
			}
			continue
		}
		// сырой hex до следующего '<' или конца
		j := i
		for j < len(s) && s[j] != '<' {
			j++
		}
		hx := strings.ReplaceAll(strings.TrimSpace(s[i:j]), " ", "")
		hx = strings.TrimPrefix(strings.ToLower(hx), "0x")
		if len(hx) >= 2 {
			if len(hx)%2 == 1 {
				hx = "0" + hx
			}
			if b, err := hex.DecodeString(hx); err == nil {
				out = append(out, b...)
			}
		}
		i = j
	}
	if len(out) == 0 {
		return nil
	}
	return out
}

// AWGInitChain — пакеты I1…I5 (в порядке), которые шлются перед junk и handshake.
func AWGInitChain(i1, i2, i3, i4, i5 string) [][]byte {
	var out [][]byte
	for _, s := range []string{i1, i2, i3, i4, i5} {
		if p := DecodeCPS(s); len(p) > 0 {
			out = append(out, p)
		}
	}
	return out
}

// AWGPrefix — полный клиентский пролог AmneziaWG для WARP:
// I1–I5 (если есть) → опциональная сигнатура (stun/quic/…) → Jc junk.
// Не трогает формат handshake (S1=0), иначе Cloudflare не ответит.
func AWGPrefix(sig string, jc, jmin, jmax int, i1, i2, i3, i4, i5 string) [][]byte {
	out := AWGInitChain(i1, i2, i3, i4, i5)
	out = append(out, WGPrefix(sig, jc, jmin, jmax)...)
	return out
}

// GenerateClientI1 — CPS I1 для нового слота. Патч 73: настоящий QUIC Initial (1250 байт, как в рабочем
// стороннем конфиге) вместо заголовка с неверной длиной и случайным хвостом в 320–400 байт.
func GenerateClientI1() string {
	names := []string{"www.microsoft.com", "cdn.jsdelivr.net", "www.google.com", "www.apple.com", "www.vk.com", "ya.ru", "www.ozon.ru"}
	rb := make([]byte, 1)
	_, _ = rand.Read(rb)
	buf, err := BuildFakeQUICInitial(names[int(rb[0])%len(names)], 1250)
	if err != nil || len(buf) == 0 {
		buf = BuildQUICLike()
	}
	return "<b 0x" + hex.EncodeToString(buf) + ">"
}

// ApplyAmneziaClientProfile — j4 + I1 для WARP (S1=0).
func ApplyAmneziaClientProfile(a *Account) {
	if a == nil {
		return
	}
	if a.Jc <= 0 {
		a.Jc = 4
	}
	if a.Jmin <= 0 {
		a.Jmin = 40
	}
	if a.Jmax < a.Jmin {
		a.Jmax = 70
	}
	a.S1, a.S2, a.S3, a.S4 = 0, 0, 0, 0
	if a.H1 == 0 {
		a.H1, a.H2, a.H3, a.H4 = 1, 2, 3, 4
	}
	if strings.TrimSpace(a.I1) == "" {
		a.I1 = GenerateClientI1()
	}
}
