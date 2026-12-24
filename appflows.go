package hydra

import (
	"encoding/binary"
	"fmt"
	"net"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// Патч 46: подробная статистика трафика приложений ПО АДРЕСАМ.
// Раньше в отчёте было только «сколько SYN и SYN-ACK всего». Теперь ядро помнит по каждому адресу назначения:
// сколько соединений открыто, сколько ответов пришло, сколько RST, задержку SYN→SYN-ACK, объём; а имена хостов
// берёт из DNS-ответов, проходящих через туннель. Отчёт показывает, ЧТО ИМЕННО не отвечает (например,
// rr3---sn-….googlevideo.com), а не «ютуб серый».

type flowKey struct {
	ip    [4]byte
	port  uint16
	proto byte
}

type flowStat struct {
	syn, synack, rst int
	udpOut, udpIn    int
	txB, rxB         uint64
	first, last      time.Time
	synAt            time.Time
	rttSum           time.Duration
	rttN, slow       int
	// Патч 117: байты данных TCP (без заголовков) и отметки начала текущего окна детектора.
	dataOut, dataIn uint64
	mOut, mIn, mRx  uint64
	mTx             uint64
	mSyn            int
}

var (
	flowMu  sync.Mutex
	flowMap = map[flowKey]*flowStat{}
	ipNames = map[[4]byte]string{}
	// Патч 88: что приложения спрашивали у DNS по семействам имён (даже если до соединения дело не дошло).
	dnsFam = map[string]*dnsFamStat{}
	// Сколько раз приложению ответили «IPv6 недостижим» (оно после этого идёт по IPv4).
	v6Unreach int64
)

// dnsFamStat — ответы DNS по семейству имён: сколько раз пришли адреса IPv4, IPv6 и сколько ответов были пустыми.
type dnsFamStat struct{ a4, a6, empty int }

const maxFlows = 1500

// ResetAppFlows очищает таблицу потоков (вызывается при старте ядра: отчёт показывает текущую сессию).
func ResetAppFlows() {
	flowMu.Lock()
	flowMap = map[flowKey]*flowStat{}
	ipNames = map[[4]byte]string{}
	dnsFam = map[string]*dnsFamStat{}
	atomic.StoreInt64(&v6Unreach, 0)
	flowMu.Unlock()
}

func flowGet(k flowKey, now time.Time) *flowStat {
	f := flowMap[k]
	if f != nil {
		return f
	}
	if len(flowMap) >= maxFlows {
		for kk, ff := range flowMap {
			if now.Sub(ff.last) > 10*time.Minute {
				delete(flowMap, kk)
			}
		}
		if len(flowMap) >= maxFlows { // всё свежее: сбрасываем половину
			n := 0
			for kk := range flowMap {
				delete(flowMap, kk)
				if n++; n > maxFlows/2 {
					break
				}
			}
		}
	}
	f = &flowStat{first: now}
	flowMap[k] = f
	return f
}

// flowOut: пакет от приложения (p — целый IPv4-пакет, ihl — длина IP-заголовка).
func flowOut(p []byte, ihl int) {
	proto := p[9]
	if proto != 6 && proto != 17 {
		return
	}
	var k flowKey
	copy(k.ip[:], p[16:20])
	k.port = binary.BigEndian.Uint16(p[ihl+2:])
	k.proto = proto
	if proto == 17 && (k.port == 53 || k.port == 123) {
		return
	}
	now := time.Now()
	flowMu.Lock()
	f := flowGet(k, now)
	f.last = now
	f.txB += uint64(len(p))
	if proto == 6 {
		f.dataOut += tcpPayload(p, ihl)
		if len(p) >= ihl+14 && p[ihl+13]&0x12 == 0x02 {
			f.syn++
			f.synAt = now
		}
	} else {
		f.udpOut++
	}
	flowMu.Unlock()
}

// flowIn: пакет из туннеля к приложению.
func flowIn(p []byte, ihl int) {
	proto := p[9]
	if proto != 6 && proto != 17 {
		return
	}
	var k flowKey
	copy(k.ip[:], p[12:16])
	k.port = binary.BigEndian.Uint16(p[ihl:])
	k.proto = proto
	if proto == 17 && k.port == 53 {
		learnDNSNames(p, ihl)
		return
	}
	now := time.Now()
	flowMu.Lock()
	f := flowMap[k]
	if f == nil {
		flowMu.Unlock()
		return // ответ на то, чего не видели (поток начался до старта ядра)
	}
	f.last = now
	f.rxB += uint64(len(p))
	if len(p) >= 1000 {
		bigIn.Add(1)
	}
	if proto == 6 {
		f.dataIn += tcpPayload(p, ihl)
		if len(p) >= ihl+14 {
			fl := p[ihl+13]
			if fl&0x12 == 0x12 {
				f.synack++
				if !f.synAt.IsZero() {
					d := now.Sub(f.synAt)
					f.rttSum += d
					f.rttN++
					if d > time.Second {
						f.slow++
					}
					f.synAt = time.Time{}
				}
			} else if fl&0x04 != 0 {
				f.rst++
			}
		}
	} else {
		f.udpIn++
	}
	flowMu.Unlock()
}

// learnDNSNames разбирает DNS-ответ и запоминает «адрес → имя, которое спрашивали».
func learnDNSNames(p []byte, ihl int) {
	if len(p) < ihl+8+12 {
		return
	}
	d := p[ihl+8:]
	if d[2]&0x80 == 0 {
		return
	}
	qd := int(binary.BigEndian.Uint16(d[4:]))
	an := int(binary.BigEndian.Uint16(d[6:]))
	if qd != 1 {
		return
	}
	i := 12
	var labels []string
	for {
		if i >= len(d) {
			return
		}
		l := int(d[i])
		i++
		if l == 0 {
			break
		}
		if l&0xC0 != 0 || i+l > len(d) {
			return
		}
		labels = append(labels, string(d[i:i+l]))
		i += l
	}
	name := strings.Join(labels, ".")
	if name == "" {
		return
	}
	if an == 0 { // Патч 88: пустой ответ (NXDOMAIN, нет записей) — запоминаем по семейству имён
		noteDNSFam(name, 0, 0, true)
		return
	}
	i += 4
	var n4, n6 int
	defer func() { noteDNSFam(name, n4, n6, false) }()
	for k := 0; k < an; k++ {
		if i >= len(d) {
			return
		}
		if d[i]&0xC0 == 0xC0 {
			i += 2
		} else {
			for i < len(d) && d[i] != 0 {
				i += int(d[i]) + 1
			}
			i++
		}
		if i+10 > len(d) {
			return
		}
		typ := binary.BigEndian.Uint16(d[i:])
		rdl := int(binary.BigEndian.Uint16(d[i+8:]))
		i += 10
		if i+rdl > len(d) {
			return
		}
		if typ == 1 && rdl == 4 {
			var ip [4]byte
			copy(ip[:], d[i:i+4])
			flowMu.Lock()
			if len(ipNames) > 4000 {
				ipNames = map[[4]byte]string{}
			}
			ipNames[ip] = name
			flowMu.Unlock()
			n4++
		} else if typ == 28 && rdl == 16 {
			n6++
		}
		i += rdl
	}
}

// noteDNSFam учитывает DNS-ответ по семейству имён (googlevideo, youtube, Telegram, Gemini…).
func noteDNSFam(name string, v4, v6 int, empty bool) {
	fam := famOfName(name)
	if fam == "" {
		return
	}
	flowMu.Lock()
	g := dnsFam[fam]
	if g == nil {
		g = &dnsFamStat{}
		dnsFam[fam] = g
	}
	g.a4 += v4
	g.a6 += v6
	if empty {
		g.empty++
	}
	flowMu.Unlock()
}

type flowRow struct {
	k flowKey
	f flowStat
}

func flowLabel(k flowKey) string {
	ip := net.IP(k.ip[:]).String()
	pr := ""
	if k.proto == 17 {
		pr = "/udp"
	}
	if n := ipNames[k.ip]; n != "" {
		return fmt.Sprintf("%s (%s:%d%s)", n, ip, k.port, pr)
	}
	return fmt.Sprintf("%s:%d%s", ip, k.port, pr)
}

// MediaPathWeak — «проба TCP ок, а видео нет»: по потокам приложений видно, что YouTube/googlevideo
// пытались открыться, но данных почти не пришло. Патч 64: автохил смотрит сюда, а не только на SYN-пробы.
func MediaPathWeak() bool {
	flowMu.Lock()
	defer flowMu.Unlock()
	now := time.Now()
	ytAttempts, ytBad := 0, 0
	var ytBytes uint64
	for k, f := range flowMap {
		if now.Sub(f.last) > 3*time.Minute {
			continue
		}
		name := strings.ToLower(ipNames[k.ip])
		isYT := strings.Contains(name, "googlevideo") || strings.Contains(name, "ytimg") ||
			strings.Contains(name, "youtube") || strings.Contains(name, "ggpht") ||
			strings.Contains(name, "yt3.") || strings.Contains(name, "yt4.")
		if !isYT {
			continue
		}
		ytBytes += f.rxB
		if k.proto == 6 && f.syn >= 2 {
			ytAttempts++
			if f.rxB < 2048 && f.synack > 0 {
				ytBad++ // рукопожатие есть, данных почти нет
			}
			if f.syn >= 3 && f.synack == 0 {
				ytBad++
			}
		}
		if k.proto == 17 && f.udpOut >= 8 && f.udpIn == 0 {
			ytAttempts++
			ytBad++
		}
	}
	if ytAttempts < 2 {
		return false
	}
	if ytBytes >= 64*1024 {
		return false // патч 72: данные от YouTube идут — пустые запасные соединения не считаем сбоем
	}
	if ytBad >= 2 {
		return true
	}
	if ytAttempts >= 4 && ytBytes < 8*1024 {
		return true
	}
	return false
}

// AppFlowReport — текст для отчёта: что приложения открывают и что из этого не отвечает.
func AppFlowReport() string {
	flowMu.Lock()
	defer flowMu.Unlock()
	var all []flowRow
	for k, f := range flowMap {
		all = append(all, flowRow{k, *f})
	}
	var b strings.Builder
	fmt.Fprintf(&b, "потоков отслежено: %d, имён хостов из DNS: %d\n", len(all), len(ipNames))
	if len(all) == 0 {
		b.WriteString("  приложения пока ничего не слали через туннель\n")
		return b.String()
	}
	tm := func(t time.Time) string { return t.Format("15:04:05") }
	// 1) TCP без ответа
	var bad []flowRow
	for _, r := range all {
		if r.k.proto == 6 && r.f.syn >= 2 && r.f.synack == 0 {
			bad = append(bad, r)
		}
	}
	sort.Slice(bad, func(i, j int) bool { return bad[i].f.syn > bad[j].f.syn })
	b.WriteString("TCP: соединения БЕЗ ответа (SYN отправлен, SYN-ACK нет):\n")
	if len(bad) == 0 {
		b.WriteString("  нет\n")
	}
	for i, r := range bad {
		if i >= 14 {
			fmt.Fprintf(&b, "  … и ещё %d адресов\n", len(bad)-i)
			break
		}
		fmt.Fprintf(&b, "  ✘ %s: SYN %d, RST %d, последний %s\n", flowLabel(r.k), r.f.syn, r.f.rst, tm(r.f.last))
	}
	// 2) UDP без ответа
	var ubad []flowRow
	for _, r := range all {
		if r.k.proto == 17 && r.f.udpOut >= 10 && r.f.udpIn == 0 {
			ubad = append(ubad, r)
		}
	}
	sort.Slice(ubad, func(i, j int) bool { return ubad[i].f.udpOut > ubad[j].f.udpOut })
	b.WriteString("UDP (QUIC и др.): пакеты уходят, ответов нет:\n")
	if len(ubad) == 0 {
		b.WriteString("  нет\n")
	}
	for i, r := range ubad {
		if i >= 8 {
			break
		}
		fmt.Fprintf(&b, "  ✘ %s: вверх %d пакетов (%d КБ), вниз 0, последний %s\n", flowLabel(r.k), r.f.udpOut, r.f.txB/1024, tm(r.f.last))
	}
	// 3) медленные рукопожатия
	var slow []flowRow
	for _, r := range all {
		if r.f.rttN > 0 && (r.f.slow > 0 || r.f.rttSum/time.Duration(r.f.rttN) > 600*time.Millisecond) {
			slow = append(slow, r)
		}
	}
	sort.Slice(slow, func(i, j int) bool {
		return slow[i].f.rttSum/time.Duration(slow[i].f.rttN) > slow[j].f.rttSum/time.Duration(slow[j].f.rttN)
	})
	b.WriteString("TCP: медленный SYN→SYN-ACK (>0,6 с в среднем или >1 с):\n")
	if len(slow) == 0 {
		b.WriteString("  нет\n")
	}
	for i, r := range slow {
		if i >= 6 {
			break
		}
		fmt.Fprintf(&b, "  ⚠ %s: в среднем %d мс по %d соединениям, дольше 1 с: %d\n", flowLabel(r.k), (r.f.rttSum / time.Duration(r.f.rttN)).Milliseconds(), r.f.rttN, r.f.slow)
	}
	// 4) самые тяжёлые по объёму
	sort.Slice(all, func(i, j int) bool { return all[i].f.rxB > all[j].f.rxB })
	b.WriteString("по объёму (принято / отправлено):\n")
	for i, r := range all {
		if i >= 8 || r.f.rxB == 0 {
			break
		}
		fmt.Fprintf(&b, "  %s: %d КБ / %d КБ, SYN %d → SYN-ACK %d\n", flowLabel(r.k), r.f.rxB/1024, r.f.txB/1024, r.f.syn, r.f.synack)
	}
	b.WriteString(famReport(all))
	return b.String()
}

// Патч 86: сводка по семействам имён. Список «по объёму» показывает только 8 самых тяжёлых адресов (на ТВ его целиком
// занимали YouTube-сайт и обновление с GitHub), поэтому не было видно главного: доходило ли приложение до видео и картинок
// (googlevideo, ytimg), до адресов Gemini и до дата-центров Telegram. «нет ни одного соединения» значит: приложение
// туда даже не пыталось (имя не разрешилось, ушло мимо туннеля или приложение остановилось раньше).
// Патч 106: семейства игр Supercell. Игровой сервер — порт 9339, вход и ресурсы — обычный HTTPS. По строке
// «нет ни одного соединения» у игрового сервера видно, что игра до него вообще не дошла (имя не подменено, приложение
// не в туннеле или она держит старый адрес), а «SYN есть, данных нет» — что ретранслятор молчит.
const (
	famSupercellGame = "Игры Supercell: игровой сервер (порт 9339)"
	famSupercellWeb  = "Игры Supercell: вход и ресурсы (443)"
)

func famOf(k flowKey) string {
	if f := famOfName(ipNames[k.ip]); f != "" {
		return f
	}
	a, b, c := k.ip[0], k.ip[1], k.ip[2]
	// Патч 106: игры Supercell ходят на свой порт 9339 (адрес ретранслятора из hosts-пакета, DNS-имени у потока нет)
	if k.proto == 6 && k.port == 9339 {
		return famSupercellGame
	}
	// MTProto Telegram ходит на адреса без DNS-имени
	if (a == 149 && b == 154 && c >= 160 && c <= 175) || (a == 91 && b == 108 && ((c >= 4 && c <= 19) || (c >= 56 && c <= 59))) ||
		(a == 185 && b == 76 && c == 151) {
		return "Telegram"
	}
	return ""
}

// famOfName — семейство по имени хоста (Патч 88: вынесено, чтобы учитывать и DNS-ответы без соединений).
func famOfName(name string) string {
	n := strings.ToLower(name)
	switch {
	case strings.Contains(n, "googlevideo"):
		return "YouTube: видео (googlevideo)"
	case strings.Contains(n, "ytimg") || strings.Contains(n, "ggpht") || strings.Contains(n, "yt3.") || strings.Contains(n, "yt4."):
		return "YouTube: картинки (ytimg, ggpht)"
	case strings.Contains(n, "youtube"):
		return "YouTube: сайт и API"
	case strings.Contains(n, "gemini") || strings.Contains(n, "bard") || strings.Contains(n, "alkali") ||
		strings.Contains(n, "robinfrontend") || strings.Contains(n, "assistant-s3") || strings.Contains(n, "proactivebackend") ||
		strings.Contains(n, "generativelanguage"):
		return "Gemini и ассистент Google"
	case strings.Contains(n, "chatgpt") || strings.Contains(n, "openai") || strings.Contains(n, "oaistatic") || strings.Contains(n, "oaiusercontent"):
		return "ChatGPT"
	case strings.Contains(n, "claude") || strings.Contains(n, "anthropic"):
		return "Claude"
	case strings.Contains(n, "grok") || n == "x.ai" || strings.HasSuffix(n, ".x.ai"):
		return "Grok"
	case strings.Contains(n, "4pda"):
		return "4PDA"
	case strings.Contains(n, "supercell") || strings.Contains(n, "clashofclans") || strings.Contains(n, "brawlstars") ||
		strings.Contains(n, "clashroyale") || strings.Contains(n, "boombeach") || strings.Contains(n, "mocogame"):
		return famSupercellWeb
	case strings.Contains(n, "telegram") || n == "t.me":
		return "Telegram"
	case strings.Contains(n, "googleapis") || strings.HasSuffix(n, "google.com") || strings.Contains(n, "gstatic") ||
		strings.Contains(n, "gvt1") || strings.Contains(n, "gvt2"):
		return "прочие сервисы Google"
	}
	return ""
}

type famAgg struct {
	addrs, syn, synack, rst, empty int
	rx, tx                         uint64
}

func famReport(all []flowRow) string {
	agg := map[string]*famAgg{}
	for _, r := range all {
		if r.k.proto != 6 {
			continue
		}
		name := famOf(r.k)
		if name == "" {
			continue
		}
		g := agg[name]
		if g == nil {
			g = &famAgg{}
			agg[name] = g
		}
		g.addrs++
		g.syn += r.f.syn
		g.synack += r.f.synack
		g.rst += r.f.rst
		g.rx += r.f.rxB
		g.tx += r.f.txB
		// рукопожатие было, а данных нет (приёмный объём не больше самих SYN-ACK): пустые запасные соединения приложения
		// или зависший TLS — различить помогает «отправлено»: у зависшего приложение успевает послать ClientHello
		if r.f.synack > 0 && r.f.rxB <= uint64(r.f.synack)*64 {
			g.empty++
		}
	}
	var b strings.Builder
	b.WriteString("по семействам имён (куда приложения реально дошли через туннель):\n")
	must := []string{"YouTube: видео (googlevideo)", "YouTube: картинки (ytimg, ggpht)", "Gemini и ассистент Google", "Telegram"}
	// Патч 107: строки про игры Supercell есть в отчёте всегда. 20.12 на МегаФоне их не было вовсе, и нельзя было отличить
	// «игру не запускали» от «игра не открыла ни одного соединения».
	must = append(must, famSupercellGame, famSupercellWeb)
	names := make([]string, 0, len(agg)+len(must))
	for n := range agg {
		names = append(names, n)
	}
	for _, m := range must {
		if agg[m] == nil {
			names = append(names, m)
		}
	}
	sort.Strings(names)
	for _, n := range names {
		g := agg[n]
		if g == nil {
			fmt.Fprintf(&b, "  %s: нет ни одного соединения\n", n)
			continue
		}
		fmt.Fprintf(&b, "  %s: адресов %d, SYN %d → SYN-ACK %d, RST %d, принято %d КБ, отправлено %d КБ, без данных %d\n",
			n, g.addrs, g.syn, g.synack, g.rst, g.rx/1024, g.tx/1024, g.empty)
	}
	// Патч 88: что приложения спрашивали у DNS. «имён нет» + «соединений нет» = приложение до этого шага не дошло;
	// «ответы есть», а соединений нет = приложение получило адрес и не стало подключаться (IPv6? свой DNS? ошибка раньше).
	if len(dnsFam) > 0 {
		b.WriteString("DNS-ответы по семействам (адреса IPv4 / IPv6 / пустые ответы):\n")
		dn := make([]string, 0, len(dnsFam))
		for n := range dnsFam {
			dn = append(dn, n)
		}
		sort.Strings(dn)
		for _, n := range dn {
			g := dnsFam[n]
			fmt.Fprintf(&b, "  %s: A %d, AAAA %d, пустых %d\n", n, g.a4, g.a6, g.empty)
		}
	} else {
		b.WriteString("DNS-ответы по семействам: приложения не спрашивали имена этих сервисов (или DNS идёт мимо туннеля)\n")
	}
	if r, q := atomic.LoadUint64(&staleRSTCount), atomic.LoadUint64(&staleQUICCount); r+q > 0 {
		fmt.Fprintf(&b, "после перезапусков ядра сброшено старых соединений: TCP %d, QUIC %d (приложения открывают новые сразу)\n", r, q)
	}
	if f := atomic.LoadUint64(&aaaaFiltered); f > 0 {
		fmt.Fprintf(&b, "DNS: запросов AAAA отвечено пустым ответом (туннель без IPv6): %d\n", f)
	}
	if v := atomic.LoadInt64(&v6Unreach); v > 0 {
		fmt.Fprintf(&b, "IPv6: приложениям отправлено «недостижимо» %d раз (они сразу идут по IPv4)\n", v)
	}
	return b.String()
}

// appFlowBrief — отчёт о трафике приложений без длинного списка «по объёму»: в снимок инцидента важнее семейства имён и DNS.
func appFlowBrief() string {
	rep := AppFlowReport()
	i := strings.Index(rep, "по объёму")
	j := strings.Index(rep, "по семействам")
	if i >= 0 && j > i {
		return rep[:i] + rep[j:]
	}
	return rep
}

// bigIn — сколько крупных (от 1000 байт) пакетов пришло приложениям: если мелкие идут, а крупные нет, это видно в самописце.
var bigIn atomic.Uint64

func tcpPayload(p []byte, ihl int) uint64 {
	if len(p) < ihl+20 {
		return 0
	}
	n := len(p) - ihl - int(p[ihl+12]>>4)*4
	if n < 0 {
		return 0
	}
	return uint64(n)
}

// flowWin — что происходило у приложений с прошлого вызова flowWindow.
type flowWin struct {
	stuck, live      int
	syn              int
	dataOut, dataIn  uint64
	groups           map[string]*trapGroup // патч 127: по сервисам и адресам
	dnsSilent, dnsOK int
}

// flowWindow — Патч 117: «чёрная дыра» считается по окну, а не за всё время. Раньше адрес, когда-то отдавший 4 КБ,
// навсегда считался живым, и детектор патча 93 молчал как раз на YouTube и прочих уже открывавшихся адресах.
// stuck — адрес, куда приложение сейчас стучится или шлёт данные, а в ответ данных нет; live — адрес, откуда пришло > 4 КБ.
func flowWindow() (w flowWin) {
	flowMu.Lock()
	defer flowMu.Unlock()
	for k, f := range flowMap {
		syn, out, in, rx := f.syn-f.mSyn, f.dataOut-f.mOut, f.dataIn-f.mIn, f.rxB-f.mRx
		f.mSyn, f.mOut, f.mIn, f.mRx = f.syn, f.dataOut, f.dataIn, f.rxB
		if k.port == 53 && k.proto == 17 {
			if rx > 0 {
				w.dnsOK++
			} else if out := f.txB - f.mTx; out > 0 {
				w.dnsSilent++
			}
		}
		txWas := f.mTx
		f.mTx = f.txB
		if k.port == 53 || famOf(k) == "Telegram" { // у Telegram свой путь и свой монитор
			continue
		}
		if k.proto != 6 {
			// патч 127: UDP-игры и звонки — сервер раньше отвечал, мы шлём, а он замолчал
			if k.proto == 17 && k.port != 443 && f.rxB > 0 && rx == 0 && f.txB-txWas > 200 {
				name := fmt.Sprintf("адрес %d.%d.x.x UDP:%d", k.ip[0], k.ip[1], k.port)
				if w.groups == nil {
					w.groups = map[string]*trapGroup{}
				}
				w.groups[name] = &trapGroup{stuck: 1}
			} else if k.proto == 17 && k.port != 443 && rx > 0 {
				if g := w.groups[fmt.Sprintf("адрес %d.%d.x.x UDP:%d", k.ip[0], k.ip[1], k.port)]; g != nil {
					g.live++
				}
			}
			if rx > 4000 {
				w.live++
			}
			continue
		}
		w.syn += syn
		w.dataOut += out
		w.dataIn += in
		// патч 127: ловушка считает каждый сервис отдельно — молчащий YouTube виден, даже если остальное работает
		name := famOf(k)
		if name == "" {
			name = ipNames[k.ip]
		}
		if name == "" {
			name = fmt.Sprintf("адрес %d.%d.x.x:%d", k.ip[0], k.ip[1], k.port)
		}
		if w.groups == nil {
			w.groups = map[string]*trapGroup{}
		}
		g := w.groups[name]
		if g == nil {
			g = &trapGroup{}
			if !trapNoise(name) { // счётчики и рекламу не ловим и не лечим
				w.groups[name] = g
			}
		}
		if in > 0 {
			g.live++
		} else if f.synack > 0 && (out > 0 || syn >= 2) || syn >= 3 {
			g.stuck++
			g.ips = append(g.ips, k.ip)
		}
		switch {
		case in > 4000:
			w.live++
		case in == 0 && (f.synack > 0 && (out > 0 || syn >= 2) || syn >= 3): // synack > 0: адрес вообще отвечает на соединение
			w.stuck++
		}
	}
	return
}
