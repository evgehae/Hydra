//go:build usque

package mobile

import (
	"context"
	"encoding/json"
	"fmt"
	"net"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"time"

	hydra "hydra/core"
)

// Патч 99: TG-туннель — второй, постоянный туннель только для Telegram.
//
// Зачем: Telegram зависит от выхода (дата-центр и вход), а не только от аккаунта. На HEL DC2/DC4 молчат, а через
// HKG отвечают (отчёты 17.12), но HKG медленный. Поэтому основной туннель остаётся быстрым (HEL), а пакеты
// Telegram по адресам назначения уходят во второй туннель (см. tgsplit.go).
//
// Как живёт:
//   1. Берёт собственные аккаунты WARP (tg_N.json в каталоге данных); нет аккаунтов (первый запуск, переустановка) —
//      регистрирует новые сам.
//   2. Поднимает движок с политикой «только указанный дата-центр» (по умолчанию HKG) и проверяет Telegram настоящим
//      MTProto-запросом к DC2 и DC4. Не прошло — отодвигает вход и пробует следующий; входы кончились — берёт
//      следующий аккаунт; аккаунты кончились — регистрирует новый.
//   3. Только проверенный туннель принимается в работу: пакеты Telegram уходят в него. Пока такого нет, Telegram идёт
//      через основной туннель, как раньше.
//   4. Принятый туннель перепроверяется; два провала подряд — он заменяется, негодный аккаунт со временем удаляется.

const (
	tgMaxAcc    = 4                // сколько аккаунтов TG-туннеля держим
	tgMaxSkips  = 5                // сколько входов одного аккаунта пробуем
	tgUpWait    = 20 * time.Second // сколько ждём подключения одного входа (патч 102: было 45 с — поиск занимал минуты)
	tgRegGap    = 15 * time.Minute // не чаще одной регистрации за это время (патч 107: было 2 мин — на МТС 20.12 шесть регистраций за 17 мин)
	tgBadMax    = 3                // патч 107: сколько проверок Telegram подряд должно не пройти, чтобы бросить рабочий вход (было 2: один сбой пробы и вход терялся)
	tgAccMinAge = 30 * time.Minute // патч 107: аккаунт моложе этого не удаляем за «не даёт Telegram» — это вина выхода, а не аккаунта
	tgConnTries = 3                // патч 106: сколько окон tgUpWait подряд ждём подключения, прежде чем сменить аккаунт
	tgGoodKeep  = 12               // патч 106: сколько сетей помним с «хорошим входом»
)

// tgGood — вход, на котором Telegram последний раз проходил в конкретной сети (патч 106: раньше был один на все сети,
// и после смены Wi-Fi ↔ мобильная или оператора запоминание мешало, а не помогало).
type tgGood struct {
	Acc   string `json:"acc"`
	Strat string `json:"strat"`
	Colo  string `json:"colo,omitempty"`
	At    int64  `json:"at,omitempty"`
	Weak  bool   `json:"weak,omitempty"` // патч 135: вход прошёл не все проверки Telegram или очень медленный
}

// tgWeak: вход прошёл не все проверки Telegram. Пинг не в счёт: на МТС рабочий HKG бывает и медленнее 600 мс (патч 137).
func tgWeak(dc string) bool { return strings.Contains(dc, "✘") }

// tgFullKeep — столько полноценный вход защищён от замены неполным: редкий FRA не должен навсегда вытеснить HKG.
const tgFullKeep = 12 * time.Hour

// hasFullGood — для сети недавно запомнен полноценный вход.
func (st *tgState) hasFullGood(net string) bool {
	g, ok := st.Good[net]
	return ok && g.Strat != "" && !g.Weak && time.Since(time.Unix(g.At, 0)) < tgFullKeep
}

type tgState struct {
	GoodAcc   string            `json:"goodAcc,omitempty"`   // старый формат: один на все сети
	GoodStrat string            `json:"goodStrat,omitempty"` // старый формат
	Good      map[string]tgGood `json:"good,omitempty"`      // патч 106: по ключу базовой сети (cell:25002, wifi:…)
	Fails     map[string]int    `json:"fails,omitempty"`
}

// goodFor — проверенный вход для сети net; файл старого формата (без Good) используется, пока новых записей нет.
func (st *tgState) goodFor(net string) (acc, strat string) {
	if g, ok := st.Good[net]; ok && g.Strat != "" {
		return g.Acc, g.Strat
	}
	if len(st.Good) == 0 {
		return st.GoodAcc, st.GoodStrat
	}
	return "", ""
}

type tgMgr struct {
	dir     string
	colos   string
	spMu    sync.Mutex // патч 109: развилка, основной движок и gateWas меняются при возобновлении после перезапуска
	split   *tgSplit
	main    *hydra.Engine
	gateWas bool          // проверка Telegram основного туннеля до включения TG-туннеля
	mem     *hydra.Memory // патч 105: ОБЩАЯ база опыта (memory.json); ветка TG-туннеля — ключ сети с суффиксом «#tg»
	ctx     context.Context
	cancel  context.CancelFunc

	lastDC       string // патч 114: итог последней проверки Telegram по дата-центрам («DC2 ✔ · DC4 ✘ …»)
	verifyFailed bool   // патч 106: в этом проходе хотя бы один живой вход не пропустил Telegram
	connectOnly  bool   // патч 109: проход закончился одними «не подключился» (аккаунты тут ни при чём — другие не пробуем)

	port      *splitPort // порт принятого входа (для возобновления)
	parked    bool       // VPN выключен, вход держится тёплым
	netAtPark string

	mu     sync.Mutex
	status string
	up     bool
	eng    *hydra.Engine
	acc    string
	strat  string
	colo   string
	rttMs  int64
	since  time.Time
	lastOK time.Time // патч 103: когда Telegram через TG-туннель последний раз прошёл настоящую проверку
}

