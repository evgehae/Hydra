package hydra

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/hex"
	"errors"
	"fmt"
	"net"
	"strconv"
	"strings"
	"sync"
)

// WireGuard-транспорт: для обычных конфигураций WARP (как у wgcf) и для своих.
// Адреса WireGuard-серверов Cloudflare (162.159.192/193/195.x, 188.114.96-99.x)
// относятся к другим префиксам, чем MASQUE (162.159.198.x), и многие провайдеры
// маршрутизируют их в другие дата-центры (например, FRA вместо DME).

// UserJunk — явные Jc/Jmin/Jmax из UI (0 = не переопределять стратегию).
var userJunk struct {
	mu                 sync.Mutex
	Jc, Jmin, Jmax     int
}

// SetUserJunk задаёт junk из настроек приложения. Jc=0 → авто.
func SetUserJunk(jc, jmin, jmax int) {
	userJunk.mu.Lock()
	userJunk.Jc, userJunk.Jmin, userJunk.Jmax = jc, jmin, jmax
	userJunk.mu.Unlock()
}

func applyUserJunk(jc, jmin, jmax int) (int, int, int) {
	userJunk.mu.Lock()
	defer userJunk.mu.Unlock()
	if userJunk.Jc > 0 {
		jc = userJunk.Jc
		if userJunk.Jmin > 0 {
			jmin = userJunk.Jmin
		}
		if userJunk.Jmax > jmin {
			jmax = userJunk.Jmax
		}
	}
	return jc, jmin, jmax
}

// IsWGInit: это начало рукопожатия WireGuard (сообщение типа 1, 148 байт)?
func IsWGInit(p []byte) bool {
	return len(p) == 148 && p[0] == 1 && p[1] == 0 && p[2] == 0 && p[3] == 0
}

// GenJunk — «мусорные» пакеты случайной длины, которые отправляются перед
// рукопожатием (как Jc/Jmin/Jmax в AmneziaWG). Настоящий сервер WireGuard их
// просто отбрасывает, а оборудование провайдера теряет сигнатуру WireGuard.
func GenJunk(count, minLen, maxLen int) [][]byte {
	if count <= 0 {
		return nil
	}
	if minLen < 1 {
		minLen = 40
	}
	if maxLen < minLen {
		maxLen = minLen + 30
	}
	out := make([][]byte, count)
	for i := range out {
		r := make([]byte, 1)
		rand.Read(r)
		n := minLen + int(r[0])%(maxLen-minLen+1)
		b := make([]byte, n)
		rand.Read(b)
		if b[0] >= 1 && b[0] <= 4 { // не похоже на сообщения WireGuard
			b[0] = 0xA5
		}
		out[i] = b
	}
	return out
}

func b64ToHex(s string) (string, error) {
	b, err := base64.StdEncoding.DecodeString(strings.TrimSpace(s))
	if err != nil || len(b) != 32 {
		return "", errors.New("ключ WireGuard должен быть 32 байта в base64")
	}
	return hex.EncodeToString(b), nil
}

// WGUAPI строит конфигурацию в формате UAPI wireguard-go; endpoint — адрес
// локального переходника.
func WGUAPI(acc *Account, endpoint string) (string, error) {
	priv, err := b64ToHex(acc.PrivateKey)
	if err != nil {
		return "", fmt.Errorf("PrivateKey: %w", err)
	}
	pub, err := b64ToHex(acc.PeerPublicKey)
	if err != nil {
		return "", fmt.Errorf("PublicKey: %w", err)
	}
	return "private_key=" + priv + "\npublic_key=" + pub + "\nendpoint=" + endpoint +
		"\npersistent_keepalive_interval=" + strconv.Itoa(wgKeepalive()) + "\nallowed_ip=0.0.0.0/0\nallowed_ip=::/0\n", nil
}

func withMask(a string, bits int) string {
	if strings.Contains(a, "/") {
		return a
	}
	return fmt.Sprintf("%s/%d", a, bits)
}

