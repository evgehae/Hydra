//go:build windows && usque

// hydra-win: Windows-версия Гидры. Этап 0: команда probe, которая НИЧЕГО не меняет в Windows (ни сеть, ни маршруты,
// ни драйверы): регистрирует аккаунт WARP, подключается к нему общим ядром Гидры, проверяет Telegram и YouTube и
// пишет отчёт в файл рядом с программой.
package main

import (
	"bufio"
	"context"
	"errors"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"regexp"
	"runtime"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"

	hydra "hydra/core"
)

const version = "0.11.0"

func main() {
	setUTF8Console()
	args := os.Args[1:]
	cmd := "up"
	if len(args) > 0 {
		cmd = strings.ToLower(args[0])
	}
	secs := 480
	for i, a := range args {
		if a == "--secs" && i+1 < len(args) {
			fmt.Sscanf(args[i+1], "%d", &secs)
		}
	}
	switch cmd {
	case "version", "--version":
		fmt.Println("hydra-win", version)
	case "help", "-h", "--help":
		usage()
	case "up":
		code := runUI(len(args) > 1 && args[1] == "--hidden")
		if code != 0 { // окно не должно закрыться сразу
			fmt.Println()
			fmt.Println("Нажми Enter, чтобы закрыть окно…")
			bufio.NewReader(os.Stdin).ReadString('\n')
		}
		os.Exit(code)
	case "uninstall":
		os.Exit(uninstall())
	case "cleanup":
		os.Exit(cleanup())
	case "probe":
		code := runProbe(secs)
		if len(args) <= 1 { // окно не должно закрыться сразу
			fmt.Println()
			fmt.Println("Нажми Enter, чтобы закрыть окно…")
			bufio.NewReader(os.Stdin).ReadString('\n')
		}
		os.Exit(code)
	default:
		usage()
		os.Exit(1)
	}
}

func usage() {
	fmt.Println("hydra-win " + version)
	fmt.Println()
	fmt.Println("  hydra-win [up]               открыть окно управления (нужны права администратора)")
	fmt.Println("  hydra-win cleanup            убрать маршруты Гидры")
	fmt.Println("  hydra-win probe [--secs 480]   проверить, что Гидра подключается к WARP из этого компьютера")
	fmt.Println("                                (ничего не меняет в Windows; отчёт сохраняется в файл)")
	fmt.Println("  hydra-win version             показать версию")
}

// setUTF8Console включает UTF-8 в окне командной строки, иначе русские буквы превращаются в кракозябры.
func setUTF8Console() {
	k := syscall.NewLazyDLL("kernel32.dll")
	k.NewProc("SetConsoleOutputCP").Call(65001)
	k.NewProc("SetConsoleCP").Call(65001)
}

// reporter печатает в окно и одновременно копит текст для файла отчёта.
type reporter struct {
	mu  sync.Mutex
	buf strings.Builder
}

func (r *reporter) say(format string, a ...any) {
	line := fmt.Sprintf(format, a...)
	r.mu.Lock()
	r.buf.WriteString(line + "\n")
	r.mu.Unlock()
	// значки ✔ ✘ в старых шрифтах окна не рисуются
	fmt.Println(strings.NewReplacer("✔", "[+]", "✘", "[-]").Replace(line))
}

func dataDir() string {
	base, err := os.UserConfigDir()
	if err != nil || base == "" {
		base = "."
	}
	d := filepath.Join(base, "hydra-win")
	_ = os.MkdirAll(d, 0o700)
	return d
}

// reportDir — куда класть отчёт: рядом с программой, чтобы его было легко найти.
func reportDir(fallback string) string {
	if exe, err := os.Executable(); err == nil {
		d := filepath.Dir(exe)
		probe := filepath.Join(d, ".hydra-write-test")
		if f, err := os.Create(probe); err == nil {
			f.Close()
			os.Remove(probe)
			return d
		}
	}
	return fallback
}