var (
	tgMu      sync.Mutex
	tgCur     *tgMgr
	tgLastReg time.Time
	tgStateMu sync.Mutex
	tgRegMu   sync.Mutex // патч 102: регистрация идёт минуту и не прерывается RESET; старый и новый менеджер не должны занять один tg_N
)

func tgAccPath(dir, id string) string { return filepath.Join(dir, id+".json") }

// tgNetKey — ключ сети для ветки TG-туннеля в общей базе опыта: тот же ключ, что у основного, с суффиксом «#tg».
// Префиксы «cell:»/«wifi:» сохраняются, поэтому разбор ключа в ядре не ломается.
func tgNetKey() string { return currentNetKey() + "#tg" }

// noteService записывает в общую базу, прошёл ли Telegram через текущий вход TG-туннеля, и надолго отодвигает вход,
// который в этой сети ни разу не пропустил Telegram (раньше отодвигался на 4 минуты и возвращался в очередь).
func (m *tgMgr) noteService(e *hydra.Engine, ok bool) {
	if m.mem == nil {
		return
	}
	sid := e.Status().Strategy
	if sid == "" {
		return
	}
	nk := tgNetKey()
	m.mem.RecordService(nk, sid, "Telegram", ok)
	if !ok {
		if okN, failN := m.mem.ServiceStat(nk, sid, "Telegram"); okN == 0 && failN >= 2 {
			m.mem.MarkDead(nk, sid, 3*time.Hour)
			tgLog("🛰 TG-туннель: вход %s ни разу не пропустил Telegram в этой сети — не пробую 3 часа", sid)
		}
	}
}

// Патч 103: хроника TG-туннеля. Журнал в отчёте короткий и поиск входа в нём теряется, поэтому события TG-туннеля
// дополнительно хранятся отдельно (последние 40) и попадают в отчёт целиком.
var (
	tgEvMu   sync.Mutex
	tgEvents []string
)

func tgLog(format string, a ...any) {
	hydra.Logf(format, a...)
	line := time.Now().Format("15:04:05") + " " + fmt.Sprintf(format, a...)
	tgEvMu.Lock()
	tgEvents = append(tgEvents, line)
	if len(tgEvents) > 40 {
		tgEvents = tgEvents[len(tgEvents)-40:]
	}
	tgEvMu.Unlock()
}

func (m *tgMgr) setStatus(s string) {
	m.mu.Lock()
	m.status = s
	m.mu.Unlock()
}

func (m *tgMgr) sp() *tgSplit {
	m.spMu.Lock()
	defer m.spMu.Unlock()
	return m.split
}

func (m *tgMgr) mainEng() *hydra.Engine {
	m.spMu.Lock()
	defer m.spMu.Unlock()
	return m.main
}

func (m *tgMgr) gate() bool {
	m.spMu.Lock()
	defer m.spMu.Unlock()
	return m.gateWas
}

func (m *tgMgr) setSplit(split *tgSplit, main *hydra.Engine, gateWas bool) {
	m.spMu.Lock()
	m.split, m.main, m.gateWas = split, main, gateWas
	m.spMu.Unlock()
}

// Патч 109: тёплый резерв. Пока ползунок выключен, принятый TG-туннель не закрывается: движок и его сессия живут ещё
// tgParkTTL. Если основной туннель включают снова в той же сети, вход возвращается сразу, без нового поиска. Раньше
// каждое выключение уничтожало рабочий вход, и поиск шёл заново — по несколько минут, хотя вход ещё жив.
const tgParkTTL = 5 * time.Minute

var tgParked *tgMgr // под tgMu

// tryPark оставляет принятый вход тёплым вместо закрытия. false — парковать нечего (входа нет или он уже выбыл).
func (m *tgMgr) tryPark() bool {
	m.mu.Lock()
	up, e, port := m.up, m.eng, m.port
	m.mu.Unlock()
	if !up || e == nil || port == nil || m.ctx.Err() != nil || e.Status().State != "up" {
		return false
	}
	m.sp().route.Store(false)
	m.mu.Lock()
	m.parked = true
	m.netAtPark = currentNetKey()
	m.status = "VPN выключен — вход держу тёплым"
	m.mu.Unlock()
	tgMu.Lock()
	old := tgParked
	tgParked = m
	tgMu.Unlock()
	if old != nil && old != m {
		old.shutdown()
	}
	time.AfterFunc(tgParkTTL, func() {
		tgMu.Lock()
		same := tgParked == m
		if same {
			tgParked = nil
		}
		tgMu.Unlock()
		if same {
			tgLog("🛰 TG-туннель: тёплый вход не понадобился %d мин — закрываю", int(tgParkTTL.Minutes()))
			m.shutdown()
		}
	})
	tgLog("🛰 TG-туннель: VPN выключен — оставляю рабочий вход тёплым на %d мин (при включении вернусь к нему сразу)", int(tgParkTTL.Minutes()))
	return true
}

