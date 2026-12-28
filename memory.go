package hydra

import (
	"encoding/json"
	"fmt"
	"math"
	"os"
	"sort"
	"strings"
	"sync"
	"time"
)

type stat struct {
	OK       int       `json:"ok"`
	Fail     int       `json:"fail"`
	EWMAms   float64   `json:"ewma_ms"`
	LastOK   time.Time `json:"last_ok"`
	LastFail time.Time `json:"last_fail"`
}

// Memory — «память Гидры»: что работало в какой сети.
// Ключ сети (net) выдаёт Android-часть: например "wifi:<hash>" или "cell:25001".
type Memory struct {
	mu      sync.Mutex
	path    string
	pending bool                        // отложенное сохранение уже запланировано
	Nets    map[string]map[string]*stat `json:"nets"`
	// Gen — стратегии, которые Гидра придумала сама, по сетям.
	Gen    map[string][]Strategy `json:"gen"`
	EPColo map[string]coloRec    `json:"epcolo"`         // в какой дата-центр попадает адрес в этой сети
	Genes  map[string]*stat      `json:"genes"`          // как срабатывали значения параметров стратегий по сетям
	Why    map[string]int        `json:"why"`            // причины сбоев по сетям и семействам
	Hall   map[string][]hallRec  `json:"hall,omitempty"` // «зал славы»: рабочие конфиги по сетям и дата-центрам
	Svc    map[string]*stat      `json:"svc"`            // дошли ли сервисы (Telegram, YouTube, WhatsApp) через стратегию: сеть|стратегия|сервис
	Ver    int                   `json:"ver"`            // версия формата: <2 — в памяти могли быть сбои из-за белых списков

	// Патч 4 / flow + bandit (нужны profiles.go / race.go)
	Flow   map[string][]int `json:"flow,omitempty"` // жизнь потоков по сетям (секунды)
	bandit bool             // включено ли «исследование» (bandit)
	// Патч 47: стратегии, через которые после подключения не дошёл ни один сервис: ключ «сеть|стратегия» → до какого времени (unix)
	// отодвинуты в конец очереди. Раньше хранилось только в памяти процесса и терялось при каждом перезапуске ядра
	// (Memory загружается заново в StartTunnel), из-за чего «отодвигание» после самолечения не работало.
	Dead map[string]int64 `json:"dead,omitempty"`
}

func LoadMemory(path string) (*Memory, error) {
	m := &Memory{path: path, Nets: map[string]map[string]*stat{}}
	if path == "" {
		return m, nil
	}
	b, err := os.ReadFile(path)
	if os.IsNotExist(err) {
		return m, nil
	}
	if err != nil {
		return m, err
	}
	if err := json.Unmarshal(b, m); err != nil {
		// Патч 54: битый файл не затираем молча — откладываем в .corrupt и пробуем резервную копию .bak
		_ = os.Rename(path, path+".corrupt")
		m.Nets = map[string]map[string]*stat{}
		if bb, e2 := os.ReadFile(path + ".bak"); e2 == nil && json.Unmarshal(bb, m) == nil {
			if m.Nets == nil {
				m.Nets = map[string]map[string]*stat{}
			}
			return m, nil
		}
		m.Nets = map[string]map[string]*stat{}
		return m, err
	}
	if m.Nets == nil {
		m.Nets = map[string]map[string]*stat{}
	}
	for k, until := range m.Dead { // просроченные запреты не храним
		if until <= time.Now().Unix() {
			delete(m.Dead, k)
		}
	}
	if m.Flow == nil {
		m.Flow = map[string][]int{}
	}
	if m.Ver < 2 {
		// прежние версии записывали провалы стратегий и тогда, когда виноват был режим белых списков
		for k := range m.Nets {
			m.rehabLocked(k)
		}
		m.Ver = 2
	}
	return m, nil
}

func (m *Memory) rehabLocked(net string) {
	for _, st := range m.Nets[net] {
		if st.OK > 0 {
			if st.Fail > st.OK {
				st.Fail = st.OK
			}
		} else if st.Fail > 1 {
			st.Fail = 1
		}
		st.LastFail = time.Time{}
	}
}

// Rehabilitate прощает сбои, накопленные в период без интернета или режима белых списков.
func (m *Memory) Rehabilitate(net string) {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.rehabLocked(net)
	m.saveSoonLocked()
}

