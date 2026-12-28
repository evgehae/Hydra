package hydra

import (
	"context"
	"fmt"
	"math/rand"
	"net"
	"strconv"
	"strings"
	"sync"
	"time"
)

// Самообучение: когда все известные способы подвели, Гидра придумывает новые — мутирует лучшие
// (TTL и число фейковых пакетов, их размер, SNI, адрес), запоминает и выбрасывает те, что не работают.

var fakeSNIPool = []string{"www.google.com", "vk.com", "ya.ru", "yandex.ru", "mail.ru", "www.microsoft.com", "cloudflare.com", "dzen.ru", "cdn.jsdelivr.net"}
var fakeSizePool = []int{64, 100, 128, 200, 256, 400, 600, 900, 1200}

func clampInt(v, lo, hi int) int {
	if v < lo {
		return lo
	}
	if v > hi {
		return hi
	}
	return v
}

// allStrategies — встроенные стратегии плюс придуманные для этой сети.

// preferFamilyForNet: на Wi-Fi чаще заходит WG/s3, на мобильной — MASQUE h3.
func preferFamilyForNet(nk string) string {
	if strings.HasPrefix(nk, "wifi:") {
		return "wg"
	}
	if strings.HasPrefix(nk, "cell:") {
		return "h3"
	}
	return ""
}

func (e *Engine) allStrategies(nk string) []Strategy {
	out := append([]Strategy(nil), e.cfg.Strategies...)
	if SlotRelaxLevel() >= 1 && len(e.cfg.ExtraStrategies) > 0 {
		seen := map[string]bool{}
		for _, s := range out {
			seen[s.ID] = true
		}
		for _, s := range e.cfg.ExtraStrategies {
			if !seen[s.ID] {
				out = append(out, s)
			}
		}
	}
	for _, s := range e.cfg.Mem.Generated(nk) {
		if e.cfg.Allow == nil || e.cfg.Allow(s) { // придуманные стратегии чужого протокола не подмешиваем
			out = append(out, s)
		}
	}
	// конфиги из «зала славы» всегда остаются в пуле, даже если чистка пула или сбои их выбросили
	have := map[string]bool{}
	for _, s := range out {
		have[s.ID] = true
	}
	for _, s := range e.cfg.Mem.RestoreHall(nk, e.policy()) {
		if !have[s.ID] && (e.cfg.Allow == nil || e.cfg.Allow(s)) {
			out = append(out, s)
			have[s.ID] = true
		}
	}
	if v6Dead() { // нет маршрута до IPv6: v6-адреса не пробуем (экономим ~100 попыток)
		f := out[:0:0]
		for _, s := range out {
			if !isV6Strategy(s) {
				f = append(f, s)
			}
		}
		out = f
	}
	return ipModeFilter(out)
}

// sniPool — SNI, которые принимает сервер MASQUE Cloudflare (сертификат проверяется по ключу, а не по имени).
var sniPool = []string{
	"consumer-masque.cloudflareclient.com", "cdnjs.cloudflare.com", "www.cloudflare.com",
	"one.one.one.one", "developers.cloudflare.com", "dash.cloudflare.com",
	"speed.cloudflare.com", "cloudflare.dev", "research.cloudflare.com",
	"www.speedtest.net", "www.microsoft.com", "www.apple.com", "www.bing.com",
	// российские сайты: имена, которые операторы пропускают даже в режиме белых списков
	"ya.ru", "yandex.ru", "dzen.ru", "vk.com", "mail.ru", "gosuslugi.ru",
}

// Порты, на которых слушают серверы WARP (взято из списков сканеров и генераторов конфигов).
var masquePorts = []string{"443", "8443", "4443", "8095", "500", "1701", "4500"}
var wgPorts = []string{"2408", "500", "1701", "4500", "854", "859", "864", "878", "880", "890", "891", "894", "903",
	"908", "928", "934", "939", "942", "943", "945", "946", "955", "968", "987", "988", "1002", "1010", "1014",
	"1018", "1070", "1074", "1180", "2371", "3476", "3581", "3854", "4177", "4198", "4233", "5279", "5956", "7103",
	"7152", "7156", "7281", "7559", "8319", "8742", "8854", "8886"}
var keepPool = []int{5, 10, 15, 30}
var keepPoolS = []string{"5", "10", "15", "30"}
var noisePool = []string{"0", "5", "10", "15"}