// tgResume возвращает тёплый вход в работу при новом запуске основного туннеля. false — не подошёл, нужен обычный поиск.
func tgResume(split *tgSplit, main *hydra.Engine, gateWas bool, mem *hydra.Memory) bool {
	tgMu.Lock()
	m := tgParked
	tgParked = nil
	tgMu.Unlock()
	if m == nil {
		return false
	}
	_, colos := currentTGTunnel()
	m.mu.Lock()
	up, e, port, same := m.up, m.eng, m.port, m.colos == colos && m.netAtPark == currentNetKey()
	acc, strat, colo := m.acc, m.strat, m.colo
	m.mu.Unlock()
	if !up || e == nil || port == nil || !same || m.ctx.Err() != nil || e.Status().State != "up" {
		tgLog("🛰 TG-туннель: тёплый вход не подошёл (сеть сменилась или он выбыл) — ищу заново")
		m.shutdown()
		return false
	}
	m.setSplit(split, main, gateWas)
	port.sp.Store(split)
	split.tg.Store(port)
	split.keepTG.Store(true)
	split.route.Store(true)
	hydra.SetTGColoHint(colos)
	hydra.SetTGSvcIgnore(true)
	main.SetServiceGate(false)
	tgMu.Lock()
	tgCur = m
	tgMu.Unlock()
	m.mu.Lock()
	m.parked = false
	m.status = fmt.Sprintf("работает: %s, %s (возобновлён после перезапуска)", colo, strat)
	m.mu.Unlock()
	tgLog("🛰 TG-туннель ✔ возобновлён сразу после перезапуска: %s, %s, дата-центр %s — без нового поиска", acc, strat, colo)
	// страховка: если сессия за время паузы умерла, не держим Telegram на мёртвом входе — ищем заново
	go func() {
		defer func() { _ = recover() }()
		// Патч 113: одна неудачная проверка сразу после включения (сессия ещё прогревается, основной туннель тоже только что
		// поднялся) выбрасывала рабочий вход, и поиск шёл заново несколько минут (МТС 21.12, 09:50). Теперь три попытки.
		for try := 0; try < 3; try++ {
			if m.ctx.Err() != nil {
				return
			}
			if m.verify(e) {
				return
			}
			if try < 2 {
				time.Sleep(4 * time.Second)
			}
		}
		if m.ctx.Err() != nil {
			return
		}
		tgLog("🛰 TG-туннель: после перезапуска вход не отвечает — ищу заново")
		m.shutdown()
		tgMu.Lock()
		if tgCur == m {
			tgCur = nil
		}
		tgMu.Unlock()
		startTGTunnelFresh(m.dir, split, main, gateWas, mem)
	}()
	return true
}

// startTGTunnel запускает менеджер TG-туннеля рядом с основным движком (или возвращает тёплый вход, патч 109).
func startTGTunnel(dir string, split *tgSplit, main *hydra.Engine, gateWas bool, mem *hydra.Memory) {
	if tgResume(split, main, gateWas, mem) {
		return
	}
	startTGTunnelFresh(dir, split, main, gateWas, mem)
}

func startTGTunnelFresh(dir string, split *tgSplit, main *hydra.Engine, gateWas bool, mem *hydra.Memory) {
	stopTGTunnelFull()
	_, colos := currentTGTunnel()
	hydra.SetTGColoHint(colos) // патч 106: Rank в ветке «#tg» сначала пробует адреса, которые по базовой сети ведут в эти дата-центры
	ctx, cancel := context.WithCancel(context.Background())
	m := &tgMgr{dir: dir, colos: colos, split: split, main: main, gateWas: gateWas, mem: mem, ctx: ctx, cancel: cancel, status: "запуск"}
	tgMu.Lock()
	tgCur = m
	tgMu.Unlock()
	tgLog("🛰 TG-туннель включён: Telegram → дата-центр %s, остальное → основной туннель", colos)
	go func() {
		defer func() {
			if r := recover(); r != nil {
				tgLog("💥 паника TG-туннеля: %v", r)
			}
		}()
		m.loop()
	}()
}

// stopTGTunnel вызывается при останове основного туннеля: принятый вход остаётся тёплым (патч 109), иначе закрывается.
func stopTGTunnel() {
	tgMu.Lock()
	m := tgCur
	tgCur = nil
	tgMu.Unlock()
	if m == nil {
		return
	}
	hydra.SetTGSvcIgnore(false)
	hydra.SetTGPin("")
	if m.tryPark() {
		return
	}
	m.shutdown()
}

// stopTGTunnelFor — то же для завершающегося движка: если уже работает другая развилка (новый запуск), ничего не делаем.
func stopTGTunnelFor(split *tgSplit) {
	tgMu.Lock()
	m := tgCur
	tgMu.Unlock()
	if m != nil && m.sp() != split {
		return
	}
	stopTGTunnel()
}

// stopTGTunnelFull закрывает и работающий, и тёплый вход.
func stopTGTunnelFull() {
	tgMu.Lock()
	m, pm := tgCur, tgParked
	tgCur, tgParked = nil, nil
	tgMu.Unlock()
	hydra.SetTGSvcIgnore(false)
	hydra.SetTGPin("")
	if m != nil {
		m.shutdown()
	}
	if pm != nil && pm != m {
		pm.shutdown()
	}
}

// shutdown останавливает менеджер и его TG-движок (основной туннель не трогает).
func (m *tgMgr) shutdown() {
	m.cancel()
	sp := m.sp()
	if sp.tg.Load() == m.portPtr() {
		sp.route.Store(false)
		sp.tg.Store(nil)
	}
	sp.keepTG.Store(false)
	m.mu.Lock()
	e := m.eng
	m.mu.Unlock()
	if e != nil {
		e.Close()
	}
}

func (m *tgMgr) portPtr() *splitPort {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.port
}

