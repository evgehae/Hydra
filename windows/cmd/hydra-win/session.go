//go:build windows && usque

// Один «сеанс» Гидры: карта, маршруты по выбранным переключателям, движок. Выключение возвращает всё назад.
package main

import (
	"context"
	"errors"
	"net"
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"sync/atomic"
	"time"

	hydra "hydra/core"

	"golang.zx2c4.com/wireguard/tun"
)

const poolSize = 8 // слотов в пуле особых подключений

func slotFile(dir string, i int) string { return filepath.Join(dir, "slot_"+strconv.Itoa(i+1)+".json") }

var serviceNets = map[string][]string{
	"telegram": telegramNets,
	"youtube": {"64.233.160.0/19", "66.102.0.0/20", "66.249.64.0/19", "72.14.192.0/18", "74.125.0.0/16", "108.177.0.0/17",
		"142.250.0.0/15", "172.217.0.0/16", "172.253.0.0/16", "173.194.0.0/16", "192.178.0.0/15", "209.85.128.0/17",
		"216.58.192.0/19", "216.239.32.0/19"},
	"meta": {"31.13.24.0/21", "31.13.64.0/18", "57.144.0.0/14", "102.132.96.0/20", "129.134.0.0/16", "157.240.0.0/16",
		"163.70.128.0/17", "179.60.192.0/22", "185.60.216.0/22"},
	"discord": {"66.22.192.0/18", "162.159.128.0/19"},
}

type session struct {
	engine *hydra.Engine
	cancel context.CancelFunc
	done   chan struct{}
	undo   []func()
	checks atomic.Value // "TG ✔ · YT ✔"
}

func (s *session) stop() {
	if s.cancel != nil {
		s.cancel()
	}
	if s.engine != nil {
		s.engine.Close()
		select {
		case <-s.done:
		case <-time.After(3 * time.Second):
		}
	}
	for i := len(s.undo) - 1; i >= 0; i-- {
		s.undo[i]()
	}
	s.undo = nil
}