func family(s Strategy) string {
	switch {
	case s.Transport == "masque" && s.Params["h2"] == "1":
		return "h2"
	case s.Transport == "masque" && s.Params["fake"] != "":
		return "h3"
	case s.Transport == "wg" && s.Params["jc"] != "":
		return "wg"
	}
	return ""
}

// GenerateVariants возвращает до n новых вариантов на основе лучших известных в этой сети:
// QUIC с фейковыми пакетами (h3), HTTP/2 (h2) и WireGuard с «мусорным» прологом (wg).
func GenerateVariants(nk string, mem *Memory, all []Strategy, n int, rnd *rand.Rand, needOK bool) []Strategy {
	parents := map[string][]Strategy{}
	for _, s := range mem.Rank(nk, all) {
		f := family(s)
		if f == "" || len(parents[f]) >= 3 {
			continue
		}
		if needOK && !mem.Worked(nk, s.ID) {
			continue // для пополнения пула берём «родителями» только то, что уже работало
		}
		parents[f] = append(parents[f], s)
	}
	var fams []string
	for _, f := range []string{"h3", "h3", "h2", "wg"} { // QUIC — вдвое чаще остальных
		if len(parents[f]) > 0 {
			fams = append(fams, f)
		}
	}
	if len(fams) == 0 {
		return nil
	}
	eps := map[string][]string{}
	seenEP := map[string]bool{}
	for _, s := range all {
		f := family(s)
		ep := s.Params["endpoint"]
		if f == "" || ep == "" || seenEP[f+ep] || mem.EndpointDead(nk, s.ID) {
			continue // мёртвые адреса в мутации не участвуют
		}
		seenEP[f+ep] = true
		eps[f] = append(eps[f], ep)
	}
	have := map[string]bool{}
	for _, s := range all {
		have[s.ID] = true
	}
	var out []Strategy
	for tries := 0; tries < n*8 && len(out) < n; tries++ {
		f := fams[rnd.Intn(len(fams))]
		ps := parents[f]
		p := ps[rnd.Intn(len(ps))]
		q := map[string]string{}
		for k, v := range p.Params {
			q[k] = v
		}
		if len(eps[f]) > 1 && rnd.Intn(4) == 0 {
			q["endpoint"] = eps[f][rnd.Intn(len(eps[f]))]
		}
		var id string
		switch f {
		case "h3":
			ttl := clampInt(atoiDefault(q["fttl"], 5)+rnd.Intn(5)-2, 2, 12)
			cnt := clampInt(atoiDefault(q["fcount"], 4)+rnd.Intn(5)-2, 1, 10)
			size := atoiDefault(q["fsize"], 1200)
			if rnd.Intn(10) < 3 {
				size = fakeSizePool[rnd.Intn(len(fakeSizePool))]
			}
			if rnd.Intn(10) < 3 {
				q["fake"] = mem.PickGene(nk, "h3.fake", fakeSNIPool, rnd)
			}
			if rnd.Intn(4) == 0 { // настоящий SNI в QUIC Initial — то, что читает DPI
				q["sni"] = mem.PickGene(nk, "h3.sni", sniPool, rnd)
			}
			if rnd.Intn(10) < 3 { // другой порт: операторы нередко режут именно UDP 443
				q["endpoint"] = net.JoinHostPort(hostOnly(q["endpoint"]), mem.PickGene(nk, "h3.port", masquePorts, rnd))
			}
			if rnd.Intn(4) == 0 { // другой период keepalive: помогает против таймеров NAT оператора
				q["keep"] = mem.PickGene(nk, "h3.keep", keepPoolS, rnd)
			}
			if rnd.Intn(3) == 0 { // шумовые пакеты перед рукопожатием (идея из генераторов конфигов)
				q["noise"] = mem.PickGene(nk, "h3.noise", noisePool, rnd)
				q["nmin"], q["nmax"] = "5", "10"
			}
			q["fttl"] = strconv.Itoa(ttl)
			q["fcount"] = strconv.Itoa(cnt)
			q["fsize"] = strconv.Itoa(size)
			id = fmt.Sprintf("h3/%s/g:%s:%s:%dx%ds%d", q["endpoint"], q["sni"], q["fake"], ttl, cnt, size)
			if k := q["keep"]; k != "" {
				id += "k" + k
			}
			if nz := q["noise"]; nz != "" && nz != "0" {
				id += "n" + nz
			}
		case "h2":
			q["sni"] = mem.PickGene(nk, "h2.sni", sniPool, rnd)
			id = fmt.Sprintf("h2/%s/g:%s", q["endpoint"], q["sni"])
		case "wg":
			jc := clampInt(atoiDefault(q["jc"], 4)+rnd.Intn(5)-2, 1, 16)
			jmin := clampInt(atoiDefault(q["jmin"], 40)+rnd.Intn(21)-10, 5, 100)
			jmax := clampInt(atoiDefault(q["jmax"], 70)+rnd.Intn(61)-30, jmin+10, 300)
			// Патч 56: иногда прыгаем на наборы мусора, которые советуют при отвале WARP (по ±2 от jc=4 до 16 не дойти)
			if rnd.Intn(6) == 0 {
				presets := [][3]int{{16, 40, 70}, {6, 10, 50}}
				pr := presets[rnd.Intn(len(presets))]
				jc, jmin, jmax = pr[0], pr[1], pr[2]
			}
			q["jc"], q["jmin"], q["jmax"] = strconv.Itoa(jc), strconv.Itoa(jmin), strconv.Itoa(jmax)
			// мутация типа пролога: stun/quic/dns/sip/h3/qv
			sigPool := []string{"stun", "quic", "qv", "dns", "sip", "h3", ""}
			if rnd.Intn(10) < 6 {
				q["sig"] = mem.PickGene(nk, "wg.sig", sigPool, rnd)
			}
			if rnd.Intn(10) < 4 { // у серверов WARP десятки рабочих UDP-портов
				q["endpoint"] = net.JoinHostPort(hostOnly(q["endpoint"]), mem.PickGene(nk, "wg.port", wgPorts, rnd))
			}
			sfx := ""
			if q["rsv"] == "1" {
				sfx = "r"
			}
			sigTag := q["sig"]
			if sigTag == "" {
				sigTag = "plain"
			}
			id = fmt.Sprintf("wg/%s/g:%s-%d-%d-%d%s", q["endpoint"], sigTag, jc, jmin, jmax, sfx)
		}
		if id == "" || have[id] {
			continue
		}
		have[id] = true
		out = append(out, Strategy{ID: id, Transport: p.Transport, Params: q})
	}
	return out
}