func (m *tgMgr) loop() {
	back := 10 * time.Second
	for m.ctx.Err() == nil {
		ran := m.cycle()
		if m.ctx.Err() != nil {
			return
		}
		if ran {
			back = 10 * time.Second
		} else if back < 90*time.Second { // патч 106: было до 5 минут — после неудачного прохода Telegram ждал повтора по 320 с
			back *= 2
			if back > 90*time.Second { // патч 107: 80 с удваивалось до 160 с — потолок не работал
				back = 90 * time.Second
			}
		}
		m.setStatus(fmt.Sprintf("ищу, повтор через %d с", int(back.Seconds())))
		select {
		case <-m.ctx.Done():
			return
		case <-time.After(back):
		}
	}
}

// cycle: перебирает аккаунты, пока не найдёт проверенный вход. true — туннель был принят в работу (и потом выбыл).
//
// Патч 106: сначала пробуем уже имеющиеся аккаунты (проверенный первым) и только потом регистрируем новый. Раньше при
// каждом запуске (ползунок, смена сети) сперва шла регистрация ещё одного аккаунта: 4–60 с ожидания, а при ответе
// Cloudflare 403 — и вовсе без подключения, хотя рабочий аккаунт и вход лежали в файле.
func (m *tgMgr) cycle() bool {
	st := tgLoadState(m.dir)
	ids := m.accountIDs(st)
	if len(ids) == 0 {
		if id := m.register(); id != "" {
			ids = append(ids, id)
		}
	}
	if len(ids) == 0 {
		m.setStatus("нет аккаунтов WARP (регистрация не удалась)")
		return false
	}
	m.verifyFailed = false
	m.connectOnly = false
	for _, id := range ids {
		if m.ctx.Err() != nil {
			return false
		}
		if m.tryAccount(id) {
			return true
		}
		// Патч 109: «не подключился» ни на одном входе — вина маршрута оператора, а не аккаунта. Остальные аккаунты ведут в
		// те же дата-центры, так что перебирать их по минуте каждый (на МТС 20.12 четыре аккаунта = ~4 мин на проход) бессмысленно.
		if m.connectOnly {
			tgLog("🛰 TG-туннель: ни один вход не привёл в %s — другие аккаунты не перебираю, повторю поиск позже", m.colos)
			break
		}
	}
	// Ни один аккаунт не дал рабочий вход. Новый аккаунт имеет смысл, только если Telegram не ответил на живом входе
	// (выход зависит от аккаунта/IP). Если входы просто не подключались к нужным дата-центрам, новый аккаунт ничего не
	// изменит, а лишние регистрации упираются в лимит Cloudflare.
	if m.verifyFailed && m.ctx.Err() == nil && len(ids) < tgMaxAcc && time.Since(tgLastReg) > tgRegGap {
		if id := m.register(); id != "" {
			return m.tryAccount(id)
		}
	}
	return false
}

// accountIDs — существующие аккаунты TG-туннеля: сначала проверенный, затем с меньшим числом провалов.
func (m *tgMgr) accountIDs(st *tgState) []string {
	var ids []string
	for n := 1; n <= tgMaxAcc+2; n++ {
		id := fmt.Sprintf("tg_%d", n)
		if _, err := os.Stat(tgAccPath(m.dir, id)); err == nil {
			ids = append(ids, id)
		}
	}
	// простая сортировка вставками: хороший первым, дальше по возрастанию провалов
	goodAcc, _ := st.goodFor(currentNetKey())
	score := func(id string) int {
		if id == goodAcc {
			return -1
		}
		return st.Fails[id]
	}
	for i := 1; i < len(ids); i++ {
		for j := i; j > 0 && score(ids[j]) < score(ids[j-1]); j-- {
			ids[j], ids[j-1] = ids[j-1], ids[j]
		}
	}
	return ids
}

// register регистрирует новый аккаунт WARP (WireGuard) для TG-туннеля; "" — не получилось.
func (m *tgMgr) register() string {
	tgRegMu.Lock()
	defer tgRegMu.Unlock()
	for n := 1; n <= tgMaxAcc+2; n++ {
		id := fmt.Sprintf("tg_%d", n)
		path := tgAccPath(m.dir, id)
		if _, err := os.Stat(path); err == nil {
			continue
		}
		tgLastReg = time.Now()
		m.setStatus("регистрирую новый аккаунт для Telegram…")
		res := registerReport(path, true)
		if strings.HasPrefix(res, "OK") {
			tgLog("🛰 TG-туннель: зарегистрирован аккаунт %s", id)
			return id
		}
		first := strings.SplitN(res, "\n", 2)[0]
		tgLog("🛰 TG-туннель: регистрация не удалась (%s)", first)
		return ""
	}
	return ""
}

