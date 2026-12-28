package hydra

import (
	"context"
	"errors"
	"fmt"
	"strings"
	"sync/atomic"
	"time"
)

// Параллельный режим: несколько стратегий поднимаются одновременно (со сдвигом), побеждает
// первая рабочая, вторая рабочая остаётся горячим резервом. При сбое основного туннеля трафик
// мгновенно переходит на резерв, без нового подключения. Пока всё хорошо, свободный слот резерва
// используется для проверки других стратегий: так Гидра учится прямо во время работы.

const (
	raceStagger  = 700 * time.Millisecond // пауза перед запуском следующей стратегии в гонке
	standbyEvery = 20 * time.Second       // резерв нужен, но не дёргаем чемпиона каждые 12с
	standbyRetry = 10 * time.Minute       // не пробовать одну и ту же стратегию в резерве чаще
)

// attempt — одна запущенная стратегия.
type attempt struct {
	s      Strategy
	dev    *attemptDev
	ctx    context.Context
	cancel context.CancelFunc
	errc   chan error
	start  time.Time
	colo   string
	rtt    time.Duration
	tester bool // короткая фоновая проверка, а не резерв
}

type verdict struct {
	a  *attempt
	ok bool
	o  outcome
}

func (e *Engine) startAttempt(ctx context.Context, s Strategy, active bool) *attempt {
	actx, cancel := context.WithCancel(ctx)
	a := &attempt{
		s:      s,
		dev:    newAttemptDev(e, actx.Done(), active),
		ctx:    actx,
		cancel: cancel,
		errc:   make(chan error, 1),
		start:  time.Now(),
	}
	Logf("▶ стратегия %s", s.ID)
	Logf("   %s", describeStrategy(s))
	go func() {
		defer recoverLog()
		defer func() {
			if r := recover(); r != nil { // сбой клиента туннеля не должен ронять приложение
				Logf("💥 паника в клиенте туннеля %s: %v", s.ID, r)
				a.errc <- fmt.Errorf("паника: %v", r)
			}
		}()
		a.errc <- e.cfg.Runner(actx, a.dev, s)
	}()
	return a
}