// learn придумывает и запоминает новые способы для этой сети.

// provenWGHosts — endpoint'ы из полевых отчётов и сторонних AmneziaWG, где открывались TG+YT.
// Общий список (Wi-Fi / разведка). На сотовой сети inventAmneziaWG предпочитает provenWGHostsCell
// и хосты, которые уже Worked в mem этой сети (патч 66).
var provenWGHosts = []string{
	"162.159.192.1", "162.159.192.2", "162.159.192.3", "162.159.192.4", "162.159.192.6",
	"162.159.195.1", "162.159.195.2", "162.159.195.3",
	"188.114.96.1", "188.114.96.41", "188.114.97.1", "188.114.98.1",
	"8.47.69.0", "8.47.69.1", "8.47.69.3",
	"8.6.112.0", "8.6.112.1", "8.6.112.3",
	"engage.cloudflareclient.com",
}

// provenWGHostsCell — узкий набор, который стабильно открывался на МТС/сотовых (опыт + .ok конфиги).
// Соседи вроде 8.47.69.1/3 и 8.6.112.1/3 сюда не входят: на cell они почти всегда мёртвые.
var provenWGHostsCell = []string{
	"8.47.69.0",
	"188.114.96.6",
	"188.114.96.1",
	"162.159.192.2", "162.159.192.3", "162.159.192.4",
	// патч 76: из видео Варвары и чужого отчёта
	"162.159.192.6", "162.159.192.10", "162.159.192.30", "162.159.192.55", "162.159.192.111", "162.159.192.201", "188.114.96.238",
	"engage.cloudflareclient.com",
}