// tryAccount: поднимает движок на аккаунте, ищет вход, через который отвечает Telegram, и работает на нём.
// true — туннель был принят в работу и проработал до замены; false — проверенного входа не нашлось.
func (m *tgMgr) tryAccount(id string) bool {
	acc, err := hydra.LoadAccount(tgAccPath(m.dir, id))
	if err != nil || acc == nil || acc.Kind != "wg" {
		m.noteFail(id, 99)
		return false
	}
	ip := net.ParseIP(strings.Split(acc.AddrV4, "/")[0])
	if ip == nil {
		m.noteFail(id, 99)
		return false
	}
	wgp := hydra.NewWGPool(acc)
	runner, rerr := hydra.NewWGPoolRunner(wgp)
	if rerr != nil {
		tgLog("🛰 TG-туннель %s: %v", id, rerr)
		return false
	}
	strategies := hydra.WGStrategies(acc)
	if len(strategies) == 0 {
		return false
	}
	st := tgLoadState(m.dir)
	// Вход, на котором Telegram в ЭТОЙ сети уже проходил, пробуем первым. Прежний вариант (переставить его в начало
	// списка стратегий) не работал: движок сам сортирует стратегии по памяти (Rank), порядок списка терялся. Теперь
	// вход закрепляется в Rank (tgPin), и первой пробуется именно он.
	_, gs := st.goodFor(currentNetKey())
	if gs != "" {
		hydra.SetTGPin(gs)
		tgLog("🛰 TG-туннель: пробую первым вход, на котором Telegram здесь уже работал: %s", gs)
	} else {
		hydra.SetTGPin("")
	}
	mem := m.mem // одна база опыта на всё приложение (не отдельный файл TG-туннеля)

	cfg := hydra.DefaultEngineConfig()
	cfg.LocalIP = ip
	cfg.Strategies = strategies
	cfg.Runner = runner
	cfg.Policy = &hydra.ColoPolicy{Allow: hydra.ParseColoList(m.colos)}
	cfg.Mem = mem
	cfg.NetKey = tgNetKey
	cfg.SoftFallback = false
	cfg.DropV6 = true
	cfg.ServiceGate = false // Telegram проверяем сами и меняем вход, а не банем весь дата-центр
	cfg.YouTubeGate = false
	cfg.NetAlive = realNetAlive
	cfg.CanRun = func(s hydra.Strategy) bool { return wgp.CanRun(s) }
	cfg.Parallel = 1
	cfg.NoSlotRelax = true
	cfg.UpTimeout = time.Duration(currentUpTimeout()) * time.Millisecond

	port := m.sp().newTGPort()
	e := hydra.NewEngine(port, cfg)
	ectx, ecancel := context.WithCancel(m.ctx)
	done := make(chan struct{})
	go func() {
		defer close(done)
		defer func() {
			if r := recover(); r != nil {
				tgLog("💥 паника движка TG-туннеля: %v", r)
			}
		}()
		e.Run(ectx)
	}()
	m.mu.Lock()
	m.eng = e
	m.mu.Unlock()
	cleanup := func() {
		if sp := m.sp(); sp.tg.Load() == port {
			sp.route.Store(false)
			sp.tg.Store(nil)
			sp.keepTG.Store(false)
		}
		ecancel()
		e.Close()
		select {
		case <-done:
		case <-time.After(3 * time.Second):
		}
		if mem != nil {
			mem.Save()
		}
		m.mu.Lock()
		if m.eng == e {
			m.eng = nil
		}
		m.up = false
		m.mu.Unlock()
	}

	prev := ""
	verifyFails, connFails := 0, 0
	for skip := 0; skip <= tgMaxSkips; {
		if m.ctx.Err() != nil {
			cleanup()
			return false
		}
		m.setStatus(fmt.Sprintf("%s: ищу вход в %s (%d/%d)", id, m.colos, skip+1, tgMaxSkips+1))
		s, ok := m.waitUp(e, prev, tgUpWait)
		if !ok {
			if m.ctx.Err() != nil { // остановка/RESET — не вина аккаунта, провал не записываем
				cleanup()
				return false
			}
			// Патч 106: «не подключился за 20 с» — это не вина аккаунта (адреса просто ведут не в те дата-центры), поэтому
			// провал аккаунту не записывается, а окно ожидания повторяется: движок за это время перебирает следующие входы.
			connFails++
			tgLog("🛰 TG-туннель %s: не подключился к %s за %d с (%d из %d)", id, m.colos, int(tgUpWait.Seconds()), connFails, tgConnTries)
			if connFails < tgConnTries {
				continue
			}
			cleanup()
			if verifyFails > 0 { // до этого живые входы были и Telegram на них молчал — это уже вина выхода/аккаунта
				m.noteFail(id, 1)
			} else {
				m.connectOnly = true
			}
			return false
		}
		connFails = 0
		if m.verify(e) {
			m.accept(id, port, s)
			m.monitor(e, id)
			// выбыл: Telegram возвращается на основной туннель
			if sp := m.sp(); sp.tg.Load() == port {
				sp.route.Store(false)
				sp.tg.Store(nil)
				sp.keepTG.Store(false)
			}
			hydra.SetTGSvcIgnore(false)
			m.mainEng().SetServiceGate(m.gate())
			tgLog("🛰 TG-туннель %s выбыл — Telegram снова идёт через основной туннель, ищу замену", id)
			cleanup()
			return true
		}
		if m.ctx.Err() != nil {
			cleanup()
			return false
		}
		tgLog("🛰 TG-туннель %s: Telegram через %s (%s) не отвечает — меняю вход [%s]", id, s.Strategy, s.Colo, m.dcNow())
		if gs != "" && s.Strategy == gs { // патч 109: запомненный вход подвёл — больше не закрепляем его первым (МТС: 188.114.96.3 то работает, то нет)
			m.dropGood(gs)
			gs = ""
			hydra.SetTGPin("")
		}
		verifyFails++
		m.verifyFailed = true
		prev = s.Strategy
		skip++
		if e.SkipCurrent() == "" { // нечем отодвинуть (нет памяти) — дальше пробовать нечего
			break
		}
	}
	cleanup()
	if m.ctx.Err() == nil {
		m.noteFail(id, 1)
	}
	return false
}

