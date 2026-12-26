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
	"runtime"
	"strings"
	"sync"
	"syscall"
	"time"

	hydra "hydra/core"
)

const version = "0.0.1 (этап 0: проверка probe)"

func main() {
	setUTF8Console()
	args := os.Args[1:]
	cmd := "probe"
	if len(args) > 0 {
		cmd = strings.ToLower(args[0])
	}
	secs := 60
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
	case "probe":
		code := runProbe(secs)
		if len(args) == 0 { // запуск двойным щелчком: окно не должно закрыться сразу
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
	fmt.Println("  hydra-win probe [--secs 60]   проверить, что Гидра подключается к WARP из этого компьютера")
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
	sb.WriteString(hydra.JournalText(120))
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
	if secs < 20 {
		secs = 20
	}
	if secs > 180 {
		secs = 180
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
		rep.say("1/3 Регистрирую аккаунт WARP (до 90 секунд)…")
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
		rep.say("1/3 Аккаунт WARP уже есть: %s", acc.ID)
	}

	// 2. подключение общим ядром Гидры
	rep.say("2/3 Подключаюсь к WARP: перебираю входы (до %d секунд)…", secs)
	wgp := hydra.NewWGPool(acc)
	runner, rerr := hydra.NewWGPoolRunner(wgp)
	if rerr != nil {
		rep.say("   ошибка движка WireGuard: %v", rerr)
		return finish(rep, dir, 2)
	}
	strategies := hydra.WGStrategies(acc)
	if len(strategies) == 0 {
		rep.say("   для аккаунта нет ни одного входа")
		return finish(rep, dir, 2)
	}
	ip := net.ParseIP(strings.Split(acc.AddrV4, "/")[0])
	if ip == nil {
		rep.say("   в аккаунте нет адреса IPv4")
		return finish(rep, dir, 2)
	}
	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = strategies
	cfg.Runner = runner
	cfg.NetKey = func() string { return "win-probe" }
	cfg.SoftFallback = true
	cfg.DropV6 = true
	cfg.ServiceGate = false // Telegram и YouTube проверяем сами, ниже
	cfg.YouTubeGate = false
	cfg.NetAlive = func() bool { return true }
	cfg.CanRun = func(s hydra.Strategy) bool { return wgp.CanRun(s) }
	cfg.Parallel = 1
	cfg.NoSlotRelax = true

	tun := newNullTun()
	e := hydra.NewEngine(tun, cfg)
	ctx, cancel := context.WithTimeout(context.Background(), time.Duration(secs+60)*time.Second)
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer func() {
			if r := recover(); r != nil {
				rep.say("   паника движка: %v", r)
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

	deadline := time.Now().Add(time.Duration(secs) * time.Second)
	last := ""
	up := false
	var st hydra.Status
	for time.Now().Before(deadline) && ctx.Err() == nil {
		st = e.Status()
		if st.State == "up" {
			up = true
			break
		}
		cur := st.State + " " + st.Strategy
		if cur != last {
			rep.say("   … %s", strings.TrimSpace(cur))
			last = cur
		}
		time.Sleep(500 * time.Millisecond)
	}
	if !up {
		rep.say("   Не подключилось за %d с (последнее состояние: %s %s).", secs, st.State, st.Strategy)
		rep.say("   Возможные причины: сеть режет UDP к Cloudflare, брандмауэр, антивирус.")
		return finish(rep, dir, 3)
	}
	st = e.Status()
	rep.say("   Подключено: вход %s, дата-центр %s, пинг %d мс", st.Strategy, st.Colo, st.RTT.Milliseconds())

	// 3. проверка сервисов
	rep.say("3/3 Проверяю сервисы через WARP (до 40 секунд)…")
	ck, ckCancel := context.WithTimeout(ctx, 40*time.Second)
	defer ckCancel()
	res := e.ServiceCheck(ck)
	if strings.Contains(res, "очередь проб переполнена") || strings.Contains(res, "проверять нечего") || strings.Contains(res, "уже выполняется") {
		time.Sleep(3 * time.Second)
		res = e.ServiceCheck(ck)
	}
	for _, l := range strings.Split(strings.TrimSpace(res), "\n") {
		rep.say("   %s", strings.TrimSpace(l))
	}
	yt, tg := parseChecks(res)
	rep.say("")
	rep.say("ИТОГ: подключение к WARP есть (вход %s, %s, %d мс)", st.Strategy, st.Colo, st.RTT.Milliseconds())
	rep.say("      Telegram (DC2 и DC4): %s", word(tg))
	rep.say("      YouTube:              %s", word(yt))
	return finish(rep, dir, 0)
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
