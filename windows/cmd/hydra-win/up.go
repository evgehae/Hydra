//go:build windows && usque

// W1: виртуальная сетевая карта (wintun), через Гидру идут ТОЛЬКО адреса Telegram. Карта и маршруты существуют,
// пока работает программа: при закрытии окна или сбое Windows убирает их вместе с адаптером.
package main

import (
	"bufio"
	"context"
	"net"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	hydra "hydra/core"

	"golang.zx2c4.com/wireguard/tun"
)

const ifName = "Hydra"

// официальные сети Telegram (core.telegram.org/resources/cidr.txt)
var telegramNets = []string{
	"91.105.192.0/23", "91.108.4.0/22", "91.108.8.0/22", "91.108.12.0/22", "91.108.16.0/22",
	"91.108.20.0/22", "91.108.56.0/22", "95.161.64.0/20", "149.154.160.0/20", "185.76.151.0/24",
}

// проверены probe на этом компьютере: с них начинаем
var provenIDs = []string{"h2/162.159.198.2/std", "wg/8.6.112.0:2408/s3"}

// winTun переводит пакетный интерфейс wireguard-go (пачками) в «один пакет за Read/Write», как ждёт движок.
type winTun struct {
	dev   tun.Device
	rmu   sync.Mutex
	rbuf  [][]byte
	sizes []int
	once  sync.Once
}

func (t *winTun) Read(p []byte) (int, error) {
	t.rmu.Lock()
	defer t.rmu.Unlock()
	for {
		n, err := t.dev.Read(t.rbuf, t.sizes, 0)
		if err != nil {
			return 0, err
		}
		if n > 0 && t.sizes[0] > 0 {
			return copy(p, t.rbuf[0][:t.sizes[0]]), nil
		}
	}
}