// WGConfig — обычный файл .conf: его можно вставить в любое приложение WireGuard/AmneziaWG.
func (a *Account) WGConfig() string {
	var addrs []string
	if a.AddrV4 != "" {
		addrs = append(addrs, withMask(a.AddrV4, 32))
	}
	if a.AddrV6 != "" {
		addrs = append(addrs, withMask(a.AddrV6, 128))
	}
	var sb strings.Builder
	sb.WriteString("[Interface]\n")
	fmt.Fprintf(&sb, "PrivateKey = %s\n", a.PrivateKey)
	fmt.Fprintf(&sb, "Address = %s\nDNS = 1.1.1.1, 1.0.0.1\nMTU = 1280\n", strings.Join(addrs, ", "))
	if a.Jc > 0 || a.S1 > 0 || a.H1 > 0 || a.I1 != "" {
		s1, s2, s3, s4 := a.S1, a.S2, a.S3, a.S4
		h1, h2, h3, h4 := a.H1, a.H2, a.H3, a.H4
		if h1 == 0 {
			h1 = 1
		}
		if h2 == 0 {
			h2 = 2
		}
		if h3 == 0 {
			h3 = 3
		}
		if h4 == 0 {
			h4 = 4
		}
		fmt.Fprintf(&sb, "Jc = %d\nJmin = %d\nJmax = %d\n", a.Jc, a.Jmin, a.Jmax)
		fmt.Fprintf(&sb, "S1 = %d\nS2 = %d\nS3 = %d\nS4 = %d\n", s1, s2, s3, s4)
		fmt.Fprintf(&sb, "H1 = %d\nH2 = %d\nH3 = %d\nH4 = %d\n", h1, h2, h3, h4)
		if a.I1 != "" {
			fmt.Fprintf(&sb, "I1 = %s\n", a.I1)
		}
		if a.I2 != "" {
			fmt.Fprintf(&sb, "I2 = %s\n", a.I2)
		}
		if a.I3 != "" {
			fmt.Fprintf(&sb, "I3 = %s\n", a.I3)
		}
		if a.I4 != "" {
			fmt.Fprintf(&sb, "I4 = %s\n", a.I4)
		}
		if a.I5 != "" {
			fmt.Fprintf(&sb, "I5 = %s\n", a.I5)
		}
	}
	sb.WriteString("\n[Peer]\n")
	fmt.Fprintf(&sb, "PublicKey = %s\nAllowedIPs = 0.0.0.0/0, ::/0\nEndpoint = %s\nPersistentKeepalive = 25\n", a.PeerPublicKey, a.EndpointV4)
	return sb.String()
}

// ParseWGConfig разбирает .conf (WireGuard или AmneziaWG).
// Патч 66: I1–I5 (CPS) сохраняются и уходят в UDP-пролог перед handshake;
// Jc/Jmin/Jmax — junk; S1–S4/H1–H4 пишутся в аккаунт (для своих AWG-серверов),
// на WARP (Cloudflare) при S1≠0 handshake ломается — в раннере для CF S1 игнорируется.
func ParseWGConfig(text string) (*Account, error) {
	acc := &Account{Kind: "wg", Custom: true, ID: "custom"}
	section := ""
	for _, line := range strings.Split(text, "\n") {
		line = strings.TrimSpace(line)
		if i := strings.IndexAny(line, "#;"); i >= 0 {
			line = strings.TrimSpace(line[:i])
		}
		if line == "" {
			continue
		}
		if strings.HasPrefix(line, "[") {
			section = strings.ToLower(strings.Trim(line, "[]"))
			continue
		}
		k, v, ok := strings.Cut(line, "=")
		if !ok {
			continue
		}
		k = strings.ToLower(strings.TrimSpace(k))
		v = strings.TrimSpace(v)
		switch section {
		case "interface":
			switch k {
			case "privatekey":
				acc.PrivateKey = v
			case "address":
				for _, a := range strings.Split(v, ",") {
					a = strings.TrimSpace(a)
					ip := strings.Split(a, "/")[0]
					if p := net.ParseIP(ip); p != nil {
						if p.To4() != nil && acc.AddrV4 == "" {
							acc.AddrV4 = ip
						} else if p.To4() == nil && acc.AddrV6 == "" {
							acc.AddrV6 = ip
						}
					}
				}
			case "jc":
				acc.Jc, _ = strconv.Atoi(v)
			case "jmin":
				acc.Jmin, _ = strconv.Atoi(v)
			case "jmax":
				acc.Jmax, _ = strconv.Atoi(v)
			case "s1":
				acc.S1, _ = strconv.Atoi(v)
			case "s2":
				acc.S2, _ = strconv.Atoi(v)
			case "s3":
				acc.S3, _ = strconv.Atoi(v)
			case "s4":
				acc.S4, _ = strconv.Atoi(v)
			case "h1":
				acc.H1, _ = strconv.Atoi(v)
			case "h2":
				acc.H2, _ = strconv.Atoi(v)
			case "h3":
				acc.H3, _ = strconv.Atoi(v)
			case "h4":
				acc.H4, _ = strconv.Atoi(v)
			case "i1":
				acc.I1 = v
			case "i2":
				acc.I2 = v
			case "i3":
				acc.I3 = v
			case "i4":
				acc.I4 = v
			case "i5":
				acc.I5 = v
			}
		case "peer":
			switch k {
			case "publickey":
				acc.PeerPublicKey = v
			case "endpoint":
				acc.EndpointV4 = v
			}
		}
	}
	if _, err := b64ToHex(acc.PrivateKey); err != nil {
		return nil, errors.New("в [Interface] нет корректного PrivateKey")
	}
	if _, err := b64ToHex(acc.PeerPublicKey); err != nil {
		return nil, errors.New("в [Peer] нет корректного PublicKey")
	}
	if _, _, err := net.SplitHostPort(acc.EndpointV4); err != nil {
		return nil, errors.New("в [Peer] нет корректного Endpoint (хост:порт)")
	}
	if acc.AddrV4 == "" {
		acc.AddrV4 = "172.16.0.2"
	}
	return acc, nil
}