// inventAmneziaWG — полностью автоматические «конфиги» WG: endpoint × порт × пролог × junk.
// Патч 65: сильнее тянем к профилю рабочих AmneziaWG (Jc=4 Jmin=40 Jmax=70, порты 2408/500,
// proven hosts) и к генам, выученным из импортированных конфигов.
// Патч 66/67: на cell не штампуем мёртвые хосты (deadip + HostDeadOnNet + узкий proven + WorkedHosts),
// junk почти всегда 4/40/70, ≥85% endpoint'ов — из уже рабочих/preferred; разведка /24 реже.
func inventAmneziaWG(nk string, mem *Memory, n int, rnd *rand.Rand) []Strategy {
	if n <= 0 {
		return nil
	}
	cell := strings.HasPrefix(nk, "cell:")
	var sigs, ports []string
	if cell {
		sigs = []string{"h3", "h3", "h3", "stun", "quic", "dns", ""}
		ports = []string{"2408", "2408", "2408", "500", "500", "4500", "1701"}
	} else {
		// Wi-Fi / TV: s3/stun и q3 часто живые; 500 и 2408 — как в рабочих .conf
		sigs = []string{"stun", "stun", "h3", "quic", "qv", "dns", ""}
		ports = []string{"2408", "2408", "500", "500", "500", "4500", "1701", "8443"}
	}
	if mem != nil {
		sigs = []string{
			mem.PickGene(nk, "wg.sig", sigs, rnd),
			sigs[rnd.Intn(len(sigs))],
		}
		ports = []string{
			mem.PickGene(nk, "wg.port", ports, rnd),
			ports[rnd.Intn(len(ports))],
		}
	}

	// Базовый пул хостов. Патч 67: preferred = proven + уже Worked на этой сети (из mem).
	// Пока есть живые адреса — почти не лезем в случайные /24.
	preferred := append([]string{}, provenWGHosts...)
	if cell {
		preferred = append([]string{}, provenWGHostsCell...)
	}
	if mem != nil {
		for _, h := range mem.WorkedHosts(nk) {
			preferred = append(preferred, h)
		}
	}
	// unique preferred
	{
		seenP := map[string]bool{}
		up := preferred[:0]
		for _, h := range preferred {
			if h == "" || seenP[h] {
				continue
			}
			seenP[h] = true
			up = append(up, h)
		}
		preferred = up
	}
	hosts := make([]string, 0, 64)
	hosts = append(hosts, preferred...)
	if !cell {
		for _, h := range provenWGHosts {
			hosts = append(hosts, h)
		}
	}
	// Разведка по подсетям — только если preferred мало или это не cell с уже живыми путями
	exploreSubnets := true
	if cell && mem != nil && len(mem.WorkedHosts(nk)) >= 2 {
		exploreSubnets = rnd.Intn(100) < 25 // 25% шанс разведки, когда уже есть 2+ живых хоста
	}
	if exploreSubnets {
		for _, sub := range wgSubnets {
			for _, host := range []int{1, 2, 3, 4, 6, 7, 10} {
				hosts = append(hosts, fmt.Sprintf("%s.%d", sub, host))
			}
		}
	}
	// Убираем заведомо мёртвые на этой сети (карантин + статистика mem)
	alive := hosts[:0]
	for _, h := range hosts {
		if _, inQ := deadIPUntil(h); inQ {
			continue
		}
		if mem != nil && mem.HostDeadOnNet(nk, h) {
			continue
		}
		alive = append(alive, h)
	}
	hosts = alive
	if len(hosts) == 0 {
		hosts = append([]string{}, preferred...)
	}
	if len(hosts) == 0 {
		hosts = append([]string{}, provenWGHostsCell...)
	}
	rnd.Shuffle(len(hosts), func(i, j int) { hosts[i], hosts[j] = hosts[j], hosts[i] })

	// На cell: ≥85% из preferred (worked+cell-proven); иначе 45%
	preferPct := 45
	if cell {
		preferPct = 85
	}

	var out []Strategy
	seen := map[string]bool{}
	for i := 0; i < n*4 && len(out) < n; i++ {
		var h string
		if rnd.Intn(100) < preferPct && len(preferred) > 0 {
			h = preferred[rnd.Intn(len(preferred))]
			// даже preferred пропускаем, если уже в карантине / HostDead
			if _, inQ := deadIPUntil(h); inQ {
				continue
			}
			if mem != nil && mem.HostDeadOnNet(nk, h) {
				continue
			}
		} else {
			h = hosts[i%len(hosts)]
		}
		port := ports[rnd.Intn(len(ports))]
		sig := sigs[rnd.Intn(len(sigs))]
		// Патч 66: на cell ≥80% — профиль j4 как у рабочих .ok; иначе ≥55%
		var jc, jmin, jmax int
		j4chance := 55
		if cell {
			j4chance = 90 // патч 67: почти всегда профиль рабочих .ok
		}
		if rnd.Intn(100) < j4chance {
			jc, jmin, jmax = 4, 40, 70
		} else if mem != nil {
			jc = atoiDefault(mem.PickGene(nk, "wg.jc", []string{"4", "2", "3", "6", "8", "16"}, rnd), 4)
			jmin = atoiDefault(mem.PickGene(nk, "wg.jmin", []string{"40", "30", "50", "10"}, rnd), 40)
			jmax = atoiDefault(mem.PickGene(nk, "wg.jmax", []string{"70", "50", "90", "120"}, rnd), 70)
			if jmax <= jmin {
				jmax = jmin + 30
			}
		} else {
			jc = 2 + rnd.Intn(6)
			jmin = 30 + rnd.Intn(30)
			jmax = jmin + 20 + rnd.Intn(80)
		}
		if cell && sig == "h3" && rnd.Intn(100) < 50 {
			jc, jmin, jmax = 4, 40, 70
		}
		ep := net.JoinHostPort(h, port)
		// Не плодим auto на endpoint, который уже EndpointDead
		if mem != nil && mem.EndpointDead(nk, fmt.Sprintf("wg/%s/x", ep)) {
			continue
		}
		sigTag := sig
		if sigTag == "" {
			sigTag = "plain"
		}
		id := fmt.Sprintf("wg/%s/auto:%s-%d-%d-%d", ep, sigTag, jc, jmin, jmax)
		if seen[id] {
			continue
		}
		seen[id] = true
		out = append(out, Strategy{
			ID:        id,
			Transport: "wg",
			Params: map[string]string{
				"endpoint": ep,
				"sig":      sig,
				"jc":       strconv.Itoa(jc),
				"jmin":     strconv.Itoa(jmin),
				"jmax":     strconv.Itoa(jmax),
			},
		})
	}
	return out
}