func finish(rep *reporter, dir string, code int) int {
	name := "hydra-win-probe-" + time.Now().Format("20060102-150405") + ".txt"
	path := filepath.Join(reportDir(dir), name)
	var sb strings.Builder
	rep.mu.Lock()
	sb.WriteString(rep.buf.String())
	rep.mu.Unlock()
	sb.WriteString("\n---- журнал ядра (последние строки) ----\n")
	sb.WriteString(hydra.JournalText(250))
	sb.WriteString("\n")
	if err := os.WriteFile(path, []byte(sb.String()), 0o644); err != nil {
		fmt.Println("Не удалось сохранить отчёт:", err)
	} else {
		fmt.Println()
		fmt.Println("Отчёт сохранён в файл:")
		fmt.Println("  " + path)
		fmt.Println("Пришли этот файл разработчику.")
	}
	return code
}

func registerAccount(rep *reporter) (*hydra.Account, error) {
	r := hydra.NewRegistrar()
	r.WG = true
	r.DeviceModel = "Windows"
	r.Log = func(s string) { rep.say("   %s", s) }
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	acc, err := r.Register(ctx)
	if err != nil {
		var re *hydra.RegError
		if errors.As(err, &re) {
			return nil, fmt.Errorf("%s: %w", re.Kind, err)
		}
		return nil, err
	}
	return acc, nil
}

func runProbe(secs int) int {
	if secs < 60 {
		secs = 60
	}
	if secs > 900 {
		secs = 900
	}
	rep := &reporter{}
	dir := dataDir()
	hydra.SetJournalFile(filepath.Join(dir, "journal.log"))
	rep.say("hydra-win %s", version)
	rep.say("Система: %s/%s, %s", runtime.GOOS, runtime.GOARCH, runtime.Version())
	rep.say("Папка данных: %s", dir)
	rep.say("Время: %s", time.Now().Format("2006-01-02 15:04:05 -07:00"))
	rep.say("Эта проверка ничего не меняет в Windows: ни сеть, ни маршруты, ни драйверы.")
	rep.say("")

	// 1. аккаунт WARP
	accPath := filepath.Join(dir, "probe-account.json")
	acc, err := hydra.LoadAccount(accPath)
	if err != nil || acc == nil || acc.Kind != "wg" {
		rep.say("1/2 Регистрирую аккаунт WARP (до 90 секунд)…")
		a, rerr := registerAccount(rep)
		if rerr != nil {
			rep.say("   НЕ УДАЛОСЬ: %v", rerr)
			rep.say("   Если Cloudflare недоступен из этой сети, попробуй с другим интернетом (например, раздай с телефона).")
			return finish(rep, dir, 2)
		}
		if serr := a.Save(accPath); serr != nil {
			rep.say("   Не удалось сохранить аккаунт: %v", serr)
			return finish(rep, dir, 2)
		}
		acc = a
		rep.say("   готово: аккаунт %s", acc.ID)
	} else {
		rep.say("1/2 Аккаунт WARP уже есть: %s", acc.ID)
	}

	// второй аккаунт — для MASQUE (другой протокол, свой ключ)
	mpath := filepath.Join(dir, "probe-masque.json")
	macc, merr := hydra.LoadAccount(mpath)
	if merr != nil || macc == nil || macc.Kind == "wg" {
		rep.say("    Регистрирую аккаунт MASQUE…")
		a, rerr := registerMasque(rep)
		switch {
		case rerr != nil:
			rep.say("   MASQUE не зарегистрировался: %v (проверяю только WireGuard)", rerr)
			macc = nil
		case a.Kind == "wg":
			rep.say("   Cloudflare выдал только WireGuard: MASQUE проверить не получится")
			macc = nil
		default:
			macc = a
			if serr := a.Save(mpath); serr != nil {
				rep.say("   Не удалось сохранить аккаунт MASQUE: %v", serr)
			}
			rep.say("   готово: аккаунт %s", a.ID)
		}
	}

	// 2. перебор входов: каждый проверяется отдельным движком, вход годится, только если через него отвечают сервисы
	list := mixStrategies(hydra.WGStrategies(acc))
	if macc != nil {
		list = alternate(masqueList(macc), list) // MASQUE первым: WireGuard без чужого VPN уже умирал
	}
	if len(list) == 0 {
		rep.say("   для аккаунтов нет ни одного входа")
		return finish(rep, dir, 2)
	}
	if n := foreignVPN(); n != "" {
		rep.say("⚠ Похоже, включён другой VPN (%s). Выключи его и запусти проверку заново: иначе результат неверный.", n)
	}
	rep.say("2/2 Перебираю входы WARP, MASQUE и WireGuard по очереди (до %d секунд, всего вариантов %d)…", secs, len(list))
	deadline := time.Now().Add(time.Duration(secs) * time.Second)
	var good []string
	tried, connected := 0, 0
	for _, s := range list {
		if len(good) >= 2 || !time.Now().Before(deadline) {
			break
		}
		tried++
		a := acc
		if s.Transport == "masque" {
			a = macc
		}
		r := tryEntry(a, s)
		if r.up {
			connected++
		}
		rep.say("   %2d. %-34s %s", tried, s.ID, r.text)
		if r.ok {
			good = append(good, s.ID+" ("+r.colo+")")
			if len(good) == 1 {
				for _, l := range strings.Split(strings.TrimSpace(r.full), "\n") {
					rep.say("       %s", strings.TrimSpace(l))
				}
			}
		}
	}
	rep.say("")
	rep.say("ИТОГ: проверено входов %d, подключились %d, рабочих %d", tried, connected, len(good))
	if len(good) == 0 {
		rep.say("      Ни один из проверенных входов не держится с этой сетью ✘")
		return finish(rep, dir, 3)
	}
	for _, g := range good {
		rep.say("      работает ✔ %s", g)
	}
	return finish(rep, dir, 0)
}