// BuildQUICLike — пакет, похожий на заголовок QUIC Initial (108 байт), как первый
// пакет Варвары в её захвате: длинный заголовок, версия 1, DCID 8 байт, длина 90.
func BuildQUICLike() []byte {
	b := make([]byte, 108)
	rand.Read(b)
	b[0] = 0xC0
	b[1], b[2], b[3], b[4] = 0, 0, 0, 1
	b[5] = 8
	b[14], b[15] = 0, 0
	b[16], b[17] = 0x40, 90
	return b
}

// BuildSTUNLike — пакет, похожий на запрос STUN Binding (20 байт, magic cookie 2112A442).
func BuildSTUNLike() []byte {
	b := make([]byte, 20)
	rand.Read(b)
	b[0], b[1], b[2], b[3] = 0, 1, 0, 0
	b[4], b[5], b[6], b[7] = 0x21, 0x12, 0xA4, 0x42
	return b
}

// BuildDNSLike — валидный DNS-запрос (A cloudflare.com).
// DPI часто пропускает «обычный» DNS, а WG-рукопожатие после него не режет.
func BuildDNSLike() []byte {
	return []byte{
		0x12, 0x34, // ID
		0x01, 0x00, // flags: RD
		0x00, 0x01, // QDCOUNT
		0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
		0x0a, 'c', 'l', 'o', 'u', 'd', 'f', 'l', 'a', 'r', 'e',
		0x03, 'c', 'o', 'm', 0x00,
		0x00, 0x01, // QTYPE A
		0x00, 0x01, // QCLASS IN
	}
}

// BuildSIPLike — короткий SIP OPTIONS (как от VoIP-клиентов).
func BuildSIPLike() []byte {
	id := make([]byte, 8)
	rand.Read(id)
	hexdigits := "0123456789abcdef"
	hx := make([]byte, 16)
	for i := 0; i < 8; i++ {
		hx[i*2] = hexdigits[id[i]>>4]
		hx[i*2+1] = hexdigits[id[i]&0xf]
	}
	tag := string(hx[:8])
	cid := string(hx[8:])
	s := "OPTIONS sip:cloudflare.com SIP/2.0\r\n" +
		"Via: SIP/2.0/UDP 192.168.1.1:5060;branch=z9hG4bK" + tag + "\r\n" +
		"From: <sip:user@local>;tag=" + tag + "\r\n" +
		"To: <sip:cloudflare.com>\r\n" +
		"Call-ID: " + cid + "@hydra\r\n" +
		"CSeq: 1 OPTIONS\r\n" +
		"Content-Length: 0\r\n\r\n"
	return []byte(s)
}

// BuildH3InitialLike — полный QUIC Initial с CRYPTO (SNI ya.ru), ~1200 байт.
func BuildH3InitialLike() []byte {
	pkt, err := BuildFakeQUICInitial("ya.ru", 1200)
	if err != nil || len(pkt) == 0 {
		return BuildQUICLike()
	}
	return pkt
}

// WGPrefix — «пролог» перед каждым рукопожатием WireGuard.
// sig: stun | quic | qv | dns | sip | h3 | "" (только junk).
// Сервер Cloudflare всё лишнее отбрасывает; DPI видит «разрешённый» трафик.
func WGPrefix(sig string, jc, jmin, jmax int) [][]byte {
	var out [][]byte
	switch sig {
	case "quic", "qv":
		out = append(out, BuildQUICLike())
	case "stun":
		out = append(out, BuildSTUNLike())
	case "dns":
		out = append(out, BuildDNSLike())
	case "sip":
		out = append(out, BuildSIPLike())
	case "h3":
		out = append(out, BuildH3InitialLike())
	}
	// "qv" — точная копия захвата Варвары: QUIC-like + сразу junk, без доп. 4 пакетов.
	// Для остальных sig (кроме пустого) добавляем 4 средних junk-пакета.
	if sig != "" && sig != "qv" {
		out = append(out, GenJunk(4, 80, 120)...)
	}
	return append(out, GenJunk(jc, jmin, jmax)...)
}