func (t *winTun) Write(p []byte) (int, error) {
	if _, err := t.dev.Write([][]byte{p}, 0); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (t *winTun) Close() error {
	var err error
	t.once.Do(func() { err = t.dev.Close() })
	return err
}

func netsh(args ...string) error {
	return exec.Command("netsh", append([]string{"interface", "ipv4"}, args...)...).Run()
}

func setupInterface(rep *reporter, addr string) bool {
	var err error
	for i := 0; i < 20; i++ { // свежий адаптер Windows видит не сразу
		if err = netsh("set", "address", "name="+ifName, "source=static", "address="+addr, "mask=255.255.255.255"); err == nil {
			break
		}
		time.Sleep(500 * time.Millisecond)
	}
	if err != nil {
		rep.say("   не удалось назначить адрес карте: %v", err)
		return false
	}
	if err := netsh("set", "subinterface", ifName, "mtu=1280", "store=active"); err != nil {
		rep.say("   не удалось задать MTU: %v", err)
	}
	ok := 0
	for _, p := range telegramNets {
		if err := netsh("add", "route", "prefix="+p, "interface="+ifName, "metric=1", "store=active"); err != nil {
			rep.say("   маршрут %s не добавился: %v", p, err)
			continue
		}
		ok++
	}
	rep.say("   маршрутов Telegram добавлено: %d из %d", ok, len(telegramNets))
	return ok > 0
}

func cleanup() int {
	if _, err := net.InterfaceByName(ifName); err != nil {
		os.Stdout.WriteString("Карты Hydra в системе нет: убирать нечего.\n")
		return 0
	}
	for _, p := range telegramNets {
		_ = netsh("delete", "route", "prefix="+p, "interface="+ifName)
	}
	os.Stdout.WriteString("Маршруты Telegram удалены. Если hydra-win ещё запущена, закрой её окно: карта исчезнет сама.\n")
	return 0
}

// upStrategies: сначала проверенные входы, затем остальные MASQUE и WireGuard по очереди.
func upStrategies(acc, macc *hydra.Account) []hydra.Strategy {
	all := mixStrategies(hydra.WGStrategies(acc))
	if macc != nil {
		all = alternate(masqueList(macc), all)
	}
	var first, rest []hydra.Strategy
	for _, id := range provenIDs {
		for _, s := range all {
			if s.ID == id {
				first = append(first, s)
			}
		}
	}
	for _, s := range all {
		if s.ID != provenIDs[0] && s.ID != provenIDs[1] {
			rest = append(rest, s)
		}
	}
	return append(first, rest...)
}

func runUp() int {
	rep := &reporter{}
	dir := dataDir()
	hydra.SetJournalFile(filepath.Join(dir, "journal.log"))
	rep.say("hydra-win %s: только Telegram идёт через Гидру", version)
	rep.say("Время: %s", time.Now().Format("2006-01-02 15:04:05 -07:00"))

	report := filepath.Join(reportDir(dir), "hydra-win-up-"+time.Now().Format("20060102-150405")+".txt")
	save := func() {
		rep.mu.Lock()
		text := rep.buf.String()
		rep.mu.Unlock()
		text += "\n---- журнал ядра (последние строки) ----\n" + hydra.JournalText(250) + "\n"
		_ = os.WriteFile(report, []byte(text), 0o644)
	}
	fail := func() int {
		save()
		rep.say("Отчёт: %s", report)
		return 2
	}

	if exe, err := os.Executable(); err == nil {
		if _, err := os.Stat(filepath.Join(filepath.Dir(exe), "wintun.dll")); err != nil {
			rep.say("Рядом с программой нет wintun.dll: распакуй весь архив в одну папку.")
			return fail()
		}
	}
	if n := foreignVPN(); n != "" {
		rep.say("⚠ Похоже, включён другой VPN (%s). Лучше выключить его.", n)
	}

	accPath := filepath.Join(dir, "probe-account.json")
	acc, err := hydra.LoadAccount(accPath)
	if err != nil || acc == nil || acc.Kind != "wg" {
		a, rerr := registerAccount(rep)
		if rerr != nil {
			rep.say("Не удалось зарегистрировать аккаунт: %v", rerr)
			return fail()
		}
		_ = a.Save(accPath)
		acc = a
	}
	mpath := filepath.Join(dir, "probe-masque.json")
	macc, merr := hydra.LoadAccount(mpath)
	if merr != nil || macc == nil || macc.Kind == "wg" {
		macc = nil
		if a, rerr := registerMasque(rep); rerr == nil && a.Kind != "wg" {
			_ = a.Save(mpath)
			macc = a
		}
	}

	runners := map[string]hydra.Runner{}
	wgp := hydra.NewWGPool(acc)
	wr, err := hydra.NewWGPoolRunner(wgp)
	if err != nil {
		rep.say("Ошибка движка WireGuard: %v", err)
		return fail()
	}
	runners["wg"] = wr
	primary := acc
	if macc != nil {
		mr, err := hydra.NewMasqueRunner(macc)
		if err != nil {
			rep.say("MASQUE не запустился: %v", err)
			macc = nil
		} else {
			runners["masque"] = mr
			primary = macc // MASQUE не переписывает адреса: карта получает его адрес, WireGuard переписывает сам
		}
	}
	addr := strings.Split(primary.AddrV4, "/")[0]
	ip := net.ParseIP(addr)
	if ip == nil {
		rep.say("В аккаунте нет адреса IPv4")
		return fail()
	}
	strategies := upStrategies(acc, macc)

	rep.say("1/2 Создаю сетевую карту…")
	dev, err := tun.CreateTUN(ifName, 1280)
	if err != nil {
		rep.say("   не получилось: %v", err)
		rep.say("   Запусти программу от имени администратора: правой кнопкой → «Запуск от имени администратора».")
		return fail()
	}
	wt := &winTun{dev: dev, rbuf: [][]byte{make([]byte, 2048)}, sizes: make([]int, 1)}
	defer wt.Close()
	if !setupInterface(rep, addr) {
		return fail()
	}
	hydra.SetTunAddr(addr)

	mem, _ := hydra.LoadMemory(filepath.Join(dir, "memory.json"))
	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = strategies
	cfg.Runner = func(ctx context.Context, d hydra.PacketDevice, s hydra.Strategy) error {
		return runners[s.Transport](ctx, d, s)
	}
	cfg.Mem = mem
	cfg.NetKey = func() string { return "win" }
	cfg.SoftFallback = true
	cfg.DropV6 = true
	cfg.UpTimeout = 6 * time.Second
	cfg.NetAlive = func() bool { return true }
	cfg.CanRun = func(s hydra.Strategy) bool { return wgp.CanRun(s) }
	cfg.Parallel = 1

	e := hydra.NewEngine(wt, cfg)
	ctx, cancel := context.WithCancel(context.Background())
	done := make(chan struct{})
	go func() {
		defer close(done)
		e.Run(ctx)
	}()

	stop := make(chan os.Signal, 2)
	signal.Notify(stop, os.Interrupt, syscall.SIGTERM)
	go func() {
		if _, err := bufio.NewReader(os.Stdin).ReadString('\n'); err == nil {
			stop <- os.Interrupt
		}
	}()

	rep.say("2/2 Подключаюсь. Открой Telegram. Чтобы выключить, нажми Enter.")
	tick := time.NewTicker(time.Second)
	defer tick.Stop()
	last := ""
	for i := 1; ; i++ {
		select {
		case <-stop:
		case <-done:
			rep.say("Движок остановился.")
		case <-tick.C:
			st := e.Status()
			if cur := st.State + " " + st.Strategy; cur != last {
				last = cur
				rep.say("%s  %s %s %s", time.Now().Format("15:04:05"), st.State, st.Strategy, st.Colo)
			}
			if i%15 == 0 {
				rx, tx := e.Traffic()
				rep.say("%s  Telegram: получено %d КБ, отправлено %d КБ", time.Now().Format("15:04:05"), rx/1024, tx/1024)
			}
			if i%5 == 0 {
				save()
			}
			continue
		}
		break
	}
	save() // сразу: при закрытии крестиком Windows даёт всего несколько секунд
	cancel()
	e.Close()
	select {
	case <-done:
	case <-time.After(2 * time.Second):
	}
	rep.say("Выключено. Отчёт: %s", report)
	save()
	return 0
}