// EndpointDead: все стратегии с этим адресом (и протоколом) в этой сети подряд не работали, ни разу не сработав.
// Такие адреса на время (12 часов после последнего сбоя) исключаются из фоновых проверок и мутаций.
// Патч 66: порог fail ≥ 4 (было 3) — меньше ложных карантинов после короткой серии сетевых сбоев.
func (m *Memory) EndpointDead(net, id string) bool {
	parts := strings.SplitN(id, "/", 3)
	if len(parts) < 3 {
		return false
	}
	key := parts[0] + "/" + parts[1] + "/"
	m.mu.Lock()
	defer m.mu.Unlock()
	ok, fail := 0, 0
	var last time.Time
	for sid, st := range m.Nets[net] {
		if !strings.HasPrefix(sid, key) {
			continue
		}
		ok += st.OK
		fail += st.Fail
		if st.LastFail.After(last) {
			last = st.LastFail
		}
	}
	return ok == 0 && fail >= 4 && time.Since(last) < quarantineFor
}

// HostDeadOnNet: хост (без порта) на этой сети ни разу не дал ok и накопил достаточно fail
// по любым стратегиям с этим IP. Нужен при генерации auto-WG, чтобы не штамповать
// конфиги на заведомо мёртвых соседях (8.47.69.1 при живом 8.47.69.0 и т.п.).
func (m *Memory) HostDeadOnNet(net, host string) bool {
	if m == nil || host == "" {
		return false
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	ns := m.Nets[net]
	if ns == nil {
		return false
	}
	ok, fail := 0, 0
	var last time.Time
	needleColon := "/" + host + ":"
	needleSlash := "/" + host + "/"
	for sid, st := range ns {
		if !strings.Contains(sid, needleColon) && !strings.Contains(sid, needleSlash) {
			continue
		}
		ok += st.OK
		fail += st.Fail
		if st.LastFail.After(last) {
			last = st.LastFail
		}
	}
	return ok == 0 && fail >= 4 && time.Since(last) < quarantineFor
}

// WorkedHosts возвращает хосты (IP или имя), через которые на этой сети уже был хотя бы один ok.
// Используется при генерации auto-WG, чтобы не уходить в разведку, пока есть живые адреса.
func (m *Memory) WorkedHosts(net string) []string {
	if m == nil || net == "" {
		return nil
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	ns := m.Nets[net]
	if ns == nil {
		return nil
	}
	seen := map[string]bool{}
	var out []string
	for sid, st := range ns {
		if st == nil || st.OK == 0 {
			continue
		}
		// sid вида wg/HOST:PORT/alias или h3/HOST/...
		parts := strings.SplitN(sid, "/", 3)
		if len(parts) < 2 {
			continue
		}
		hostport := parts[1]
		host := hostport
		if i := strings.LastIndex(hostport, ":"); i > 0 {
			// осторожно с IPv6 [addr]:port — у нас в основном IPv4 и имена
			if !strings.Contains(hostport, "]") {
				host = hostport[:i]
			}
		}
		if host == "" || seen[host] {
			continue
		}
		seen[host] = true
		out = append(out, host)
	}
	return out
}

func (m *Memory) Save() error {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.path == "" {
		return nil
	}
	m.pruneLocked()
	b, err := json.Marshal(m)
	if err != nil {
		return err
	}
	// Патч 54: перед заменой сохраняем предыдущую рабочую копию
	if old, e0 := os.ReadFile(m.path); e0 == nil && len(old) > 2 {
		_ = os.WriteFile(m.path+".bak", old, 0o600)
	}
	tmp := m.path + ".tmp"
	if err := os.WriteFile(tmp, b, 0o600); err != nil {
		return err
	}
	return os.Rename(tmp, m.path)
}

func (m *Memory) Record(net, id string, ok bool, d time.Duration) {
	m.mu.Lock()
	defer m.mu.Unlock()
	n := m.Nets[net]
	if n == nil {
		n = map[string]*stat{}
		m.Nets[net] = n
	}
	s := n[id]
	if s == nil {
		s = &stat{}
		n[id] = s
	}
	if ok {
		s.OK++
		s.LastOK = time.Now()
		ms := float64(d.Milliseconds())
		if s.EWMAms == 0 {
			s.EWMAms = ms
		} else {
			s.EWMAms = 0.7*s.EWMAms + 0.3*ms
		}
	} else {
		s.Fail++
		s.LastFail = time.Now()
	}
	if s.OK+s.Fail > 20 { // забываем старое: DPI меняется
		s.OK /= 2
		s.Fail /= 2
	}
	m.saveSoonLocked()
}

// saveSoonLocked планирует сохранение через 2 с (вызывать под m.mu): если систему убьёт процесс,
// накопленный опыт не пропадёт, а на диск пишем не на каждый чих.
func (m *Memory) saveSoonLocked() {
	if m.path == "" || m.pending {
		return
	}
	m.pending = true
	time.AfterFunc(2*time.Second, func() {
		defer recoverLog()
		m.mu.Lock()
		m.pending = false
		m.mu.Unlock()
		_ = m.Save()
	})
}

const maxGenerated = 24

// Generated — придуманные Гидрой стратегии для этой сети.
func (m *Memory) Generated(net string) []Strategy {
	m.mu.Lock()
	defer m.mu.Unlock()
	return append([]Strategy(nil), m.Gen[net]...)
}

// AddGenerated запоминает новые стратегии; при переполнении выбрасывает самые старые, не имевшие побед.
func (m *Memory) AddGenerated(net string, list []Strategy) {
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.Gen == nil {
		m.Gen = map[string][]Strategy{}
	}
	have := map[string]bool{}
	for _, s := range m.Gen[net] {
		have[s.ID] = true
	}
	for _, s := range list {
		if !have[s.ID] {
			m.Gen[net] = append(m.Gen[net], s)
			have[s.ID] = true
		}
	}
	over := len(m.Gen[net]) - maxGenerated
	if over > 0 {
		var kept []Strategy
		for _, s := range m.Gen[net] {
			st := m.Nets[net][s.ID]
			if over > 0 && (st == nil || st.OK == 0) {
				over--
				delete(m.Nets[net], s.ID)
				continue
			}
			kept = append(kept, s)
		}
		m.Gen[net] = kept
	}
	m.saveSoonLocked()
}

// Prune удаляет придуманные стратегии, которые в этой сети не работают. Возвращает, сколько удалено.
func (m *Memory) Prune(net string) int {
	m.mu.Lock()
	defer m.mu.Unlock()
	removed := 0
	var kept []Strategy
	for _, s := range m.Gen[net] {
		st := m.Nets[net][s.ID]
		dead := st != nil && ((st.OK == 0 && st.Fail >= 3) ||
			(st.Fail >= 8 && float64(st.OK)/float64(st.OK+st.Fail) < 0.15))
		if dead {
			delete(m.Nets[net], s.ID)
			removed++
			continue
		}
		kept = append(kept, s)
	}
	if removed > 0 {
		m.Gen[net] = kept
		m.saveSoonLocked()
	}
	return removed
}

// Doomed: стратегия в этой сети уже не раз подводила и ни разу не работала.
func (m *Memory) Doomed(net, id string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.Nets[net][id]
	// карантин на 12 часов после последнего сбоя: потом стратегии дают второй шанс (DPI меняется)
	return st != nil && st.OK == 0 && st.Fail >= 3 && time.Since(st.LastFail) < 12*time.Hour
}

// Stat — опыт стратегии в этой сети.
func (m *Memory) Stat(net, id string) (ok, fail int, lastOK, lastFail time.Time, found bool) {
	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.Nets[net][id]
	if st == nil {
		return 0, 0, time.Time{}, time.Time{}, false
	}
	return st.OK, st.Fail, st.LastOK, st.LastFail, true
}

// priorLocked — оценка стратегии для сети без истории: опыт в других сетях того же класса
// (все "wifi:*" или все "cell:*") с пониженным доверием. Вызывать под m.mu.
func (m *Memory) priorLocked(net, id string) float64 {
	class := net
	if i := strings.Index(net, ":"); i > 0 {
		class = net[:i]
	}
	if class == "cell" {
		return 0.5 // у разных операторов разные ограничения: опыт МТС ничего не говорит о Билайне
	}
	ok, fail := 0, 0
	for k, ns := range m.Nets {
		if k == net || !strings.HasPrefix(k, class+":") {
			continue
		}
		if st := ns[id]; st != nil {
			ok += st.OK
			fail += st.Fail
		}
	}
	if ok+fail == 0 {
		return 0.5
	}
	rate := float64(ok+1) / float64(ok+fail+2)
	return 0.5 + (rate-0.5)*0.6
}

// Worked: стратегия уже хотя бы раз подключалась в этой сети.
func (m *Memory) Worked(net, id string) bool {
	m.mu.Lock()
	defer m.mu.Unlock()
	st := m.Nets[net][id]
	return st != nil && st.OK > 0
}

// Rank сортирует стратегии: лучшие для этой сети — первыми.
// Неизвестные получают нейтральный балл и пробуются после проверенных.
func (m *Memory) Rank(net string, all []Strategy) []Strategy {
	m.mu.Lock()
	defer m.mu.Unlock()
	out := append([]Strategy(nil), all...)
	agg := m.classAggLocked(net)
	pref := preferFamilyForNet(net)
	isTG := strings.HasSuffix(net, "#tg")
	score := func(s Strategy) float64 {
		st := m.Nets[net][s.ID]
		adj := classAdj(agg, s.ID, st) + m.coloBonusLocked(net, s) + m.deadPenaltyLocked(net, s.ID) + m.hallBonusLocked(net, s.ID) + ipModeBonus(s)
		if isTG {
			adj += m.tgBonusLocked(net, s)
		}
		if sb := seedBonus(net, s.ID); sb > 0 && (st == nil || st.OK > 0 || st.Fail < 3) {
			adj += sb
		}
		// мягкий bias: Wi-Fi → wg, cell → h3 (реальный опыт всё равно важнее)
		if pref != "" {
			fam := family(s)
			if fam == pref {
				adj += 0.12
			} else if pref == "wg" && fam == "h3" {
				adj -= 0.04
			} else if pref == "h3" && fam == "wg" {
				adj -= 0.04
			}
		}
		if st == nil {
			return m.priorLocked(net, s.ID) + m.svcBonusLocked(net, s.ID) + adj
		}
		rate := float64(st.OK+1) / float64(st.OK+st.Fail+2)
		// Патч 57: штраф за время подключения смягчён (был до 0.45 и уравнивал стабильный путь с нестабильным:
		// wg/8.6.112.0 0 сбоев ~1.4 с шёл вровень с wg/8.47.69.1 с 5 сбоями ~0.25 с, а тот умирал через 15 с после подключения)
		pen := math.Min(st.EWMAms/5000, 0.2)
		flaky := 0.0
		if st.Fail >= 3 {
			flaky = float64(st.Fail) / float64(st.OK+st.Fail) * 0.3 // нестабильные стратегии теряют баллы
		}
		bonus := 0.0
		if time.Since(st.LastOK) < 24*time.Hour {
			bonus = 0.1
		}
		// патч 141: умер только что и не в первый раз — 15 минут пропускаем вперёд других
		// (отчёт 27.12: один и тот же вход трижды за 16 минут переставал отвечать)
		if st.Fail >= 2 && st.LastFail.After(st.LastOK) && time.Since(st.LastFail) < 15*time.Minute {
			adj -= 0.25
		}
		return rate - pen - flaky + bonus + m.svcBonusLocked(net, s.ID) + adj - flapPenalty(net, s.ID)
	}
	// Патч 55: оценка считается один раз на стратегию (раньше — в каждом сравнении сортировки), бандит подключён
	sc := make(map[string]float64, len(out))
	for _, s := range out {
		sc[s.ID] = score(s) + m.banditNoiseLocked(net, s.ID)
	}
	sort.SliceStable(out, func(i, j int) bool { return sc[out[i].ID] > sc[out[j].ID] })
	return out
}

// Summary — читаемая сводка памяти для диагностики: лучшие стратегии в этой сети и счётчики.
func (m *Memory) Summary(net string, n int) string {
	m.mu.Lock()
	defer m.mu.Unlock()
	ns := m.Nets[net]
	type row struct {
		id string
		st *stat
	}
	rows := make([]row, 0, len(ns))
	for id, st := range ns {
		rows = append(rows, row{id, st})
	}
	sort.Slice(rows, func(i, j int) bool {
		if rows[i].st.OK != rows[j].st.OK {
			return rows[i].st.OK > rows[j].st.OK
		}
		return rows[i].st.Fail < rows[j].st.Fail
	})
	out := fmt.Sprintf("память: сетей %d; в этой сети (%s) стратегий с опытом %d, придуманных %d\n", len(m.Nets), net, len(ns), len(m.Gen[net]))
	for i, r := range rows {
		if i >= n {
			break
		}
		last := "—"
		if !r.st.LastOK.IsZero() {
			last = r.st.LastOK.Format("01-02 15:04")
		}
		out += fmt.Sprintf("  %s: успехов %d, сбоев %d, ~%.0f мс, последний успех %s\n", r.id, r.st.OK, r.st.Fail, r.st.EWMAms, last)
	}
	return out
}

type coloRec struct {
	Colo string    `json:"c"`
	At   time.Time `json:"t"`
}

// NoteColo запоминает, в какой дата-центр попал адрес.
func (m *Memory) NoteColo(nk, ep, colo string) {
	if ep == "" || colo == "" {
		return
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.EPColo == nil {
		m.EPColo = map[string]coloRec{}
	}
	m.EPColo[nk+"|"+ep] = coloRec{colo, time.Now()}
	m.saveSoonLocked()
}

// KnownColo — дата-центр, в который адрес попадал в этой сети в последние 6 часов ("" — неизвестно).
func (m *Memory) KnownColo(nk, ep string) string {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.knownColoLocked(nk, ep)
}

// Патч 106: в какой дата-центр попадает адрес, зависит от сети, а не от того, какой движок его пробовал. Ветка TG-туннеля
// («…#tg») раньше не знала ничего о том, что основной движок давно выяснил про адреса этой сети, и каждый поиск входа
// начинала вслепую: до 20 с на адрес, который заведомо ведёт в HEL (запрещён для TG-туннеля). Теперь при отсутствии
// своей записи берётся запись базовой сети.
func (m *Memory) knownColoLocked(nk, ep string) string {
	r, ok := m.EPColo[nk+"|"+ep]
	if (!ok || time.Since(r.At) > 6*time.Hour) && strings.HasSuffix(nk, "#tg") {
		r, ok = m.EPColo[strings.TrimSuffix(nk, "#tg")+"|"+ep]
	}
	if !ok || time.Since(r.At) > 6*time.Hour {
		return ""
	}
	return r.Colo
}

// pruneLocked ограничивает рост памяти: не больше 16 сетей, по 120 стратегий в сети, записи старше 45 дней и пустые
// удаляются; «зал славы» и придуманные стратегии — по лимиту на сеть. Вызывать под m.mu.
func (m *Memory) pruneLocked() {
	now := time.Now()
	old := 45 * 24 * time.Hour
	lastOf := func(s *stat) time.Time {
		if s.LastFail.After(s.LastOK) {
			return s.LastFail
		}
		return s.LastOK
	}
	type netAct struct {
		name string
		at   time.Time
	}
	var acts []netAct
	for name, st := range m.Nets {
		var newest time.Time
		for id, s := range st {
			l := lastOf(s)
			if s.OK+s.Fail == 0 || (!l.IsZero() && now.Sub(l) > old) {
				delete(st, id)
				continue
			}
			if l.After(newest) {
				newest = l
			}
		}
		if len(st) > 120 {
			type kv struct {
				id string
				at time.Time
				ok int
			}
			all := make([]kv, 0, len(st))
			for id, s := range st {
				all = append(all, kv{id, lastOf(s), s.OK})
			}
			sort.Slice(all, func(i, j int) bool {
				if all[i].ok != all[j].ok {
					return all[i].ok > all[j].ok
				}
				return all[i].at.After(all[j].at)
			})
			for _, x := range all[120:] {
				delete(st, x.id)
			}
		}
		if len(st) == 0 {
			delete(m.Nets, name)
			continue
		}
		acts = append(acts, netAct{name, newest})
	}
	if len(acts) > 16 {
		sort.Slice(acts, func(i, j int) bool { return acts[i].at.After(acts[j].at) })
		for _, a := range acts[16:] {
			delete(m.Nets, a.name)
		}
	}
	for k, s := range m.Svc {
		l := lastOf(s)
		if s.OK+s.Fail == 0 || (!l.IsZero() && now.Sub(l) > old) {
			delete(m.Svc, k)
		}
	}
	if len(m.Svc) > 3000 {
		type kv struct {
			k  string
			at time.Time
		}
		all := make([]kv, 0, len(m.Svc))
		for k, s := range m.Svc {
			all = append(all, kv{k, lastOf(s)})
		}
		sort.Slice(all, func(i, j int) bool { return all[i].at.After(all[j].at) })
		for _, x := range all[3000:] {
			delete(m.Svc, x.k)
		}
	}
	for k, g := range m.Gen {
		if len(g) > 80 {
			m.Gen[k] = append([]Strategy(nil), g[len(g)-80:]...)
		}
	}
	for k, c := range m.EPColo {
		if now.Sub(c.At) > 30*24*time.Hour {
			delete(m.EPColo, k)
		}
	}
	for k, h := range m.Hall {
		if len(h) > 24 {
			sort.Slice(h, func(i, j int) bool { return h[i].Last.After(h[j].Last) })
			m.Hall[k] = h[:24]
		}
	}
}