// Подсети WireGuard-серверов Cloudflare (по данным Варвары). Разные подсети
// по-разному маршрутизируются провайдерами: на одном Wi-Fi 162.159.192.x ведёт в HEL,
// а 188.114.x — во FRA, тогда как MASQUE (162.159.198.x) — в DME.
var wgSubnets = []string{
	"162.159.192", "188.114.97", "188.114.96", "162.159.193", "162.159.195",
	"188.114.98", "188.114.99", "8.34.70", "8.34.146", "8.35.211",
	"8.39.125", "8.39.204", "8.39.214", "8.47.69", "8.6.112",
}

// WGStrategies — способы подключиться по WireGuard: адрес × порт × пролог.
func WGStrategies(acc *Account) []Strategy {
	if acc == nil || acc.Kind != "wg" {
		return nil
	}
	mk := func(ep, sig string, jc, jmin, jmax int, alias string) Strategy {
		p := map[string]string{"endpoint": ep}
		if sig != "" {
			p["sig"] = sig
		}
		if jc > 0 {
			p["jc"] = strconv.Itoa(jc)
			p["jmin"] = strconv.Itoa(jmin)
			p["jmax"] = strconv.Itoa(jmax)
		}
		return Strategy{ID: fmt.Sprintf("wg/%s/%s", ep, alias), Transport: "wg", Params: p}
	}
	// близнец стратегии с reserved-байтами из client_id (так подключаются клиенты WARP)
	rsv := acc.ClientID != "" && !acc.Custom
	mkr := func(ep, sig string, jc, jmin, jmax int, alias string) Strategy {
		s := mk(ep, sig, jc, jmin, jmax, alias+"r")
		s.Params["rsv"] = "1"
		return s
	}
	var out []Strategy
	if acc.Custom {
		// своя конфигурация: сначала ровно как написано, потом тот же адрес с прологом или без него
		out = append(out, mk(acc.EndpointV4, "", acc.Jc, acc.Jmin, acc.Jmax, "cfg"))
		if acc.Jc == 0 {
			out = append(out, mk(acc.EndpointV4, "quic", 3, 41, 78, "q3"))
		} else {
			out = append(out, mk(acc.EndpointV4, "", 0, 0, 0, "plain"))
		}
		return out
	}
	hosts := []string{}
	seen := map[string]bool{}
	add := func(h string) {
		if h != "" && net.ParseIP(h) != nil && !seen[h] {
			seen[h] = true
			hosts = append(hosts, h)
		}
	}
	// 1) адрес из аккаунта и проверенный у Варвары 162.159.192.3 — с разными прологами
	// 162.159.192.4 работал на Билайне, 188.114.96.41 — адрес из захвата Варвары,
	// 188.114.96.139:2408 — адрес, на котором Варвара подключалась в декабре 2026 (QUIC-фейк с SNI cdn.jsdelivr.net, выход FRA)
	// 8.6.112.0 и 8.47.69.0 — адреса «.0» из конфигов, которые на МТС работали быстро (ютуб, WhatsApp, Telegram)
	first := []string{hostOnly(acc.EndpointV4), "8.6.112.0", "162.159.192.3", "8.47.69.0", "162.159.192.4", "188.114.96.41", "162.159.192.6", "188.114.96.139"}
	for _, h := range first {
		add(h)
	}
	for _, h := range hosts {
		ep := net.JoinHostPort(h, "2408")
		// проверенные прологи
		out = append(out, mk(ep, "quic", 3, 41, 78, "q3"))
		// STUN сразу после QUIC: если у QUIC-пролога «рукопожатие есть, данных нет», следующий шанс — другой тип пролога
		out = append(out, mk(ep, "stun", 3, 41, 78, "s3"))
		if rsv {
			out = append(out, mkr(ep, "quic", 3, 41, 78, "q3"))
		}
		out = append(out, mk(ep, "qv", 4, 50, 80, "v4"))
		if rsv {
			out = append(out, mkr(ep, "qv", 4, 50, 80, "v4"))
		}
		// новые типы пролога: dns / sip / полный h3-Initial
		out = append(out, mk(ep, "dns", 3, 41, 78, "d3"))
		out = append(out, mk(ep, "sip", 3, 41, 78, "p3"))
		out = append(out, mk(ep, "h3", 2, 50, 80, "h3"))
		out = append(out, mk(ep, "", 4, 40, 70, "j4"))
		// Патч 56: наборы мусора из чата WARP при массовых отвалах (jc=16/40/70 и jc=6/10/50)
		out = append(out, mk(ep, "", 16, 40, 70, "j16"))
		out = append(out, mk(ep, "", 6, 10, 50, "j6"))
		out = append(out, mk(ep, "", 0, 0, 0, "plain"))
		if rsv {
			out = append(out, mkr(ep, "", 0, 0, 0, "plain"))
		}
	}
	// 1б) другие UDP-порты WARP: провайдеры нередко режут именно 2408, а 4500/1701/500/5279/2506/8886/7156 проходят
	// (так подключаются рабочие конфиги пользователей: 162.159.192.1:5279, 188.114.96.10:1701, 8.39.125.5:2506,
	// 188.114.99.7:8886, 8.6.112.4:1701). QUIC-пролог и SIP-пролог на каждом порту.
	idSeen := map[string]bool{}
	for _, st := range out {
		idSeen[st.ID] = true
	}
	addPort := func(h, port, sig, alias string) {
		st := mk(net.JoinHostPort(h, port), sig, 3, 41, 78, alias)
		if !idSeen[st.ID] {
			idSeen[st.ID] = true
			out = append(out, st)
		}
	}
	for _, pair := range [][2]string{{"162.159.192.1", "5279"}, {"188.114.96.10", "1701"}, {"8.39.125.5", "2506"}, {"188.114.99.7", "8886"}, {"8.6.112.4", "1701"}} {
		addPort(pair[0], pair[1], "quic", "q3")
	}
	for _, h := range []string{"162.159.192.3", "188.114.96.10", "8.39.125.5", "188.114.99.7"} {
		for _, port := range []string{"4500", "1701", "500", "5279", "2506", "8886", "7156"} {
			addPort(h, port, "quic", "q3")
			addPort(h, port, "sip", "p3")
		}
	}
	// 2) по одному адресу из каждой подсети (разные подсети — разные дата-центры)
	for _, host := range []int{3, 1} {
		for _, sub := range wgSubnets {
			h := fmt.Sprintf("%s.%d", sub, host)
			if seen[h] {
				continue
			}
			seen[h] = true
			out = append(out, mk(net.JoinHostPort(h, "2408"), "quic", 3, 41, 78, "q3"))
			if rsv {
				out = append(out, mkr(net.JoinHostPort(h, "2408"), "quic", 3, 41, 78, "q3"))
			}
			// q3 на части сетей даёт «рукопожатие есть, данных нет»: добавляем STUN- и h3-прологи
			out = append(out, mk(net.JoinHostPort(h, "2408"), "stun", 3, 41, 78, "s3"))
			out = append(out, mk(net.JoinHostPort(h, "2408"), "h3", 2, 50, 80, "h3"))
		}
	}
	// 3) другие порты: некоторые провайдеры режут именно 2408
	for _, port := range []string{"500", "4500", "1701"} {
		out = append(out, mk(net.JoinHostPort("162.159.192.3", port), "quic", 3, 41, 78, "q3"))
	}
	return out
}

