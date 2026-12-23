//go:build usque

package mobile

import (
	"context"
	"fmt"
	"strings"
	"sync"
	"time"

	hydra "hydra/core"
)

// Патч 116: арбитр пути Telegram.
//
// Раньше было так: пока TG-туннель принят, Telegram идёт только через него, а если он выбывает, только через основной.
// Каждый из двух путей проверялся сам по себе, и один другого не лечил. Отчёты 21–22.12 показывают, что надёжного пути
// «навсегда» нет: через HEL Telegram то работает (утром 22.12 у всех десяти новых слотов), то молчит; HKG и FRA то
// отвечают, то нет; 22.12 в 12:30 после выключения особого подключения Telegram шёл через основной туннель (HEL, h3),
// а «карта» ещё показывала поиск TG-туннеля.
//
// Арбитр держит оба пути под наблюдением:
//   * TG-туннель проходит проверку — ничего не меняется;
//   * TG-туннель не проходит, а основной проходит — Telegram переводится на основной;
//   * Telegram на основном: проба раз в минуту, при провале возврат в TG-туннель и 10 минут недоверия основному;
//   * молчат оба — только запись в журнал, основной туннель не переключается.

const (
	arbTick         = 15 * time.Second
	arbProbeToTG    = 3 * time.Minute  // период проб основного, пока Telegram идёт через TG-туннель
	arbProbeViaMain = time.Minute      // период проб основного, пока Telegram идёт через него
	arbCooldown     = 10 * time.Minute // сколько основному не верим после провала
	arbEscalateAt   = 2 * time.Minute  // сколько оба пути должны молчать, чтобы вмешаться в основной туннель
)

type tgArb struct {
	mu          sync.Mutex
	viaMain     bool      // Telegram идёт через основной туннель по решению арбитра (TG-туннель в запасе)
	okStreak    int       // подряд успешных проб основного
	lastProbe   time.Time // когда пробовали основной
	lastMainOK  bool
	lastMainAt  time.Time // последняя проба основного (в том числе плановая проверка сервисов)
	cooldownEnd time.Time
	downSince   time.Time // с какого момента нет ни одного рабочего пути
	escalated   bool
	events      int
}

var arb tgArb

func init() { go arbLoop() }

func tgCheckBusy(res string) bool {
	return strings.Contains(res, "проверять нечего") || strings.Contains(res, "уже выполняется") ||
		strings.Contains(res, "очередь проб переполнена") || strings.Contains(res, "проверка прервана")
}

// arbNoteMain запоминает результат проверки Telegram через основной туннель (плановая проверка сервисов тоже сюда попадает).
func arbNoteMain(res string) {
	if tgCheckBusy(res) {
		return
	}
	_, tg := parseChecks(res)
	arb.mu.Lock()
	arb.lastMainOK, arb.lastMainAt = tg, time.Now()
	arb.mu.Unlock()
}

// arbViaMain: Telegram сейчас идёт через основной туннель по решению арбитра.
func arbViaMain() bool {
	arb.mu.Lock()
	defer arb.mu.Unlock()
	return arb.viaMain
}

func arbReset() {
	arb.mu.Lock()
	arb.viaMain, arb.okStreak, arb.escalated = false, 0, false
	arb.downSince = time.Time{}
	arb.mu.Unlock()
}