// verify ждёт, пока попытка поднимется, и проверяет её: ответ туннеля, дата-центр, реальный TCP.
func (e *Engine) verify(nk string, a *attempt) (bool, outcome) {
	s := a.s
	e.noteTry(s.ID)
	timeout := e.cfg.UpTimeout
	if e.cfg.Mem.Worked(nk, s.ID) {
		timeout = timeout * 5 / 3
	} else if e.cfg.Mem.Doomed(nk, s.ID) {
		timeout = timeout * 2 / 3
	}
	if fl := e.slowFloor(nk); timeout < fl { // медленная сеть (Билайн): не режем ожидание до ~1,3 с
		timeout = fl
	}
	up := false
	var colo string
	var rtt time.Duration
	for !up && time.Since(a.start) < timeout {
		select {
		case err := <-a.errc:
			if errors.Is(err, ErrRunnerBusy) {
				return false, outcome{reason: "остановка"} // не провал стратегии: клиент просто был занят
			}
			msg := "туннель не поднялся"
			if err != nil {
				msg = err.Error()
			}
			Logf("   ✘ %s: клиент остановился: %s", s.ID, msg)
			return false, e.fail(nk, s, msg)
		case <-a.ctx.Done():
			return false, outcome{reason: "остановка"}
		default:
		}
		r, c, err := a.dev.probe(a.ctx, 1500*time.Millisecond)
		if err == nil {
			up, colo, rtt = true, c, r
		} else {
			select {
			case <-a.ctx.Done():
				return false, outcome{reason: "остановка"}
			case <-time.After(200 * time.Millisecond):
			}
		}
	}
	if !up {
		sent, recv := int(atomic.LoadInt32(&a.dev.sent)), int(atomic.LoadInt32(&a.dev.recv))
		hint := ""
		switch {
		case recv > 0:
			hint = " — пакеты из туннеля приходят, но проба без ответа: сервер принял туннель, но не пропускает трафик"
		case s.Transport == "wg":
			hint = " — WireGuard: рукопожатие могло пройти, но данные из туннеля не возвращаются"
		case s.Params["h2"] == "1":
			hint = " — из туннеля не пришло ни одного пакета (HTTP/2 к этому адресу)"
		default:
			hint = " — из туннеля не пришло ни одного пакета: похоже, QUIC к этому адресу режется"
		}
		msg := "нет ответа от туннеля за " + itoa(int(timeout.Seconds())) + " с (в туннель ушло пакетов: " + itoa(sent) + ", пришло из туннеля: " + itoa(recv) + ")" + hint
		if x := a.dev.extra(); x != "" {
			msg += " [" + x + "]"
		}
		Logf("   ✘ %s: %s", s.ID, msg)
		o := e.fail(nk, s, msg)
		o.deadEP = sent == 0 && recv == 0
		return false, o
	}
	Logf("   %s: туннель ответил за %d мс, дата-центр Cloudflare: %s", s.ID, rtt.Milliseconds(), colo)
	e.cfg.Mem.NoteColo(nk, s.Params["endpoint"], colo)
	if !e.coloAllowed(nk, colo) {
		Logf("   ✘ %s: дата-центр %s запрещён (настройками или потому, что через него не доходит Telegram)", s.ID, colo)
		e.cfg.Mem.NoteHall(nk, s, colo, rtt, true) // конфиг рабочий, просто дата-центр сейчас не годится
		e.emit("colo_blocked", s.ID, colo)
		return false, outcome{coloBlocked: colo, reason: "дата-центр " + colo + " запрещён"}
	}
	if e.cfg.TCPCheck {
		var terr error
		for i := 0; i < 3; i++ {
			if _, terr = a.dev.tcpProbe(a.ctx, e.cfg.TCPTimeout); terr == nil {
				break
			}
			if a.ctx.Err() != nil {
				return false, outcome{reason: "остановка"}
			}
		}
		if terr != nil {
			msg := "UDP через туннель идёт, а TCP — нет (туннель не пропускает интернет)"
			Logf("   ✘ %s: %s", s.ID, msg)
			return false, e.fail(nk, s, msg)
		}
	}
	e.everUp.Store(true)
	e.cfg.Mem.Record(nk, s.ID, true, time.Since(a.start))
	noteAliveIP(hostOnly(s.Params["endpoint"]))
	e.cfg.Mem.NoteHall(nk, s, colo, rtt, false)
	e.cfg.Mem.RecordGenes(nk, s, true)
	a.colo, a.rtt = colo, rtt
	return true, outcome{}
}

func itoa(n int) string {
	if n == 0 {
		return "0"
	}
	neg := n < 0
	if neg {
		n = -n
	}
	var b [20]byte
	i := len(b)
	for n > 0 {
		i--
		b[i] = byte('0' + n%10)
		n /= 10
	}
	if neg {
		i--
		b[i] = '-'
	}
	return string(b[i:])
}

// pickStandby выбирает стратегию для резерва: лучшая по памяти того же транспорта, что и основная,
// по возможности с другим адресом; другие транспорты — только если своих кандидатов не осталось.
func (e *Engine) pickStandby(nk string, primary Strategy, blocked map[string]time.Time, tried map[string]time.Time) (Strategy, bool) {
	pep := hostOnly(primary.Params["endpoint"])
	ranked := e.cfg.Mem.Rank(nk, e.allStrategies(nk))
	pass := func(sameTransport bool) (Strategy, bool) {
		var fb Strategy
		haveFB := false
		for _, s := range ranked {
			if s.ID == primary.ID || (s.Transport == primary.Transport) != sameTransport {
				continue
			}
			if t, ok := tried[s.ID]; ok && time.Since(t) < standbyRetry {
				continue
			}
			if e.recentlyTried(s.ID, standbyRetry) || (e.cfg.CanRun != nil && !e.cfg.CanRun(s)) || e.knownBlocked(nk, s) {
				continue
			}
			ep := s.Params["endpoint"]
			if until, ok := blockedFor(blocked, hostOnly(ep)); ep != "" && ok && time.Now().Before(until) {
				continue
			}
			if e.cfg.Mem.Doomed(nk, s.ID) || e.cfg.Mem.EndpointDead(nk, s.ID) {
				continue
			}
			if hostOnly(ep) != pep {
				return s, true
			}
			if !haveFB {
				fb, haveFB = s, true
			}
		}
		return fb, haveFB
	}
	if s, ok := pass(true); ok {
		return s, true
	}
	return pass(false)
}