type entryResult struct {
	up, ok     bool
	colo       string
	text, full string
}

var reAvail = regexp.MustCompile(`Доступно (\d+) из (\d+)`)

// tryEntry поднимает отдельный движок с одним входом, проверяет сервисы и то, что туннель не умер следом.
func tryEntry(acc *hydra.Account, s hydra.Strategy) entryResult {
	ip := net.ParseIP(strings.Split(acc.AddrV4, "/")[0])
	if ip == nil {
		return entryResult{text: "в аккаунте нет адреса IPv4"}
	}
	var wgp *hydra.WGPool // для MASQUE остаётся nil: CanRun это учитывает
	var runner hydra.Runner
	var err error
	wait := 6 * time.Second
	if s.Transport == "masque" {
		runner, err = hydra.NewMasqueRunner(acc)
		wait = 10 * time.Second
	} else {
		wgp = hydra.NewWGPool(acc)
		runner, err = hydra.NewWGPoolRunner(wgp)
	}
	if err != nil {
		return entryResult{text: "ошибка запуска: " + err.Error()}
	}
	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = []hydra.Strategy{s}
	cfg.Runner = runner
	cfg.NetKey = func() string { return "win-probe" }
	cfg.SoftFallback = true
	cfg.DropV6 = true
	cfg.ServiceGate = false // сервисы проверяем сами
	cfg.YouTubeGate = false
	cfg.NetAlive = func() bool { return true }
	cfg.CanRun = func(x hydra.Strategy) bool { return wgp.CanRun(x) }
	cfg.Parallel = 1
	cfg.NoSlotRelax = true
	if s.Transport == "masque" {
		cfg.UpTimeout = 7 * time.Second // QUIC/TLS поднимается дольше WireGuard
	}

	e := hydra.NewEngine(newNullTun(), cfg)
	ctx, cancel := context.WithTimeout(context.Background(), 75*time.Second)
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer func() { _ = recover() }()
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

	var st hydra.Status
	for end := time.Now().Add(wait); time.Now().Before(end); time.Sleep(200 * time.Millisecond) {
		if st = e.Status(); st.State == "up" {
			break
		}
	}
	if st.State != "up" {
		return entryResult{text: "не подключился"}
	}
	res := entryResult{up: true, colo: st.Colo}
	ck, ckCancel := context.WithTimeout(ctx, 40*time.Second)
	defer ckCancel()
	res.full = e.ServiceCheck(ck)
	n, total := 0, 0
	if m := reAvail.FindStringSubmatch(res.full); m != nil {
		n, _ = strconv.Atoi(m[1])
		total, _ = strconv.Atoi(m[2])
	}
	yt, tg := parseChecks(res.full)
	head := fmt.Sprintf("%s %d мс: ", st.Colo, st.RTT.Milliseconds())
	if n == 0 {
		res.text = head + "подключился, но данные не идут"
		return res
	}
	if !yt || !tg {
		res.text = head + fmt.Sprintf("сервисов %d из %d (Telegram %s, YouTube %s)", n, total, word(tg), word(yt))
		return res
	}
	// первый замер показал: вход может умереть через несколько секунд после подключения
	for end := time.Now().Add(20 * time.Second); time.Now().Before(end); time.Sleep(500 * time.Millisecond) {
		if e.Status().State != "up" {
			res.text = head + fmt.Sprintf("сервисов %d из %d, но туннель умер через несколько секунд", n, total)
			return res
		}
	}
	res.ok = true
	res.text = head + fmt.Sprintf("РАБОТАЕТ, сервисов %d из %d ✔", n, total)
	return res
}