// LearnFromImportedConf — патч 65: сторонний .conf (AmneziaWG/WG) → endpoint/порт/junk
// в гены, generated и зал славы. nk — wifi:… / cell:… / "wifi:*".
func LearnFromImportedConf(mem *Memory, nk, conf string) int {
	if mem == nil || conf == "" {
		return 0
	}
	if nk == "" {
		nk = "wifi:*"
	}
	ep, jc, jmin, jmax := "162.159.192.1:2408", 4, 40, 70
	for _, line := range strings.Split(conf, "\n") {
		line = strings.TrimSpace(line)
		low := strings.ToLower(line)
		switch {
		case strings.HasPrefix(low, "endpoint"):
			if i := strings.Index(line, "="); i >= 0 {
				ep = strings.TrimSpace(line[i+1:])
			}
		case strings.HasPrefix(low, "jc") && !strings.HasPrefix(low, "jmin") && !strings.HasPrefix(low, "jmax"):
			if i := strings.Index(line, "="); i >= 0 {
				jc = atoiDefault(strings.TrimSpace(line[i+1:]), jc)
			}
		case strings.HasPrefix(low, "jmin"):
			if i := strings.Index(line, "="); i >= 0 {
				jmin = atoiDefault(strings.TrimSpace(line[i+1:]), jmin)
			}
		case strings.HasPrefix(low, "jmax"):
			if i := strings.Index(line, "="); i >= 0 {
				jmax = atoiDefault(strings.TrimSpace(line[i+1:]), jmax)
			}
		}
	}
	if jmax <= jmin {
		jmax = jmin + 30
	}
	if jc <= 0 {
		jc = 4
	}
	host, port, err := net.SplitHostPort(ep)
	if err != nil {
		host, port = ep, "2408"
		ep = net.JoinHostPort(host, port)
	}
	_ = host
	_ = port
	sigs := []string{"stun", "h3", "quic", ""}
	var gen []Strategy
	for _, sig := range sigs {
		sigTag := sig
		if sigTag == "" {
			sigTag = "plain"
		}
		id := fmt.Sprintf("wg/%s/imp:%s-%d-%d-%d", ep, sigTag, jc, jmin, jmax)
		gen = append(gen, Strategy{
			ID:        id,
			Transport: "wg",
			Params: map[string]string{
				"endpoint": ep,
				"sig":      sig,
				"jc":       strconv.Itoa(jc),
				"jmin":     strconv.Itoa(jmin),
				"jmax":     strconv.Itoa(jmax),
			},
		})
	}
	for range 1 {
		for _, s := range gen {
			mem.RecordGenes(nk, s, true)
			mem.Record(nk, s.ID, true, 80*time.Millisecond)
		}
	}
	mem.AddGenerated(nk, gen)
	for _, s := range gen {
		mem.NoteHall(nk, s, "", 80*time.Millisecond, false)
	}
	Logf("🧬 из импорта: %s Jc=%d/%d/%d → %d стратегий в память сети %s", ep, jc, jmin, jmax, len(gen), nk)
	return len(gen)
}