// raceRound — один «раунд» параллельного режима: гонка, затем работа с горячим резервом,
// пока соединение не оборвётся окончательно. Возвращает то же, что собирал бы последовательный перебор.
func (e *Engine) raceRound(ctx context.Context, nk string, cands []Strategy, skip string, blocked map[string]time.Time) (ran, skipped int, lastReason string, sawBlocked, restart bool, newSkip string) {
	newSkip = skip
	n := e.cfg.Parallel
	if n > 4 {
		n = 4
	}
	taken := make([]bool, len(cands))
	res := make(chan verdict, 64)
	live := 0
	var all []*attempt
	defer func() {
		for _, a := range all {
			a.cancel()
		}
	}()

	// remaining — остались ли непробованные кандидаты (даже те, которые пока нельзя запускать)
	remaining := func() bool {
		for _, t := range taken {
			if !t {
				return true
			}
		}
		return false
	}
	nextCand := func() (Strategy, bool) {
		for i, s := range cands {
			if taken[i] {
				continue
			}
			if s.ID == skip {
				taken[i] = true
				continue
			}
			ep := s.Params["endpoint"]
			if until, ok := blockedFor(blocked, hostOnly(ep)); ep != "" && ok && time.Now().Before(until) {
				taken[i] = true
				skipped++
				continue
			}
			if e.knownBlocked(nk, s) {
				taken[i] = true // этот адрес в этой сети попадает в запрещённый дата-центр: не тратим время
				skipped++
				sawBlocked = true
				continue
			}
			if e.cfg.CanRun != nil && !e.cfg.CanRun(s) {
				continue // например, единственный аккаунт WireGuard занят: попробуем позже
			}
			taken[i] = true
			return s, true
		}
		return Strategy{}, false
	}
	launch := func(s Strategy) {
		a := e.startAttempt(ctx, s, false)
		all = append(all, a)
		live++
		ran++
		go func() {
			defer func() {
				if r := recover(); r != nil { // Патч 55: при сбое проверки всё равно отдаём результат, иначе гонка ждёт вечно
					Incident("PANIC", "паника проверки %s: %v", a.s.ID, r)
					res <- verdict{a, false, outcome{reason: "сбой проверки"}}
				}
			}()
			ok, o := e.verify(nk, a)
			res <- verdict{a, ok, o}
		}()
	}
	noteFail := func(v verdict) {
		lastReason = v.o.reason
		if ep := v.a.s.Params["endpoint"]; ep != "" && v.o.deadEP && nk != "probe" && !e.onProbation() {
			noteDeadIP(hostOnly(ep))
		}
		if v.o.coloBlocked != "" {
			sawBlocked = true
			if ep := v.a.s.Params["endpoint"]; ep != "" {
				blocked[hostOnly(ep)] = time.Now().Add(10 * time.Minute)
				blocked[prefix24(hostOnly(ep))] = time.Now().Add(30 * time.Minute)
				Logf("   адрес %s ведёт в запрещённый %s — остальные стратегии с ним пропускаю на 30 минут", ep, v.o.coloBlocked)
			}
		}
		v.a.cancel()
	}

	// ---- гонка ----
	var p *attempt
	exhausted := false
	stagger := time.NewTimer(0)
	defer stagger.Stop()
	e.setStatus(Status{State: "connecting"})
	for p == nil {
		select {
		case <-ctx.Done():
			return
		case <-e.cfg.NetChanged:
			Logf("   ↻ сеть сменилась во время подключения — начинаю заново")
			newSkip = ""
			restart = true
			return
		case <-stagger.C:
			if live < n && !exhausted {
				if s, ok := nextCand(); ok {
					launch(s)
				} else if !remaining() {
					exhausted = true
				}
			}
			if live == 0 && exhausted {
				return
			}
			if !exhausted {
				stagger.Reset(raceStagger)
			}
		case v := <-res:
			live--
			if v.ok {
				p = v.a
				continue
			}
			if v.o.offline {
				e.setStatus(Status{State: "reconnecting", Message: "нет интернета — жду сеть"})
				e.waitOnline(ctx)
				newSkip = ""
				restart = true
				return
			}
			noteFail(v)
			if live == 0 {
				if s, ok := nextCand(); ok {
					launch(s)
				} else if !remaining() {
					return
				}
			}
		}
	}

	// ---- победитель ----
	p.dev.promote()
	e.active.Store(p.dev)
	msg := ""
	if e.soft.Load() {
		msg = "режим «всё равно»: другого дата-центра нет"
		Logf("   ⚠ %s", msg)
	}
	colo := p.colo
	e.setStatus(Status{State: "up", Strategy: p.s.ID, Colo: colo, RTT: p.rtt, Message: msg})
	e.emit("connected", p.s.ID, colo)
	Logf("✔ подключено за %.1f с: %s, дата-центр %s, пинг %d мс", time.Since(p.start).Seconds(), p.s.ID, colo, p.rtt.Milliseconds())
	e.noteConnect()
	e.noteConnectTime(time.Since(p.start))
	e.ensurePool(nk)

	var sb *attempt
	tried := map[string]time.Time{}
	bad, sbBad, ticks, tcpBad := 0, 0, 0, 0
	idleTicks := 0
	var idleSeen int64
	nextSb := time.Now().Add(8 * time.Second) // сначала стабилизируем основной, потом резерв
	lastLearn := time.Time{}
	lastBeat := time.Now()
	gateCh := make(chan string, 1)
	go e.stallWatch(ctx, p.dev, p.ctx, gateCh) // патч 117: не зависит от переключателей проверок
	if e.cfg.ServiceGate || e.cfg.YouTubeGate {
		go e.serviceGate(ctx, nk, p, gateCh)
	}
	testing := 0
	testedAt := map[string]time.Time{}
	lastTest := time.Now().Add(-time.Hour)
	lastGen := time.Time{}
	lastPrune := time.Now()
	launchTester := func(s Strategy) {
		a := e.startAttempt(ctx, s, false)
		a.tester = true
		all = append(all, a)
		testing++
		go func() {
			defer func() {
				if r := recover(); r != nil { // Патч 55: при сбое проверки всё равно отдаём результат, иначе гонка ждёт вечно
					Incident("PANIC", "паника проверки %s: %v", a.s.ID, r)
					res <- verdict{a, false, outcome{reason: "сбой проверки"}}
				}
			}()
			ok, o := e.verify(nk, a)
			res <- verdict{a, ok, o}
		}()
	}

	planned := false // идёт плановая ротация, а не реакция на обрыв
	sbShort := 0     // сколько резервов подряд умерло, не прожив и 90 с (в этой сети резерв не держится)
	lastRotate := time.Now()
	// мгновенный переход на резерв; false — резерва нет
	failover := func(reason string) bool {
		if sb == nil {
			return false
		}
		old := p
		if !planned && !strings.HasPrefix(reason, "дата-центр") {
			e.cfg.Mem.RecordFlowLife(nk, time.Since(old.start)) // поток умер: запоминаем, сколько он прожил
		}
		old.dev.demote()
		old.cancel()
		p = sb
		sb = nil
		sbBad, bad = 0, 0
		p.dev.promote()
		e.active.Store(p.dev)
		colo = p.colo
		e.setStatus(Status{State: "up", Strategy: p.s.ID, Colo: colo, RTT: p.rtt, Message: msg})
		e.emit("connected", p.s.ID, colo)
		gateCh = make(chan string, 1) // Патч 55: вердикт проверки старого основного не должен убить новый
		go e.stallWatch(ctx, p.dev, p.ctx, gateCh) // патч 117: не зависит от переключателей проверок
		if e.cfg.ServiceGate || e.cfg.YouTubeGate {
			go e.serviceGate(ctx, nk, p, gateCh)
		}
		Logf("⚡ резерв принял нагрузку без разрыва: %s → %s (%s)", old.s.ID, p.s.ID, reason)
		Incident("FAILOVER", "%s → %s (%s)", old.s.ID, p.s.ID, reason)
		if planned {
			e.mu.Lock()
			e.nRotate++
			e.mu.Unlock()
		} else {
			e.noteLoss(reason, true)
		}
		nextSb = time.Now().Add(2 * time.Second)
		return true
	}
	lose := func(reason string) {
		if !strings.HasPrefix(reason, "дата-центр") {
			e.cfg.Mem.RecordFlowLife(nk, time.Since(p.start))
		}
		e.noteLoss(reason, false)
		e.setStatus(Status{State: "reconnecting", Message: reason})
		newSkip = p.s.ID
		restart = true
	}

	type sbRes struct {
		a   *attempt
		err error
	}
	sbCh := make(chan sbRes, 1)
	sbProbing := false

	// ---- работа ----
	tk := time.NewTicker(e.cfg.ProbeEvery)
	defer tk.Stop()
	for {
		select {
		case <-ctx.Done():
			return
		case <-e.cfg.NetChanged:
			Logf("↻ сеть сменилась — переподключаюсь")
			newSkip = ""
			restart = true
			return
		case why := <-gateCh:
			Logf("🚫 %s", why)
			stall := strings.Contains(why, "переподключаюсь") // застой и чёрная дыра — не вина дата-центра
			if !stall {
				e.noteBadColo(nk, p.colo)
			}
			if sb != nil && (stall || sb.colo != p.colo) && failover(why) {
				continue
			}
			lose(why)
			return
		case <-e.testFail:
			Logf("🧪 тест: имитирую отказ основного туннеля %s", p.s.ID)
			if sb == nil {
				Logf("🧪 резерва сейчас нет — переключаться некуда (резерв поднимается в течение минуты после подключения)")
				continue
			}
			t0 := time.Now()
			if failover("тест переключения") {
				Logf("🧪 переключение выполнено за %d мс", time.Since(t0).Milliseconds())
			}
		case v := <-res:
			if v.a.tester {
				testing--
				v.a.cancel()
				if v.ok {
					Logf("🔬 %s: работает (дата-центр %s, %d мс)", v.a.s.ID, v.a.colo, v.a.rtt.Milliseconds())
				} else if v.o.reason != "остановка" {
					Logf("🔬 %s: не работает — %s", v.a.s.ID, v.o.reason)
					if v.o.coloBlocked != "" {
						noteFail(v)
					}
				}
				Logf("🔬 %s", strings.TrimSpace(e.PoolSummary(nk)))
				continue
			}
			live--
			if v.ok {
				if sb == nil {
					sb = v.a
					sbBad = 0
					Logf("🛡 резерв готов: %s, дата-центр %s", sb.s.ID, sb.colo)
				} else {
					v.a.cancel()
				}
			} else {
				noteFail(v)
			}
		case err := <-p.errc:
			reason := "туннель закрылся"
			if err != nil {
				reason = err.Error()
			}
			Logf("✘ %s", reason)
			e.blame(nk, p.s.ID)
			if failover(reason) {
				continue
			}
			lose(reason)
			return
		case sr := <-sbCh:
			sbProbing = false
			if sb == nil || sr.a != sb {
				continue
			}
			perr := sr.err
			if perr != nil {
				sbBad++
				Logf("   резерв %s не ответил на пробу (%d из %d)", sb.s.ID, sbBad, e.cfg.BadProbes)
				if sbBad >= e.cfg.BadProbes {
					Logf("   резерв %s не отвечает — убираю", sb.s.ID)
					if time.Since(sb.start) < 90*time.Second {
						sbShort++
					} else {
						sbShort = 0
					}
					if d := sbBackoff(sbShort); d > 0 {
						nextSb = time.Now().Add(d)
						if sbShort == 3 || sbShort == 6 || sbShort == 10 {
							Logf("🛡 резервы в этой сети умирают за ~30 с (подряд %d) — пробую реже, следующий через %s", sbShort, d.Round(time.Second))
						}
					}
					sb.cancel()
					sb = nil
					sbBad = 0
				}
			} else {
				sbBad = 0
			}
		case <-tk.C:
			if e.cfg.NetKey() != nk {
				Logf("↻ сеть сменилась (%s → %s) — переподключаюсь", nk, e.cfg.NetKey())
				atomic.StoreInt64(&v6DeadAt, 0) // в новой сети IPv6 может быть
				newSkip = ""
				restart = true
				return
			}
			irx, itx := e.Traffic()
			if idleSkip(&idleTicks, bad > 0 || idleTraffic(int64(irx+itx), &idleSeen)) {
				continue
			}
			ticks++
			r, c, err := p.dev.probe(p.ctx, e.cfg.ProbeEvery)
			e.noteProbe(err == nil)
			if err != nil && p.ctx.Err() == nil {
				// единичная потеря UDP — ещё не отказ: сразу повторяем пробу
				r, c, err = p.dev.probe(p.ctx, 1500*time.Millisecond)
				e.noteProbe(err == nil)
			}
			if err == nil && e.cfg.TCPCheck && ticks%5 == 0 {
				// одна неудачная TCP-проба при живой UDP-пробе — не отказ; считаем только две подряд
				if _, terr := p.dev.tcpProbe(p.ctx, e.cfg.TCPTimeout); terr != nil {
					tcpBad++
					if tcpBad >= 2 {
						err = terr
					}
				} else {
					tcpBad = 0
				}
			}
			limit := e.cfg.BadProbes
			if sb != nil && limit > 2 {
				limit = 2 // резерв готов — переходим на него быстрее
			}
			sentN := atomic.LoadInt32(&p.dev.sent)
			recvN := atomic.LoadInt32(&p.dev.recv)
			rx, tx := e.Traffic()
			// если приложения уже гоняют трафик — не убиваем сессию с одной пробы
			if rx+tx > 32*1024 && limit < 3 {
				limit = 3
			}
			// рукопожатие было, данных нет и трафика приложений нет — быстрее
			if err != nil && sentN >= 2 && recvN == 0 && rx+tx < 2048 && limit > 1 {
				limit = 1
			}
			// Патч 25: «тихая смерть» — UDP-пробы сыпятся, а приложений почти нет трафика:
			// не ждём полного лимита, переходим на резерв раньше (меньше «up, а пусто»).
			if err != nil && rx+tx < 8192 && bad >= 1 && limit > 2 {
				limit = 2
			}
			if err != nil {
				bad++
				Logf("   проба без ответа (%d из %d, в туннель ушло %d пакетов, пришло %d): %v", bad, limit,
					sentN, recvN, err)
				if bad >= limit {
					if e.blame(nk, p.s.ID) {
						noteDeath(nk, p.s.ID)
					}
					e.emit("degraded", p.s.ID, "туннель перестал отвечать")
					Logf("✘ туннель перестал отвечать")
					if failover("туннель перестал отвечать") {
						continue
					}
					lose("туннель перестал отвечать")
					return
				}
			} else {
				bad = 0
				if c != colo {
					Logf("   дата-центр сменился: %s → %s", colo, c)
					colo = c
					if !e.coloAllowed(nk, c) {
						e.cfg.Mem.Record(nk, p.s.ID, false, 0)
						e.emit("colo_blocked", p.s.ID, c)
						Logf("✘ дата-центр %s запрещён", c)
						sawBlocked = true
						if ep := p.s.Params["endpoint"]; ep != "" {
							blocked[hostOnly(ep)] = time.Now().Add(10 * time.Minute)
				blocked[prefix24(hostOnly(ep))] = time.Now().Add(30 * time.Minute)
						}
						if failover("дата-центр " + c + " запрещён") {
							continue
						}
						lose("дата-центр " + c + " запрещён")
						return
					}
				}
				e.setStatus(Status{State: "up", Strategy: p.s.ID, Colo: colo, RTT: r, Message: msg})
			}

			// здоровье резерва
			if sb != nil {
				select {
				case serr := <-sb.errc:
					Logf("   резерв %s остановился: %v", sb.s.ID, serr)
					sb.cancel()
					sb = nil
				default:
				}
			}
			if sb != nil && !sbProbing { // Патч 55: проба резерва — в фоне, основной цикл не слепнет на 6 с
				sbProbing = true
				go func(a *attempt) {
					defer func() {
						if r := recover(); r != nil {
							sbCh <- sbRes{a, fmt.Errorf("паника пробы резерва: %v", r)}
						}
					}()
					_, _, perr := a.dev.probe(a.ctx, 3*time.Second)
					if perr != nil && a.ctx.Err() == nil {
						_, _, perr = a.dev.probe(a.ctx, 3*time.Second) // на мобильной сети пробы к резерву бывают медленными
					}
					sbCh <- sbRes{a, perr}
				}(sb)
			}
			// плановая ротация: только если путь уже долго жив и резерв свежий.
			// Патч 24: минимум 10 мин жизни основного, не чаще раза в 5 мин —
			// короткие флапы больше не тянут медиану вниз и не провоцируют ротацию «каждые 20 с».
			// Патч 85: ротация только на резерв того же транспорта (07:08 wg → h3: у МТС падали YouTube-медиа и WhatsApp)
			if e.cfg.Rotate && sb != nil && sbBad == 0 && bad == 0 && e.cfg.Mem != nil && p.s.Transport == sb.s.Transport {
				ttl := e.cfg.Mem.FlowTTLRotate(nk) // уже ≥ 10 мин
				lim := ttl * 7 / 10
				if lim < 10*time.Minute {
					lim = 10 * time.Minute
				}
				if time.Since(p.start) > lim && time.Since(sb.start) < lim && time.Since(lastRotate) > 5*time.Minute {
					lastRotate = time.Now()
					planned = true
					ok := failover("плановая ротация: лимит ~" + lim.Round(time.Second).String() + " (медиана сети " + e.cfg.Mem.FlowTTL(nk).Round(time.Second).String() + ")")
					planned = false
					if ok {
						continue
					}
				}
			}
			if time.Since(lastBeat) > 10*time.Minute {
				lastBeat = time.Now()
				sbName := "нет"
				if sb != nil {
					sbName = sb.s.ID
				}
				total, lost := e.probeStats()
				Logf("💓 в порядке: основной %s, дата-центр %s, пинг %d мс, резерв: %s, проб потеряно %d из %d",
					p.s.ID, colo, r.Milliseconds(), sbName, lost, total)
				Logf("💓 %s", strings.TrimSpace(e.PoolSummary(nk)))
				Logf("💓 %s", strings.TrimSpace(e.cfg.Mem.FlowInfo(nk)))
			}
			if time.Since(lastPrune) > 10*time.Minute {
				lastPrune = time.Now()
				if n := e.cfg.Mem.Prune(nk); n > 0 {
					Logf("🧹 убрал %d придуманных способов, которые не работают", n)
				}
			}
			// обслуживание пула: фоновая проверка запасных стратегий и пополнение нехватки
			if testing == 0 && bad == 0 && time.Since(p.start) > 20*time.Second {
				every := testSlow
				if e.hasDeficit(nk) {
					every = testFast
				}
				if time.Since(lastTest) >= every {
					excl := map[string]bool{p.s.ID: true}
					if sb != nil {
						excl[sb.s.ID] = true
					}
					if s, why, ok := e.pickTest(nk, excl, blocked, testedAt); ok {
						lastTest = time.Now()
						testedAt[s.ID] = lastTest
						Logf("🔬 проверяю запасную стратегию (%s): %s", why, s.ID)
						launchTester(s)
					} else if time.Since(lastGen) > 5*time.Minute {
						lastGen = time.Now()
						h, u, _ := e.poolCounts(nk)
						present := e.familyPresent(nk)
						for _, f := range poolFams {
							if present[f] && h[f] < poolTargets[f] && u[f] == 0 {
								e.grow(nk)
								break
							}
						}
					}
				}
			}
			// новый резерв или проверка другой стратегии «на лету»
			if sb == nil && live == 0 && time.Now().After(nextSb) {
				nextSb = time.Now().Add(standbyEvery)
				if s, ok := e.pickStandby(nk, p.s, blocked, tried); ok {
					tried[s.ID] = time.Now()
					Logf("🛡 готовлю резерв: %s", s.ID)
					launch(s)
				} else if time.Since(lastLearn) > 10*time.Minute {
					lastLearn = time.Now()
					e.learn(nk)
				}
			}
		}
	}
}
