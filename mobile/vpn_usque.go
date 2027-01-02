//go:build usque

package mobile

import (
	"strconv"
	"context"
	"fmt"
	"io"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"

	hydra "hydra/core"
)

var (
	vpnMu     sync.Mutex
	vpnEngine *hydra.Engine
	vpnMem    *hydra.Memory
	vpnWG     *hydra.WGPool
	journalOnce sync.Once
	vpnCancel context.CancelFunc
)

// StartTunnel запускает Гидру на TUN-интерфейсе, который создал Android (tunFd).
// Пустая строка — успех, иначе текст ошибки.
func StartTunnel(dir string, tunFd int) string {
	vpnMu.Lock()
	defer vpnMu.Unlock()
	// Патч 47: Android отдаёт дескриптор TUN через detachFd() — теперь им владеет Go. Если ядро не стартовало
	// (нет аккаунта, «уже запущено», нет IPv4…), дескриптор нужно закрыть, иначе каждая ошибка старта оставляла утёкший fd.
	fdTaken := false
	defer func() {
		if !fdTaken && tunFd > 0 {
			syscall.Close(tunFd)
		}
	}()
	journalOnce.Do(func() {
		hydra.SetJournalFile(filepath.Join(dir, "journal.log"))
		hydra.SetIncidentFile(filepath.Join(dir, "incidents.log"))
	})
	if vpnEngine != nil {
		return "уже запущено"
	}
	macc, _ := hydra.LoadAccount(accountPath(dir))
	wacc, _ := hydra.LoadAccount(wgPath(dir))
	wacc2, _ := hydra.LoadAccount(wg2Path(dir))
	// Патч 39: слот пула — свой аккаунт и «вкус» стратегий (если слота нет или файл пропал — обычный режим)
	var sacc *hydra.Account
	slotName, slotSpec := currentSlot()
	if slotName != "" && slotIDRe.MatchString(slotName) {
		sacc, _ = hydra.LoadAccount(slotPath(dir, slotName))
		if sacc != nil {
			if sacc.Kind == "wg" {
				wacc, wacc2 = sacc, nil
			} else {
				macc = sacc
			}
		} else {
			hydra.Logf("слот %s: аккаунт не найден, работаю в обычном режиме", slotName)
			slotSpec = ""
		}
	} else {
		slotSpec = ""
	}
	if macc == nil && wacc == nil {
		return "нет аккаунта WARP"
	}
	runners := map[string]hydra.Runner{}
	var strategies []hydra.Strategy
	if macc != nil {
		r, err := hydra.NewMasqueRunner(macc)
		if err != nil {
			return err.Error()
		}
		runners["masque"] = r
	}
	var wgp *hydra.WGPool
	if wacc != nil {
		accs := []*hydra.Account{wacc}
		if wacc2 != nil && wacc2.Kind == "wg" {
			accs = append(accs, wacc2) // второй ключ: резерв WireGuard не мешает основной сессии
		}
		wgp = hydra.NewWGPool(accs...)
		r, err := hydra.NewWGPoolRunner(wgp)
		if err != nil {
			return err.Error()
		}
		runners["wg"] = r
	}
	vpnWG = wgp
	var mS, wS []hydra.Strategy
	if macc != nil {
		mS = hydra.MasqueStrategies(macc)
		sni, cep := currentCustom()
		if cep != "" {
			mS = append(hydra.CustomEndpointStrategies(cep), mS...) // свой адрес — первым
		}
		if sni != "" {
			// свой SNI добавляется как дополнительные стратегии (первыми), а не подменяет все: так
			// остальное многообразие параметров, которым Гидра учится, не пропадает
			n := 8
			if n > len(mS) {
				n = len(mS)
			}
			var extra []hydra.Strategy
			for _, s0 := range mS[:n] {
				q := map[string]string{}
				for k, v := range s0.Params {
					q[k] = v
				}
				q["sni"] = sni
				extra = append(extra, hydra.Strategy{ID: s0.ID + "@" + sni, Transport: s0.Transport, Params: q})
			}
			mS = append(extra, mS...)
		}
	}
	if wacc != nil {
		wS = hydra.WGStrategies(wacc)
	}
	onlyMasque := currentProtocol() == "masque" && len(mS) > 0
	if currentProtocol() == "masque" && len(mS) == 0 {
		hydra.Logf("⚠ выбран MASQUE, но аккаунта MASQUE нет — работаю по WireGuard (зарегистрируй MASQUE в «Аккаунте»)")
	}
	onlyWG := currentProtocol() == "wg" && len(wS) > 0
	allow := func(s hydra.Strategy) bool {
		return !(onlyMasque && s.Transport != "masque") && !(onlyWG && s.Transport != "wg") && (slotMatch(slotSpec, s.ID) || hydra.SlotRelaxLevel() >= 1)
	}
	switch currentProtocol() {
	case "masque":
		if len(mS) > 0 {
			wS = nil
		}
	case "wg":
		if len(wS) > 0 {
			mS = nil
		}
	}
	strategies = hydra.Interleave(mS, wS, 3)
	var extraStrategies []hydra.Strategy // патч 49: запас слота
	if slotSpec != "" {
		var only []hydra.Strategy
		for _, st := range strategies {
			if slotMatch(slotSpec, st.ID) {
				only = append(only, st)
			}
		}
		if len(only) > 0 {
			var rest []hydra.Strategy
			for _, st := range strategies {
				if !slotMatch(slotSpec, st.ID) {
					rest = append(rest, st)
				}
			}
			extraStrategies = rest
			strategies = only
			hydra.Logf("слот %s (%s): стратегий %d", slotName, slotSpec, len(only))
		} else {
			hydra.Logf("слот %s: под «%s» нет стратегий — беру все", slotName, slotSpec)
			slotSpec = ""
		}
	}
	runner := func(ctx context.Context, d hydra.PacketDevice, s hydra.Strategy) error {
		r := runners[s.Transport]
		if r == nil {
			return fmt.Errorf("нет транспорта %q", s.Transport)
		}
		return r(ctx, d, s)
	}
	hydra.SetSlotLocked(slotSpec != "")
	hydra.SetSlotRelax(0)
	hydra.ResetAppFlows() // патч 46: таблица потоков — на текущую сессию
	acc := primaryAccount(dir)
	if acc != nil {
		hydra.SetTunAddr(stripMask(acc.AddrV4)) // патч 118: этот же адрес VpnService даёт TUN
	}
	if sacc != nil {
		acc = sacc
	}
	ip := net.ParseIP(strings.Split(acc.AddrV4, "/")[0])
	if ip == nil {
		return "в аккаунте нет IPv4-адреса"
	}
	mem, _ := hydra.LoadMemory(filepath.Join(dir, "memory.json"))
	vpnMem = mem
	if mem != nil {
		mem.SetBandit(true)
	}
	// общая база подсказок (priors.json), если приложение её скачало
	if b, err := os.ReadFile(filepath.Join(dir, "priors.json")); err == nil {
		_ = hydra.SetRemotePriors(b)
	}

	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = strategies
	cfg.Runner = runner
	cfg.Policy = currentPolicy()
	cfg.Mem = mem
	cfg.NetKey = currentNetKey
	cfg.Probation = sacc != nil // патч 73
	cfg.NetChanged = netEvents
	cfg.SoftFallback = currentFallback()
	cfg.DropV6 = stripMask(acc.AddrV6) == "" || !currentIPv6()
	cfg.Rotate = currentRotate()
	cfg.ServiceGate = currentGate()
	cfg.YouTubeGate = currentYTGate()
	cfg.UpTimeout = time.Duration(currentUpTimeout()) * time.Millisecond
	cfg.NetAlive = realNetAlive
	cfg.Allow = allow
	cfg.ExtraStrategies = extraStrategies
	cfg.NetState = realNetState
	cfg.WLScan = realWLScan
	cfg.CanRun = func(s hydra.Strategy) bool { return wgp.CanRun(s) } // wgp может быть nil: метод это учитывает
	cfg.Parallel = currentParallel()

	fdTaken = true
	// Патч 99: при включённом TG-туннеле между TUN и движками стоит «развилка» (tgsplit.go)
	var tunRW io.ReadWriteCloser = os.NewFile(uintptr(tunFd), "tun")
	var split *tgSplit
	if on, _ := currentTGTunnel(); on {
		split = newTGSplit(tunRW)
		tunRW = split.main
	}
	ctx, cancel := context.WithCancel(context.Background())
	e := hydra.NewEngine(tunRW, cfg)
	vpnEngine, vpnCancel = e, cancel
	go func() {
		defer func() {
			if r := recover(); r != nil { // паника движка не должна ронять приложение: служба поднимет его заново
				hydra.Logf("💥 паника движка: %v", r)
			}
			mem.Save()
			if split != nil {
				stopTGTunnelFor(split)
			}
			vpnMu.Lock()
			if vpnEngine == e {
				vpnEngine, vpnCancel = nil, nil
			}
			vpnMu.Unlock()
		}()
		e.Run(ctx)
	}()
	if split != nil {
		startTGTunnel(dir, split, e, cfg.ServiceGate, mem)
	}
	return ""
}

