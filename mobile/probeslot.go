//go:build usque

package mobile

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"
	"sync"
	"time"

	hydra "hydra/core"
)

// Патч 51: фоновый опрос запасных слотов БЕЗ остановки основного туннеля.
// Поднимается второй (пробный) движок на виртуальном TUN: у него свой аккаунт слота, он проходит стратегии слота,
// после подключения проверяет Telegram и YouTube (те же проверки, что у основного туннеля) и закрывается.
// Основной VPN при этом не трогается: никакого мигания интернета.

var probeMu sync.Mutex

// nullTun — виртуальный TUN: приложений за ним нет, читать нечего, писать некуда.
type nullTun struct {
	done chan struct{}
	once sync.Once
}

func newNullTun() *nullTun { return &nullTun{done: make(chan struct{})} }

func (t *nullTun) Read(p []byte) (int, error)  { <-t.done; return 0, io.EOF }
func (t *nullTun) Write(p []byte) (int, error) { return len(p), nil }
func (t *nullTun) Close() error                { t.once.Do(func() { close(t.done) }); return nil }

func b2i(b bool) int {
	if b {
		return 1
	}
	return 0
}

// parseChecks — те же правила, что в службе: YouTube «мёртв», только если не отвечают оба медиа-хоста либо www вместе с медиа.
func parseChecks(res string) (yt, tg bool) {
	var wwwBad, gvBad, imgBad, dc2, dc4 bool
	for _, l := range strings.Split(res, "\n") {
		l = strings.TrimSpace(l)
		switch {
		case strings.HasPrefix(l, "✔ Telegram DC2"):
			dc2 = true
		case strings.HasPrefix(l, "✔ Telegram DC4"):
			dc4 = true
		case strings.HasPrefix(l, "✘ YouTube"):
			wwwBad = true
		case strings.HasPrefix(l, "✘ Медиа YouTube (googlevideo)"):
			gvBad = true
		case strings.HasPrefix(l, "✘ Медиа YouTube (ytimg)"):
			imgBad = true
		}
	}
	ytBad := (gvBad && imgBad) || (wwwBad && (gvBad || imgBad))
	// Патч 96: Telegram у слота жив, только если по-настоящему (MTProto) отвечают DC2 и DC4, как в основной проверке.
	// Раньше «любой ✔ Telegram» считал живым слот, у которого DC1/3 отвечали, а DC2/DC4 молчали.
	tg = dc2 && dc4
	return !ytBad, tg
}

// tgDCSummary — построчный итог проверки Telegram по дата-центрам: «DC1/3 ✔ · DC2 ✘ · DC4 ✔ · API ✔ …» (патч 114).
// Раньше в отчёте было только «TG ✔/✘», и нельзя было понять, какой именно дата-центр Telegram молчит на этом входе.
func tgDCSummary(res string) string {
	var out []string
	for _, l := range strings.Split(res, "\n") {
		l = strings.TrimSpace(l)
		mark := ""
		switch {
		case strings.HasPrefix(l, "✔"):
			mark = "✔"
		case strings.HasPrefix(l, "✘"):
			mark = "✘"
		default:
			continue
		}
		i := strings.Index(l, "Telegram")
		if i < 0 {
			continue
		}
		lab := strings.TrimSpace(l[i+len("Telegram"):])
		if j := strings.IndexAny(lab, "(—"); j >= 0 {
			lab = strings.TrimSpace(lab[:j])
		}
		if r := []rune(lab); len(r) > 12 {
			lab = string(r[:12])
		}
		if lab == "" {
			lab = "?"
		}
		out = append(out, lab+" "+mark)
	}
	return strings.ReplaceAll(strings.Join(out, " · "), "|", "/")
}