// waitUp ждёт состояния up на входе, отличном от prev.
func (m *tgMgr) waitUp(e *hydra.Engine, prev string, d time.Duration) (hydra.Status, bool) {
	end := time.Now().Add(d)
	for time.Now().Before(end) && m.ctx.Err() == nil {
		s := e.Status()
		if s.State == "up" && s.Strategy != "" && s.Strategy != prev {
			return s, true
		}
		time.Sleep(300 * time.Millisecond)
	}
	return hydra.Status{}, false
}

// verify: Telegram через этот туннель жив, только если настоящим MTProto-запросом отвечают DC2 и DC4.
func (m *tgMgr) verify(e *hydra.Engine) bool {
	partialTried := false
	for i := 0; i < 4 && m.ctx.Err() == nil; i++ {
		ck, cancel := context.WithTimeout(m.ctx, 30*time.Second)
		res := e.ServiceCheck(ck)
		cancel()
		if strings.Contains(res, "очередь проб переполнена") || strings.Contains(res, "проверять нечего") ||
			strings.Contains(res, "уже выполняется") || strings.Contains(res, "проверка прервана") {
			time.Sleep(3 * time.Second)
			continue
		}
		_, tg := parseChecks(res)
		m.mu.Lock()
		m.lastDC = tgDCSummary(res)
		m.mu.Unlock()
		// Патч 109: частичный успех (часть дата-центров Telegram ответила, DC2/DC4 нет) — вероятно, проба ушла в момент
		// «прогрева» сессии. Одна повторная проверка через пару секунд, прежде чем отвергать вход.
		if !tg && !partialTried && strings.Contains(res, "✔ Telegram") {
			partialTried = true
			time.Sleep(2500 * time.Millisecond)
			continue
		}
		m.noteService(e, tg)
		if tg {
			m.mu.Lock()
			m.lastOK = time.Now()
			m.mu.Unlock()
		}
		return tg
	}
	return false
}

// accept принимает проверенный туннель в работу: с этого момента пакеты Telegram идут в него.
func (m *tgMgr) accept(id string, port *splitPort, s hydra.Status) {
	sp := m.sp()
	sp.tg.Store(port)
	sp.route.Store(true)
	sp.keepTG.Store(true)             // патч 109: принятый вход переживает выключение ползунка
	hydra.SetTGSvcIgnore(true)        // основной за Telegram не отвечает: старые «Telegram ✘» не занижают оценку его стратегий
	m.mainEng().SetServiceGate(false) // основной туннель за Telegram больше не отвечает: не банить из-за него дата-центры
	tgStateMu.Lock()
	st := tgLoadStateLocked(m.dir)
	if st.Good == nil {
		st.Good = map[string]tgGood{}
	}
	// патч 135: слабый вход не вытесняет запомненный полноценный
	if weak := tgWeak(m.dcNow()); !weak || !st.hasFullGood(currentNetKey()) {
		st.GoodAcc, st.GoodStrat = id, s.Strategy
		st.Good[currentNetKey()] = tgGood{Acc: id, Strat: s.Strategy, Colo: s.Colo, At: time.Now().Unix(), Weak: weak}
		tgPruneGood(st)
	}
	if st.Fails != nil {
		delete(st.Fails, id)
	}
	tgSaveStateLocked(m.dir, st)
	tgStateMu.Unlock()
	m.mu.Lock()
	m.up = true
	m.port = port
	m.lastOK = time.Now()
	m.acc, m.strat, m.colo, m.rttMs, m.since = id, s.Strategy, s.Colo, s.RTT.Milliseconds(), time.Now()
	m.status = fmt.Sprintf("работает: %s, %s, %d мс", s.Colo, s.Strategy, s.RTT.Milliseconds())
	m.mu.Unlock()
	tgLog("🛰 TG-туннель ✔ принят: %s, %s, дата-центр %s, пинг %d мс — пакеты Telegram идут через него [%s]", id, s.Strategy, s.Colo, s.RTT.Milliseconds(), m.dcNow())
}