// StopTunnel останавливает Гидру и закрывает TUN.
func StopTunnel() {
	vpnMu.Lock()
	c, e := vpnCancel, vpnEngine
	vpnMu.Unlock()
	if c != nil {
		c()
	}
	if e != nil {
		e.Close()
	}
	stopTGTunnel()
}

// EngineStatus: "состояние|стратегия|дата-центр|задержка_мс|сообщение".
// Состояния: off, connecting, up, reconnecting, failed.
func EngineStatus() string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return "off||||"
	}
	st := e.Status()
	rx, tx := e.Traffic()
	return fmt.Sprintf("%s|%s|%s|%d|%s|%d|%d|%s", st.State, st.Strategy, st.Colo,
		st.RTT.Milliseconds(), strings.ReplaceAll(st.Message, "|", "/"), rx, tx, st.Code)
}

// Diagnostics — сводка движка и памяти стратегий для отчёта.
func Diagnostics() string {
	out := ""
	polMu.Lock()
	nk := netKey
	polMu.Unlock()
	if e := vpnEngine; e != nil {
		out += e.Stats()
		out += e.PoolSummary(nk)
		out += vpnWG.Info()
		out += tgTunnelDiag()
		out += hydra.FlightLog(45)
		out += vpnMem.Reasons(nk)
	} else {
		out += "движок не запущен\n"
	}
	out += netStateInfo()
	if m := vpnMem; m != nil {
		out += m.Summary(nk, 15)
		out += m.FlowInfo(nk)
		out += "вердикт по сети: " + m.Verdict(nk) + "\n"
		out += "🧠 что Гидра знает об этой сети (" + nk + "): какие сервисы доходят через какие стратегии\n" + m.ServiceMatrix(nk)
		if e := vpnEngine; e != nil {
			if bl := e.BadColoList(nk); len(bl) > 0 {
				out += "  плохие дата-центры (Telegram не доходит): " + strings.Join(bl, ", ") + "\n"
			}
		}
	}
	return out
}