// ProbeSlot опрашивает слот отдельным движком. Ответ: "<R>|<yt>|<tg>|<rtt мс>|<дата-центр>|<стратегия>|<сообщение>",
// где R: 1 — слот подключился (дальше смотреть yt/tg), 0 — не подключился, ? — проверка прервана, результат не считать.
func ProbeSlot(dir, id, spec string, timeoutSec int) string {
	fail := func(msg string) string { return "0|0|0|0|||" + strings.ReplaceAll(msg, "|", "/") }
	if !slotIDRe.MatchString(id) {
		return fail("плохой id слота")
	}
	if timeoutSec < 15 {
		timeoutSec = 15
	}
	if timeoutSec > 90 {
		timeoutSec = 90
	}
	if !probeMu.TryLock() {
		return "?|0|0|0|||пробный движок занят"
	}
	defer probeMu.Unlock()

	acc, err := hydra.LoadAccount(slotPath(dir, id))
	if err != nil || acc == nil {
		return fail("аккаунт слота не найден")
	}
	runners := map[string]hydra.Runner{}
	var strategies []hydra.Strategy
	var wgp *hydra.WGPool
	if acc.Kind == "wg" {
		wgp = hydra.NewWGPool(acc)
		r, err := hydra.NewWGPoolRunner(wgp)
		if err != nil {
			return fail(err.Error())
		}
		runners["wg"] = r
		strategies = hydra.WGStrategies(acc)
	} else {
		r, err := hydra.NewMasqueRunner(acc)
		if err != nil {
			return fail(err.Error())
		}
		runners["masque"] = r
		strategies = hydra.MasqueStrategies(acc)
	}
	var only []hydra.Strategy
	for _, s := range strategies {
		if slotMatch(spec, s.ID) {
			only = append(only, s)
		}
	}
	if len(only) > 0 {
		strategies = only
	}
	if len(strategies) == 0 {
		return fail("нет стратегий")
	}
	// Патч 73: новый аккаунт проверяется на тех маршрутах, где сеть уже пропускает данные,
	// иначе хороший аккаунт «не поднимается» только из-за мёртвых адресов в начале списка.
	vpnMu.Lock()
	main := vpnEngine
	vpnMu.Unlock()
	if main != nil && acc.Kind == "wg" {
		first := main.ProvenWG(3)
		seen := map[string]bool{}
		for _, s := range first {
			seen[s.ID] = true
		}
		for _, s := range strategies {
			if !seen[s.ID] {
				first = append(first, s)
			}
		}
		strategies = first
	}
	ip := net.ParseIP(strings.Split(acc.AddrV4, "/")[0])
	if ip == nil {
		return fail("в аккаунте нет IPv4")
	}
	runner := func(ctx context.Context, d hydra.PacketDevice, s hydra.Strategy) error {
		r := runners[s.Transport]
		if r == nil {
			return fmt.Errorf("нет транспорта %q", s.Transport)
		}
		return r(ctx, d, s)
	}

	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = strategies
	cfg.Runner = runner
	cfg.Policy = currentPolicy()
	cfg.NetKey = func() string { return "probe" } // своя «сеть» в памяти пробного движка: основную память не трогаем
	cfg.SoftFallback = currentFallback()
	cfg.DropV6 = true
	cfg.ServiceGate = false // Telegram/YouTube проверяем сами, ниже
	cfg.YouTubeGate = false
	cfg.NetAlive = realNetAlive
	cfg.CanRun = func(s hydra.Strategy) bool { return wgp.CanRun(s) } // wgp может быть nil: метод это учитывает
	cfg.Parallel = 1
	cfg.NoSlotRelax = true
	cfg.UpTimeout = time.Duration(currentUpTimeout()) * time.Millisecond

	tun := newNullTun()
	e := hydra.NewEngine(tun, cfg)
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(timeoutSec+40)*time.Second)
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer func() {
			if r := recover(); r != nil {
				hydra.Logf("💥 паника пробного движка: %v", r)
			}
		}()
		e.Run(ctx)
	}()
	defer func() {
		cancel()
		e.Close()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
		}
	}()

	deadline := time.Now().Add(time.Duration(timeoutSec) * time.Second)
	up := false
	var st hydra.Status
	for time.Now().Before(deadline) && ctx.Err() == nil {
		st = e.Status()
		if st.State == "up" {
			up = true
			break
		}
		time.Sleep(300 * time.Millisecond)
	}
	if !up {
		return fail(fmt.Sprintf("не поднялся за %d с (%s)", timeoutSec, st.Strategy))
	}
	st = e.Status()

	ck, ckCancel := context.WithTimeout(ctx, 30*time.Second)
	defer ckCancel()
	res := e.ServiceCheck(ck)
	if strings.Contains(res, "очередь проб переполнена") || strings.Contains(res, "проверять нечего") {
		return "?|0|0|0|||проверка прервана"
	}
	yt, tg := parseChecks(res)
	// Патч 73: в скачиваемый .conf пишем адрес, на котором аккаунт реально заработал
	if p := strings.Split(st.Strategy, "/"); (yt || tg) && !acc.Custom && len(p) >= 3 && p[0] == "wg" {
		if _, _, err := net.SplitHostPort(p[1]); err == nil {
			acc.EndpointV4 = p[1]
			_ = acc.Save(slotPath(dir, id))
		}
	}
	if !yt { // подтверждение: одна повторная проверка через несколько секунд (как в службе: два провала подряд)
		time.Sleep(5 * time.Second)
		res = e.ServiceCheck(ck)
		if strings.Contains(res, "очередь проб переполнена") || strings.Contains(res, "проверять нечего") {
			return "?|0|0|0|||проверка прервана"
		}
		yt, tg = parseChecks(res)
	}
	dc := tgDCSummary(res)
	if dc == "" {
		dc = "ok"
	}
	return fmt.Sprintf("1|%d|%d|%d|%s|%s|%s", b2i(yt), b2i(tg), st.RTT.Milliseconds(), st.Colo, st.Strategy, dc)
}