// monitor следит за принятым туннелем. Возвращается, когда его нужно заменить или всё остановлено.
func (m *tgMgr) monitor(e *hydra.Engine, id string) {
	var downSince time.Time
	bad := 0
	lastCheck := time.Now()
	lastStrat := e.Status().Strategy
	// Патч 113: быстрый детектор «Telegram шлёт, ответов нет». Статус при этом остаётся зелёным до следующей плановой проверки,
	// а приложение висит: на МТС 21.12 «всё зелёное, но ничего не работает, пока не передёрнуть ползунок».
	sp0 := m.sp()
	baseTx, baseRx := sp0.toTG.Load(), sp0.fromTG.Load()
	lastRx, lastRxAt := baseRx, time.Now()
	txAtRx := baseTx
	for {
		select {
		case <-m.ctx.Done():
			return
		case <-time.After(5 * time.Second):
		}
		if sp := m.sp(); sp != nil {
			tx, rx := sp.toTG.Load(), sp.fromTG.Load()
			switch {
			case tx < txAtRx || rx < lastRx: // развилка сменилась (возобновление после ползунка) — счётчики начались заново
				lastRx, lastRxAt, txAtRx = rx, time.Now(), tx
			case rx != lastRx:
				lastRx, lastRxAt, txAtRx = rx, time.Now(), tx
			case tx-txAtRx >= 12 && time.Since(lastRxAt) > 15*time.Second: // патч 114: было 8 пакетов и 12 с — на МТС 22.12 дважды зря проверял живой вход
				tgLog("🛰 TG-туннель %s: пакеты Telegram уходят (%d), ответов нет %d с — проверяю путь", id, tx-txAtRx, int(time.Since(lastRxAt).Seconds()))
				if m.verify(e) {
					lastRx, lastRxAt, txAtRx = sp.fromTG.Load(), time.Now(), sp.toTG.Load()
					bad = 0
				} else {
					tgLog("🛰 TG-туннель %s: путь мёртв (пакеты уходят, ответов нет, проверка не прошла) — бросаю вход, Telegram возвращается в основной туннель", id)
					m.dropGood(lastStrat)
					return
				}
			}
		}
		s := e.Status()
		if s.State != "up" {
			if downSince.IsZero() {
				downSince = time.Now()
			}
			if time.Since(downSince) > 25*time.Second {
				tgLog("🛰 TG-туннель %s: нет связи больше 25 с", id)
				return
			}
			continue
		}
		downSince = time.Time{}
		if s.Strategy == lastStrat && time.Since(lastCheck) < 90*time.Second {
			continue
		}
		lastStrat, lastCheck = s.Strategy, time.Now()
		if m.verify(e) {
			bad = 0
			m.mu.Lock()
			m.strat, m.colo, m.rttMs = s.Strategy, s.Colo, s.RTT.Milliseconds()
			m.status = fmt.Sprintf("работает: %s, %s, %d мс", s.Colo, s.Strategy, s.RTT.Milliseconds())
			m.mu.Unlock()
			continue
		}
		bad++
		tgLog("🛰 TG-туннель %s: проверка Telegram не прошла (%d из %d)", id, bad, tgBadMax)
		if bad >= tgBadMax {
			m.dropGood(lastStrat)
			m.noteFail(id, 1)
			return
		}
		lastCheck = time.Now().Add(-70 * time.Second) // повторная проверка через ~20 с
	}
}

// dropGood забывает запомненный вход для текущей сети, если он больше не проходит Telegram.
func (m *tgMgr) dropGood(strat string) {
	if strat == "" {
		return
	}
	tgStateMu.Lock()
	defer tgStateMu.Unlock()
	st := tgLoadStateLocked(m.dir)
	changed := false
	if g, ok := st.Good[currentNetKey()]; ok && g.Strat == strat {
		delete(st.Good, currentNetKey())
		changed = true
	}
	if st.GoodStrat == strat {
		st.GoodAcc, st.GoodStrat = "", ""
		changed = true
	}
	if changed {
		tgSaveStateLocked(m.dir, st)
	}
}

// dcNow — итог последней проверки Telegram по дата-центрам для журнала.
func (m *tgMgr) dcNow() string {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.lastDC == "" {
		return "нет данных"
	}
	return m.lastDC
}

// noteFail записывает провал аккаунта. Патч 109: аккаунт удаляется только при битом файле (n >= 99). Раньше его удаляли за
// «не даёт Telegram», но на тех же входах Telegram молчит и у нового аккаунта (дело в маршруте и выходе, а не в ключе), а
// частые регистрации упирались в лимит Cloudflare: МТС 20.12 — аккаунты менялись каждые 5–6 минут.
func (m *tgMgr) noteFail(id string, n int) {
	tgStateMu.Lock()
	defer tgStateMu.Unlock()
	st := tgLoadStateLocked(m.dir)
	if st.Fails == nil {
		st.Fails = map[string]int{}
	}
	if n >= 99 {
		os.Remove(tgAccPath(m.dir, id))
		delete(st.Fails, id)
		for k, g := range st.Good {
			if g.Acc == id {
				delete(st.Good, k)
			}
		}
		if st.GoodAcc == id {
			st.GoodAcc, st.GoodStrat = "", ""
		}
		tgLog("🛰 TG-туннель: файл аккаунта %s повреждён — удалён, зарегистрирую новый", id)
	} else {
		if st.Fails[id] += n; st.Fails[id] > 5 {
			st.Fails[id] = 5
		}
	}
	tgSaveStateLocked(m.dir, st)
}

// tgPruneGood оставляет не больше tgGoodKeep сетей с запомненным входом (самые свежие).
func tgPruneGood(st *tgState) {
	for len(st.Good) > tgGoodKeep {
		oldK, oldT := "", int64(1<<62)
		for k, g := range st.Good {
			if g.At < oldT {
				oldK, oldT = k, g.At
			}
		}
		if oldK == "" {
			return
		}
		delete(st.Good, oldK)
	}
}

// tgAccountCount — сколько аккаунтов TG-туннеля сейчас лежит в каталоге.
func tgAccountCount(dir string) int {
	n := 0
	for i := 1; i <= tgMaxAcc+2; i++ {
		if _, err := os.Stat(tgAccPath(dir, fmt.Sprintf("tg_%d", i))); err == nil {
			n++
		}
	}
	return n
}

func tgLoadState(dir string) *tgState {
	tgStateMu.Lock()
	defer tgStateMu.Unlock()
	return tgLoadStateLocked(dir)
}

func tgLoadStateLocked(dir string) *tgState {
	st := &tgState{}
	if b, err := os.ReadFile(filepath.Join(dir, "tg_state.json")); err == nil {
		_ = json.Unmarshal(b, st)
	}
	if st.Fails == nil {
		st.Fails = map[string]int{}
	}
	return st
}

func tgSaveStateLocked(dir string, st *tgState) {
	if b, err := json.Marshal(st); err == nil {
		_ = os.WriteFile(filepath.Join(dir, "tg_state.json"), b, 0o600)
	}
}