func registerMasque(rep *reporter) (*hydra.Account, error) {
	r := hydra.NewRegistrar()
	r.DeviceModel = "Windows"
	r.Log = func(s string) { rep.say("   %s", s) }
	ctx, cancel := context.WithTimeout(context.Background(), 90*time.Second)
	defer cancel()
	return r.Register(ctx)
}

// masqueList: на четыре входа HTTP/3 (UDP) один HTTP/2 (TCP — на случай, если режут UDP).
func masqueList(acc *hydra.Account) []hydra.Strategy {
	var h3, h2 []hydra.Strategy
	for _, s := range hydra.MasqueStrategies(acc) {
		if s.Params["h2"] == "1" {
			h2 = append(h2, s)
		} else {
			h3 = append(h3, s)
		}
	}
	h3 = mixStrategies(h3)
	var out []hydra.Strategy
	for len(h3) > 0 || len(h2) > 0 {
		n := 4
		if n > len(h3) {
			n = len(h3)
		}
		out = append(out, h3[:n]...)
		h3 = h3[n:]
		if len(h2) > 0 {
			out = append(out, h2[0])
			h2 = h2[1:]
		}
	}
	return out
}

// alternate берёт входы из двух списков по очереди.
func alternate(a, b []hydra.Strategy) []hydra.Strategy {
	out := make([]hydra.Strategy, 0, len(a)+len(b))
	for i := 0; i < len(a) || i < len(b); i++ {
		if i < len(a) {
			out = append(out, a[i])
		}
		if i < len(b) {
			out = append(out, b[i])
		}
	}
	return out
}

// mixStrategies чередует адреса и прологи: первые попытки должны различаться как можно сильнее.
func mixStrategies(all []hydra.Strategy) []hydra.Strategy {
	var hosts []string
	by := map[string][]hydra.Strategy{}
	longest := 0
	for _, s := range all {
		h := s.Params["endpoint"]
		if _, ok := by[h]; !ok {
			hosts = append(hosts, h)
		}
		by[h] = append(by[h], s)
		if len(by[h]) > longest {
			longest = len(by[h])
		}
	}
	out := make([]hydra.Strategy, 0, len(all))
	for r := 0; r < longest; r++ {
		for j, h := range hosts {
			v := by[h]
			if r < len(v) {
				out = append(out, v[(r+j)%len(v)])
			}
		}
	}
	return out
}

// foreignVPN — имя включённого адаптера другого VPN (например, приложения 1.1.1.1), если он есть.
func foreignVPN() string {
	ifs, err := net.Interfaces()
	if err != nil {
		return ""
	}
	for _, i := range ifs {
		n := strings.ToLower(i.Name)
		if i.Flags&net.FlagUp == 0 {
			continue
		}
		for _, k := range []string{"warp", "wireguard", "wintun", "openvpn", "amnezia"} {
			if strings.Contains(n, k) {
				return i.Name
			}
		}
	}
	return ""
}

func word(ok bool) string {
	if ok {
		return "РАБОТАЕТ ✔"
	}
	return "НЕ отвечает ✘"
}

// parseChecks — те же правила, что в Android-службе (mobile/probeslot.go).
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
	return !ytBad, dc2 && dc4
}

// nullTun — виртуальный TUN: приложений за ним нет, читать нечего, писать некуда.
type nullTun struct {
	done chan struct{}
	once sync.Once
}

func newNullTun() *nullTun { return &nullTun{done: make(chan struct{})} }

func (t *nullTun) Read(p []byte) (int, error)  { <-t.done; return 0, io.EOF }
func (t *nullTun) Write(p []byte) (int, error) { return len(p), nil }
func (t *nullTun) Close() error                { t.once.Do(func() { close(t.done) }); return nil }