// TestFailover имитирует отказ основного туннеля, чтобы проверить переход на горячий резерв.
// BlackholeCount — сколько раз сработал детектор «соединения открываются, данные не идут».
// TrapCount и TrapSummary — ловушки (патч 127).
func TrapCount() int64   { return hydra.TrapCount() }
func TrapSummary() string { return hydra.TrapSummary() }
func TrapNote(msg string) { hydra.TrapNote(msg) }
func SetBlockList(text string) int { return hydra.SetBlockList(text) }
func AINames() string          { return hydra.AINames() }
func AdReport() string         { return hydra.AdReport() }
func AdWatch(v bool)           { hydra.AdWatch(v) }
func DeadVoiceIPs() string     { return hydra.DeadVoiceIPs() }
func SetIdle(v bool)      { hydra.SetIdle(v) }
func SetTrapHeal(v bool)  { hydra.SetTrapHeal(v) }

func BlackholeCount() int64 { return hydra.BlackholeCount() }

func TestFailover() {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e != nil {
		e.TestFailover()
	}
}

// SkipCurrent: ручная смена стратегии (кнопка на главном экране). Возвращает ID отодвинутой стратегии или "".
func SkipCurrent() string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return ""
	}
	return e.SkipCurrent()
}

// MarkActiveBad: служба сообщает, что приложения не получают ответов через текущую стратегию (патч 45).
func MarkActiveBad(reason string) {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e != nil {
		e.MarkActiveBad(reason)
	}
}