// TgTunnelState — строка для интерфейса: "off" или "up|дата-центр|стратегия|мс|аккаунт" / "search|сообщение".
func TgTunnelState() string {
	tgMu.Lock()
	m := tgCur
	tgMu.Unlock()
	if m == nil {
		return "off"
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.up {
		via := ""
		if arbViaMain() { // патч 119: Telegram идёт через основной туннель, TG-туннель в запасе
			via = "|main"
		}
		return fmt.Sprintf("up|%s|%s|%d|%s%s", m.colo, m.strat, m.rttMs, m.acc, via)
	}
	return "search|" + strings.ReplaceAll(m.status, "|", "/")
}

// tgTunnelDiag — блок для отчёта.
func tgTunnelDiag() string {
	tgMu.Lock()
	m := tgCur
	tgMu.Unlock()
	if m == nil {
		return ""
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	out := fmt.Sprintf("🛰 TG-туннель: %s (дата-центр %s)\n", m.status, m.colos)
	out += fmt.Sprintf("   развилка: в TG-туннель %d пак., в основной %d пак., потеряно %d\n",
		m.sp().toTG.Load(), m.sp().toMain.Load(), m.sp().dropped.Load())
	if ga, gs := tgLoadState(m.dir).goodFor(currentNetKey()); gs != "" {
		out += fmt.Sprintf("   запомненный вход для этой сети (пробуется первым при запуске): %s, аккаунт %s\n", gs, ga)
	} else {
		out += "   запомненного входа для этой сети пока нет\n"
	}
	out += arbDiag() // патч 119
	out += "   хроника TG-туннеля (последние события):\n"
	tgEvMu.Lock()
	for _, l := range tgEvents {
		out += "     " + l + "\n"
	}
	tgEvMu.Unlock()
	out += "   опыт TG-туннеля в этой сети (общая база, ветка " + tgNetKey() + "):\n" + m.mem.ServiceMatrix(tgNetKey())
	return out
}

// tgLineName — имя проверки из строки «✔ Telegram DC2 (…)…».
func tgLineName(t string) string {
	t = strings.TrimSpace(strings.TrimLeft(t, "✔✘ "))
	if i := strings.Index(t, " ("); i > 0 {
		t = t[:i]
	}
	return t
}

func isCheckLine(t string) bool { return strings.HasPrefix(t, "✔") || strings.HasPrefix(t, "✘") }

// tgMergeCheck: пока TG-туннель принят, строки Telegram в проверке сервисов берутся из него, иначе основной туннель
// (HEL) показывал бы «Telegram ✘», хотя пакеты Telegram идут через TG-туннель.
func tgMergeCheck(res string) string {
	tgMu.Lock()
	m := tgCur
	tgMu.Unlock()
	if m == nil {
		return res
	}
	arbNoteMain(res) // патч 119: результат основного туннеля до подмены строк Telegram
	if arbViaMain() {
		return res // Telegram идёт через основной туннель по решению арбитра: его проверка и есть правда
	}
	m.mu.Lock()
	up, e := m.up, m.eng
	m.mu.Unlock()
	if !up || e == nil {
		return res
	}
	ctx, cancel := context.WithTimeout(context.Background(), 25*time.Second)
	defer cancel()
	tres := e.ServiceCheck(ctx)
	busy := strings.Contains(tres, "проверять нечего") || strings.Contains(tres, "уже выполняется") ||
		strings.Contains(tres, "очередь проб переполнена") || strings.Contains(tres, "проверка прервана")
	tg := map[string]string{}
	if !busy {
		for _, l := range strings.Split(tres, "\n") {
			t := strings.TrimSpace(l)
			if isCheckLine(t) && strings.Contains(t, "Telegram") {
				tg[tgLineName(t)] = t
			}
		}
	}
	lines := strings.Split(res, "\n")
	if len(tg) == 0 {
		// Патч 103: проверку TG-туннеля сейчас выполнить нельзя (занята его же перепроверкой) — берём последний успех,
		// если он свежий. Раньше возвращался результат основного туннеля, и Telegram ✘ показывался при рабочем Telegram.
		m.mu.Lock()
		fresh := !m.lastOK.IsZero() && time.Since(m.lastOK) < 3*time.Minute
		m.mu.Unlock()
		if !fresh {
			return res
		}
		for i, l := range lines {
			t := strings.TrimSpace(l)
			if isCheckLine(t) && strings.Contains(t, "Telegram") {
				t = "✔" + strings.TrimPrefix(strings.TrimPrefix(t, "✘"), "✔")
				lines[i] = "  " + t + "  [через TG-туннель, по недавней проверке]"
			}
		}
		return tgRecount(lines)
	}
	for i, l := range lines {
		t := strings.TrimSpace(l)
		if isCheckLine(t) && strings.Contains(t, "Telegram") {
			if nl, ok := tg[tgLineName(t)]; ok {
				lines[i] = "  " + nl + "  [через TG-туннель]"
			}
		}
	}
	return tgRecount(lines)
}

// tgRecount пересчитывает строку «Доступно N из M.» по строкам проверок.
func tgRecount(lines []string) string {
	okN, badN := 0, 0
	for _, l := range lines {
		t := strings.TrimSpace(l)
		if strings.HasPrefix(t, "✔") {
			okN++
		} else if strings.HasPrefix(t, "✘") {
			badN++
		}
	}
	for i, l := range lines {
		if strings.HasPrefix(strings.TrimSpace(l), "Доступно ") {
			lines[i] = fmt.Sprintf("Доступно %d из %d.", okN, okN+badN)
		}
	}
	return strings.Join(lines, "\n")
}