// Interleave перемешивает два списка стратегий пачками по chunk: так запасной
// протокол начинает пробоваться сразу, а не после десятков попыток основного.
func Interleave(a, b []Strategy, chunk int) []Strategy {
	if chunk < 1 {
		chunk = 3
	}
	var out []Strategy
	for len(a) > 0 || len(b) > 0 {
		n := chunk
		if n > len(a) {
			n = len(a)
		}
		out = append(out, a[:n]...)
		a = a[n:]
		n = chunk
		if n > len(b) {
			n = len(b)
		}
		out = append(out, b[:n]...)
		b = b[n:]
	}
	return out
}

// Keepalive WireGuard: на сотовой сети операторы рвут простаивающие потоки (медиана жизни потока ~4,5 мин),
// поэтому там пакет «я жив» уходит чаще. Значение задаёт мобильная обёртка по типу сети.
var (
	wgKMu          sync.Mutex
	wgKeepaliveSec = 25
)

// SetWGKeepalive задаёт интервал keepalive (секунды); вне 5..60 возвращается значение по умолчанию.
func SetWGKeepalive(sec int) {
	if sec < 5 || sec > 60 {
		sec = 25
	}
	wgKMu.Lock()
	wgKeepaliveSec = sec
	wgKMu.Unlock()
}

func wgKeepalive() int {
	wgKMu.Lock()
	defer wgKMu.Unlock()
	return wgKeepaliveSec
}