func (e *Engine) learn(nk string) {
	if e.cfg.Mem == nil || slotIsLocked() {
		return
	}
	rnd := rand.New(rand.NewSource(time.Now().UnixNano()))
	gen := GenerateVariants(nk, e.cfg.Mem, e.allStrategies(nk), 6, rnd, false)
	if len(gen) == 0 {
		return
	}
	e.cfg.Mem.AddGenerated(nk, gen)
	Logf("🧬 все известные способы не сработали — придумал %d новых вариантов обхода для сети %s", len(gen), nk)
}

// blame записывает провал стратегии, но только если зарубежный интернет вообще есть: иначе виновата сеть
// (обрыв или режим белых списков), а не стратегия.
func (e *Engine) blame(nk, id string) bool {
	if e.cfg.NetState != nil {
		if st := e.netState(); st != "ok" {
			Logf("   ⚠ зарубежного интернета нет (%s) — стратегию не виню", st)
			return false
		}
	} else if e.cfg.NetAlive != nil && !e.cfg.NetAlive() {
		Logf("   ⚠ интернета нет совсем — стратегию не виню")
		return false
	}
	if !e.onProbation() { // патч 73
		e.cfg.Mem.Record(nk, id, false, 0)
	}
	return true
}

// waitOnline ждёт, пока зарубежный интернет появится (или станет понятно, что включены белые списки).
// Проверки редеют: 3 с, затем 10 с, затем 30 с.
func (e *Engine) waitOnline(ctx context.Context) {
	iv := 3 * time.Second
	start := time.Now()
	for {
		select {
		case <-ctx.Done():
			return
		case <-e.cfg.NetChanged:
		case <-screenWake:
			iv, start = 3*time.Second, time.Now()
		case <-time.After(iv):
		}
		if e.cfg.NetState != nil {
			if st := e.netState(); st == "ok" || st == "whitelist" {
				return
			}
		} else if e.cfg.NetAlive == nil || e.cfg.NetAlive() {
			return
		}
		if since := time.Since(start); since > 10*time.Minute {
			iv = 30 * time.Second
		} else if since > time.Minute {
			iv = 10 * time.Second
		}
	}
}

// grow пополняет пул: придумывает новые варианты на основе стратегий, которые уже работали.
var (
	growMu     sync.Mutex
	lastGrowAt = map[string]time.Time{}
)

func (e *Engine) ensurePool(nk string) {
	if slotIsLocked() {
		return
	}
	// Патч 45: раньше «придумываю запас» срабатывало на КАЖДОМ подключении (в отчётах ТВ: 2×12 вариантов при каждом старте).
	// Теперь не чаще раза в 30 минут на сеть.
	growMu.Lock()
	if time.Since(lastGrowAt[nk]) < 30*time.Minute {
		growMu.Unlock()
		return
	}
	growMu.Unlock()
	h, _, _ := e.poolCounts(nk)
	sum := 0
	for _, n := range h {
		sum += n
	}
	if sum < 3 {
		Logf("🧬 мало рабочих стратегий (%d) — придумываю запас", sum)
		e.grow(nk)
		growMu.Lock()
		lastGrowAt[nk] = time.Now()
		growMu.Unlock()
	}
}

func (e *Engine) grow(nk string) {
	if e.cfg.Mem == nil || slotIsLocked() {
		return
	}
	rnd := rand.New(rand.NewSource(time.Now().UnixNano()))
	// Патч 67: меньше «воды» — 4 варианта мутаций; auto-WG только если мало живых или явно wg-сеть
	nVar, nAWG := 4, 0
	h, _, _ := e.poolCounts(nk)
	sum := 0
	for _, n := range h {
		sum += n
	}
	if sum < 3 || preferFamilyForNet(nk) == "wg" || rnd.Intn(3) == 0 {
		nAWG = 4
		if sum < 2 {
			nAWG = 6
		}
	}
	gen := GenerateVariants(nk, e.cfg.Mem, e.allStrategies(nk), nVar, rnd, true)
	if nAWG > 0 {
		gen = append(gen, inventAmneziaWG(nk, e.cfg.Mem, nAWG, rnd)...)
	}
	if len(gen) == 0 {
		return
	}
	e.cfg.Mem.AddGenerated(nk, gen)
	Logf("🧬 пополняю пул: придумал %d новых вариантов (в т.ч. auto-conf WG)", len(gen))
}