func startSession(rep *reporter, set settings) (s *session, err error) {
	dir := dataDir()
	s = &session{done: make(chan struct{})}
	defer func() {
		if err != nil {
			s.stop()
			s = nil
		}
	}()

	accPath := filepath.Join(dir, "probe-account.json")
	acc, lerr := hydra.LoadAccount(accPath)
	if lerr != nil || acc == nil || acc.Kind != "wg" {
		if acc, err = registerAccount(rep); err != nil {
			return
		}
		_ = acc.Save(accPath)
	}
	// особые подключения: свой конфиг или один из четырёх отдельных аккаунтов WARP (только WireGuard)
	special := set.On["special"]
	if special {
		if conf := strings.TrimSpace(set.Conf); conf != "" {
			if acc, err = hydra.ParseWGConfig(conf); err != nil {
				return
			}
		} else {
			slot := slotFile(dir, set.Slot%poolSize)
			a, serr := hydra.LoadAccount(slot)
			if serr != nil || a == nil || a.Kind != "wg" {
				if a, err = registerAccount(rep); err != nil {
					return
				}
				hydra.ApplyAmneziaClientProfile(a)
				_ = a.Save(slot)
			}
			acc = a
		}
	}
	var macc *hydra.Account
	if set.On["masque"] && !special {
		mpath := filepath.Join(dir, "probe-masque.json")
		a, merr := hydra.LoadAccount(mpath)
		if merr != nil || a == nil || a.Kind == "wg" {
			if a, merr = registerMasque(rep); merr == nil && a.Kind != "wg" {
				_ = a.Save(mpath)
			}
		}
		if merr == nil && a != nil && a.Kind != "wg" {
			macc = a
		}
	}

	runners := map[string]hydra.Runner{}
	wgp := hydra.NewWGPool(acc)
	primary := acc
	if macc != nil {
		if r, e := hydra.NewMasqueRunner(macc); e == nil {
			runners["masque"] = r
			primary = macc // карта получает адрес MASQUE, WireGuard переписывает адреса сам
		} else {
			rep.say("MASQUE не запустился: %v", e)
			macc = nil
		}
	}
	if set.On["wireguard"] || special {
		r, e := hydra.NewWGPoolRunner(wgp)
		if e != nil {
			err = e
			return
		}
		runners["wg"] = r
	}
	var strategies []hydra.Strategy
	for _, st := range upStrategies(acc, macc) {
		if runners[st.Transport] != nil {
			strategies = append(strategies, st)
		}
	}
	if macc != nil {
		if ep := strings.TrimSpace(set.Endpoint); ep != "" {
			strategies = append(hydra.CustomEndpointStrategies(ep), strategies...)
		}
		if sni := strings.TrimSpace(set.SNI); sni != "" { // свой SNI — для всех входов MASQUE
			for i, st := range strategies {
				if st.Transport != "masque" {
					continue
				}
				q := map[string]string{}
				for k, v := range st.Params {
					q[k] = v
				}
				q["sni"] = sni
				strategies[i] = hydra.Strategy{ID: st.ID + "@" + sni, Transport: st.Transport, Params: q}
			}
			rep.say("Свой SNI для MASQUE: %s", sni)
		}
	}
	// «Сменить конфиг»: пропускаем уже отвергнутые входы
	var fresh []hydra.Strategy
	for _, st := range strategies {
		if !set.avoid[st.ID] {
			fresh = append(fresh, st)
		}
	}
	if len(fresh) > 0 {
		strategies = fresh
	}
	if len(strategies) == 0 {
		err = errors.New("включи хотя бы один протокол: MASQUE или WireGuard")
		return
	}
	addr := strings.Split(primary.AddrV4, "/")[0]
	ip := net.ParseIP(addr)
	if ip == nil {
		err = errors.New("в аккаунте нет адреса IPv4")
		return
	}

	full := set.On["all"]
	ai := map[string]bool{}
	for _, svc := range aiServices {
		if set.On["ai_"+svc.name] {
			ai[svc.name] = true
		}
	}
	gw, gerr := defaultGateway()
	if gerr != nil {
		err = gerr
		return
	}
	var bypass []string
	if len(ai) > 0 { // DNS-серверы для подбора прокси спрашиваем напрямую
		for _, p := range smartDNS {
			for _, srv := range p.servers {
				bypass = append(bypass, srv+"/32")
			}
		}
	}
	if full {
		bypass = append(endpointNets(strategies), bypass...)
	}
	ruText := ""
	if full && set.On["ru_direct"] { // узнаём адреса до маршрутов Гидры
		var ips []string
		ruText, ips = ruDirect()
		bypass = append(bypass, ips...)
		rep.say("Российские сайты напрямую: %d адресов", len(ips))
	}
	added := directRoutes(gw, bypass)
	var amu sync.Mutex
	closed := false
	allow := func(ip string) {
		amu.Lock()
		defer amu.Unlock()
		if !closed {
			added = append(added, directRoutes(gw, []string{ip + "/32"})...)
		}
	}
	s.undo = append(s.undo, func() {
		amu.Lock()
		defer amu.Unlock()
		closed = true
		removeDirect(gw, added)
	})
	if full && len(added) == 0 {
		err = errors.New("не добавились прямые маршруты (нужны права администратора)")
		return
	}

	var dev tun.Device
	if dev, err = tun.CreateTUN(ifName, 1280); err != nil {
		return
	}
	wt := &winTun{dev: dev, rbuf: [][]byte{make([]byte, 2048)}, sizes: make([]int, 1)}
	s.undo = append(s.undo, func() { _ = wt.Close() })
	for i := 0; i < 20; i++ { // свежую карту Windows видит не сразу
		if err = netsh("set", "address", "name="+ifName, "source=static", "address="+addr, "mask=255.255.255.255"); err == nil {
			break
		}
		time.Sleep(500 * time.Millisecond)
	}
	if err != nil {
		return
	}
	_ = netsh("set", "subinterface", ifName, "mtu=1280", "store=active")

	var prefixes []string
	if full {
		prefixes = []string{"0.0.0.0/1", "128.0.0.0/1"}
	} else {
		prefixes = []string{"1.1.1.1/32"} // DNS через Гидру
		for name, nets := range serviceNets {
			if set.On[name] {
				prefixes = append(prefixes, nets...)
			}
		}
	}
	if !addRoutes(rep, prefixes) {
		err = errors.New("маршруты не добавились")
		return
	}
	useDNS(rep)
	hydra.SetDNSOverrides(ruText)
	hydra.SetTunAddr(addr)

	mem, _ := hydra.LoadMemory(filepath.Join(dir, "memory.json"))
	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = strategies
	cfg.Runner = func(ctx context.Context, d hydra.PacketDevice, st hydra.Strategy) error {
		run := runners[st.Transport]
		if run == nil { // вход из памяти с выключенным протоколом
			return errors.New("протокол выключен: " + st.Transport)
		}
		return run(ctx, d, st)
	}
	cfg.Mem = mem
	cfg.NetKey = func() string { return "win" }
	cfg.SoftFallback = true
	cfg.DropV6 = true
	cfg.ServiceGate = set.On["check"]
	cfg.UpTimeout = 6 * time.Second
	cfg.NetAlive = func() bool { return true }
	cfg.CanRun = func(st hydra.Strategy) bool { return runners[st.Transport] != nil && wgp.CanRun(st) }
	cfg.Parallel = 1

	s.engine = hydra.NewEngine(wt, cfg)
	ctx, cancel := context.WithCancel(context.Background())
	s.cancel = cancel
	e, done := s.engine, s.done
	go func() {
		defer close(done)
		e.Run(ctx)
	}()
	sess := s
	go func() { // один раз после подключения: отвечают ли Telegram и YouTube
		for i := 0; i < 60 && ctx.Err() == nil; i++ {
			if e.Status().State == "up" {
				ck, stopCk := context.WithTimeout(ctx, 40*time.Second)
				defer stopCk()
				yt, tg := parseChecks(e.ServiceCheck(ck))
				if ctx.Err() == nil {
					sess.checks.Store("TG " + mark(tg) + " · YT " + mark(yt))
				}
				return
			}
			time.Sleep(time.Second)
		}
	}()
	if !full {
		var apps []string
		for name, on := range set.On {
			if on && strings.HasPrefix(name, "app:") {
				apps = append(apps, strings.TrimPrefix(name, "app:"))
			}
		}
		for _, a := range strings.Split(set.Custom, ",") {
			if a = strings.TrimSpace(a); a != "" {
				apps = append(apps, a)
			}
		}
		if len(apps) > 0 {
			rep.say("Слежу за приложениями: %s", strings.Join(apps, ", "))
			skip := map[string]bool{}
			for _, p := range added {
				skip[strings.TrimSuffix(p, "/32")] = true
			}
			go watchApps(ctx, rep, apps, skip, os.Getpid())
		}
	}
	hydra.SetBlockQUIC(set.On["quic"])
	hydra.SetBlockList("")
	if set.On["adblock"] {
		go func() { // список может не скачаться, пока туннель не поднялся: пробуем ещё
			for try := 0; try < 6 && ctx.Err() == nil; try++ {
				if n := loadAdList(dir); n > 0 {
					rep.say("Блокировка рекламы: %d доменов", n)
					_ = command("ipconfig", "/flushdns").Run()
					return
				}
				select {
				case <-ctx.Done():
				case <-time.After(30 * time.Second):
				}
			}
			if ctx.Err() == nil {
				rep.say("Блокировка рекламы: список не скачался")
			}
		}()
	}
	if len(ai) > 0 {
		go func() {
			keepAI(ctx, rep, ai, allow, func(text string) {
				hydra.SetDNSOverrides(ruText + text)
				_ = command("ipconfig", "/flushdns").Run()
			})
		}()
	}
	return
}