// IncidentSnapshot — снимок ядра для записи в момент сбоя.
func IncidentSnapshot() string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return "ядро не запущено"
	}
	return e.Snapshot()
}

// RelayCheck — патч 85: «ok …» / «busy» / «down» / «fail: …». TLS-проба до ip с SNI через туннель.
func RelayCheck(ip, sni string) string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return "down"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 32*time.Second) // патч 86: 25 с очереди + 4 с проба
	defer cancel()
	rtt, _, err := e.RelayProbe(ctx, ip, sni)
	if err != nil {
		switch err.Error() {
		case "занято":
			return "busy"
		case "туннель не подключён":
			return "down"
		}
		return "fail: " + err.Error()
	}
	return "ok " + rtt.String()
}

// ServiceCheck проверяет через действующий туннель доступность Telegram и других сервисов.
// TunnelPost — POST через туннель (патч 128). Возвращает код ответа или текст ошибки.
func TunnelPost(ip, host, path, body string) string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return "туннель не поднят"
	}
	code, err := e.TunnelPost(ip, host, path, []byte(body))
	if err != nil {
		return err.Error()
	}
	return strconv.Itoa(code)
}

func ServiceCheck() string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return "Гидра не запущена\n"
	}
	res := e.ServiceCheck(context.Background())
	res = tgMergeCheck(res) // патч 99: Telegram — по TG-туннелю, если он принят
	if strings.Contains(res, "✘") {
		hydra.Logf("🔎 проверка сервисов через туннель:\n%s", res)
	} else { // всё доступно: одна строка вместо 14, чтобы журнал не забивался и хватало на часы
		lines := strings.Split(strings.TrimSpace(res), "\n")
		hydra.Logf("🔎 сервисы через туннель: %s", lines[len(lines)-1])
	}
	return res
}

// GetJournalFull возвращает журнал из файла (с прошлыми запусками); если файла нет — из памяти.
func GetJournalFull(n int) string {
	if s := hydra.JournalFileTail(n); s != "" {
		return s
	}
	return hydra.JournalText(n)
}


// SpeedTest — оценка качества через поднятый туннель.
func SpeedTest() string {
	vpnMu.Lock()
	e := vpnEngine
	vpnMu.Unlock()
	if e == nil {
		return "туннель не подключён"
	}
	ctx, cancel := context.WithTimeout(context.Background(), 12*time.Second)
	defer cancel()
	return e.SpeedTest(ctx)
}

// ForgetCurrentNet стирает память Гидры о текущей сети (стратегии, придуманное, дата-центры, «карантин»).
// dir — папка приложения. true — память стёрта.
func ForgetCurrentNet(dir string) bool {
	polMu.Lock()
	nk := netKey
	polMu.Unlock()
	all := nk == "" // ключ сети ещё не известен (служба не запускалась): стираем опыт по всем сетям
	vpnMu.Lock()
	m := vpnMem
	vpnMu.Unlock()
	if m == nil {
		var err error
		m, err = hydra.LoadMemory(filepath.Join(dir, "memory.json"))
		if err != nil || m == nil {
			return false
		}
	}
	if all {
		m.ForgetAll()
	} else {
		m.ForgetNet(nk)
	}
	m.Save()
	return true
}

// NetVerdict — короткий вывод о текущей сети простыми словами (для главного экрана).
func NetVerdict() string {
	polMu.Lock()
	nk := netKey
	polMu.Unlock()
	vpnMu.Lock()
	m := vpnMem
	vpnMu.Unlock()
	if m == nil || nk == "" {
		return ""
	}
	return m.Verdict(nk)
}