// arbProbeMain: настоящая проверка Telegram через основной туннель. valid=false — проверка сейчас невозможна.
func arbProbeMain(main *hydra.Engine) (ok, valid bool) {
	if main == nil || main.Status().State != "up" {
		return false, false
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	res := main.ServiceCheck(ctx)
	if tgCheckBusy(res) {
		return false, false
	}
	_, tg := parseChecks(res)
	arb.mu.Lock()
	arb.lastMainOK, arb.lastMainAt, arb.lastProbe = tg, time.Now(), time.Now()
	arb.mu.Unlock()
	return tg, true
}

func arbLoop() {
	defer func() { _ = recover() }()
	for {
		time.Sleep(arbTick)
		func() {
			defer func() {
				if r := recover(); r != nil {
					tgLog("💥 паника арбитра Telegram: %v", r)
				}
			}()
			arbTickOnce()
		}()
	}
}

func arbTickOnce() {
	tgMu.Lock()
	m := tgCur
	tgMu.Unlock()
	if m == nil {
		arbReset()
		return
	}
	m.mu.Lock()
	up, e, parked, lastOK := m.up, m.eng, m.parked, m.lastOK
	m.mu.Unlock()
	main, sp := m.mainEng(), m.sp()
	if parked || main == nil || sp == nil || m.ctx.Err() != nil {
		return
	}
	now := time.Now()

	if !up || e == nil {
		arbNoTunnel(m, main, now)
		return
	}

	// TG-туннель принят: оба пути доступны
	arb.mu.Lock()
	if arb.escalated {
		arb.escalated = false
		arb.mu.Unlock()
		main.SetServiceGate(false) // TG-туннель снова есть — основной за Telegram не отвечает
		arb.mu.Lock()
	}
	arb.downSince = time.Time{}
	routeTG := sp.route.Load()
	if routeTG && arb.viaMain { // TG-туннель заменили или возобновили, и он снова ведёт Telegram
		arb.viaMain = false
		hydra.SetTGSvcIgnore(true)
	}
	viaMain, cool := arb.viaMain, now.Before(arb.cooldownEnd)
	sinceProbe := now.Sub(arb.lastProbe)
	arb.mu.Unlock()

	if routeTG {
		if cool || sinceProbe < arbProbeToTG {
			return
		}
		// Пока TG-туннель здоров, Telegram не трогаем: каждый перевод рвёт его соединения.
		if (!lastOK.IsZero() && time.Since(lastOK) < arbProbeToTG) || m.verify(e) {
			arb.mu.Lock()
			arb.lastProbe, arb.okStreak = time.Now(), 0
			arb.mu.Unlock()
			return
		}
		ok, valid := arbProbeMain(main)
		if !valid || !ok {
			return
		}
		sp.route.Store(false)
		hydra.SetTGSvcIgnore(false) // основной за Telegram отвечает: его записи о Telegram снова учитываются
		arb.mu.Lock()
		arb.viaMain, arb.okStreak = true, 1
		arb.events++
		arb.mu.Unlock()
		tgLog("🛰 арбитр: TG-туннель не прошёл проверку, а основной прошёл — Telegram идёт через основной, TG-туннель остаётся запасным")
		return
	}

	if !viaMain {
		return // route=false не по решению арбитра (тёплый вход при выключенном VPN и т. п.)
	}
	if sinceProbe < arbProbeViaMain {
		return
	}
	ok, valid := arbProbeMain(main)
	if !valid {
		return
	}
	if ok {
		return
	}
	// основной перестал пропускать Telegram: возвращаем его в TG-туннель, если тот проверен недавно или проходит проверку сейчас
	fresh := !lastOK.IsZero() && time.Since(lastOK) < 3*time.Minute
	if !fresh && !m.verify(e) {
		tgLog("🛰 арбитр: Telegram не проходит ни через основной, ни через TG-туннель — пути ищет TG-туннель и пул")
		arb.mu.Lock()
		arb.okStreak = 0
		arb.cooldownEnd = now.Add(arbCooldown)
		arb.mu.Unlock()
		return
	}
	sp.route.Store(true)
	hydra.SetTGSvcIgnore(true)
	arb.mu.Lock()
	arb.viaMain, arb.okStreak = false, 0
	arb.cooldownEnd = now.Add(arbCooldown)
	arb.events++
	arb.mu.Unlock()
	tgLog("🛰 арбитр: основной туннель перестал пропускать Telegram — Telegram возвращён в TG-туннель; основному не верю %d мин", int(arbCooldown.Minutes()))
}

// arbNoTunnel: TG-туннеля нет, Telegram идёт через основной туннель — единственный путь. Если и он молчит, помогаем ему.
func arbNoTunnel(m *tgMgr, main *hydra.Engine, now time.Time) {
	arb.mu.Lock()
	arb.viaMain, arb.okStreak = false, 0
	sinceMain := now.Sub(arb.lastMainAt)
	arb.mu.Unlock()
	if sinceMain >= 90*time.Second {
		arbProbeMain(main)
	}
	arb.mu.Lock()
	mainOK := arb.lastMainOK && now.Sub(arb.lastMainAt) < 5*time.Minute
	if mainOK {
		arb.downSince = time.Time{}
		esc := arb.escalated
		arb.escalated = false
		arb.mu.Unlock()
		if esc {
			main.SetServiceGate(m.gate())
			tgLog("🛰 арбитр: основной туннель снова пропускает Telegram — возвращаю прежние настройки проверки")
		}
		return
	}
	if arb.downSince.IsZero() {
		arb.downSince = now
	}
	long := now.Sub(arb.downSince) >= arbEscalateAt
	if long {
		arb.downSince = now // не писать об этом чаще раза в arbEscalateAt
	}
	arb.mu.Unlock()
	if long {
		// Смена пути основного туннеля ради Telegram рвёт все остальные приложения, поэтому только журнал.
		tgLog("🛰 арбитр: Telegram не идёт ни через TG-туннель, ни через основной — основной не меняю, ищет TG-туннель")
	}
}

// arbDiag — строки для отчёта.
func arbDiag() string {
	arb.mu.Lock()
	defer arb.mu.Unlock()
	way := "через TG-туннель"
	if arb.viaMain {
		way = "через основной туннель (TG-туннель в запасе)"
	}
	last := "ещё не проверялся"
	if !arb.lastMainAt.IsZero() {
		r := "✘"
		if arb.lastMainOK {
			r = "✔"
		}
		last = fmt.Sprintf("%s %d с назад", r, int(time.Since(arb.lastMainAt).Seconds()))
	}
	out := fmt.Sprintf("   арбитр пути: Telegram %s; основной туннель: Telegram %s, подряд успешных %d; переключений %d",
		way, last, arb.okStreak, arb.events)
	if time.Now().Before(arb.cooldownEnd) {
		out += fmt.Sprintf("; основному не верю ещё %d с", int(time.Until(arb.cooldownEnd).Seconds()))
	}
	if arb.escalated {
		out += "; вмешательство в основной туннель включено"
	}
	return out + "\n"
}
