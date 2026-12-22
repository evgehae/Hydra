package hydra

import (
	"fmt"
	"os"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

// lastEgressIP — последний узнанный выходной IP туннеля (Патч 101); попадает в снимок каждого инцидента.
var lastEgressIP atomic.Value

// EgressIP возвращает последний выходной IP туннеля или пустую строку.
func EgressIP() string {
	if v, ok := lastEgressIP.Load().(string); ok {
		return v
	}
	return ""
}

// Патч 61: «чёрный ящик». Журнал (journal.log) шумный и быстро прокручивается, поэтому всё, что пошло не так
// (паники, штрафы стратегий, обрывы, прерванные проверки, вылеты), дополнительно пишется в отдельный маленький
// файл incidents.log — он живёт сутками и целиком попадает в отчёт.

var inc struct {
	mu   sync.Mutex
	path string
	f    *os.File
	size int64
	last map[string]time.Time
}

const incMax = 256 << 10 // 256 КБ (+ .old)

// SetIncidentFile включает запись инцидентов в файл (безопасно вызывать повторно).
func SetIncidentFile(path string) {
	inc.mu.Lock()
	defer inc.mu.Unlock()
	if inc.f != nil || path == "" {
		return
	}
	f, err := os.OpenFile(path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
	if err != nil {
		return
	}
	inc.path, inc.f = path, f
	if st, e := f.Stat(); e == nil {
		inc.size = st.Size()
	}
}

// Incident записывает происшествие: в журнал (с меткой ‼ [ВИД]) и в файл инцидентов.
// Одинаковые подряд происшествия чаще раза в 20 с не дублируются.
func Incident(kind, format string, a ...any) {
	msg := fmt.Sprintf(format, a...)
	key := kind + "|" + truncStr(msg, 80)
	inc.mu.Lock()
	if inc.last == nil {
		inc.last = map[string]time.Time{}
	}
	if t, ok := inc.last[key]; ok && time.Since(t) < 20*time.Second {
		inc.mu.Unlock()
		return
	}
	inc.last[key] = time.Now()
	if len(inc.last) > 200 {
		inc.last = map[string]time.Time{key: time.Now()}
	}
	inc.mu.Unlock()

	Logf("‼ [%s] %s", kind, msg)
	line := time.Now().Format("2006-01-02 15:04:05") + " [" + kind + "] " + truncStr(strings.ReplaceAll(strings.TrimSpace(msg), "\n", " ⏎ "), 3400) + "\n"
	inc.mu.Lock()
	defer inc.mu.Unlock()
	if inc.f == nil {
		return
	}
	n, _ := inc.f.WriteString(line)
	inc.size += int64(n)
	if inc.size > incMax {
		inc.f.Close()
		os.Rename(inc.path, inc.path+".old")
		f, err := os.OpenFile(inc.path, os.O_CREATE|os.O_APPEND|os.O_WRONLY, 0o600)
		if err != nil {
			inc.f = nil
			return
		}
		inc.f, inc.size = f, 0
	}
}

func truncStr(s string, n int) string {
	r := []rune(s)
	if len(r) <= n {
		return s
	}
	return string(r[:n]) + "…"
}

// IncidentText — последние n строк файла инцидентов (включая .old).
func IncidentText(n int) string {
	inc.mu.Lock()
	path := inc.path
	inc.mu.Unlock()
	if path == "" {
		return ""
	}
	var all []string
	for _, p := range []string{path + ".old", path} {
		if b, err := os.ReadFile(p); err == nil {
			all = append(all, strings.Split(strings.TrimRight(string(b), "\n"), "\n")...)
		}
	}
	if n > 0 && len(all) > n {
		all = all[len(all)-n:]
	}
	return strings.Join(all, "\n")
}

// Snapshot — компактная картина ядра «прямо сейчас» (для записи в момент сбоя).
func (e *Engine) Snapshot() string {
	var b strings.Builder
	st := e.Status()
	fmt.Fprintf(&b, "статус=%s стратегия=%s дц=%s пинг=%dмс сообщение=%q", st.State, st.Strategy, st.Colo, st.RTT.Milliseconds(), st.Message)
	if d, _ := e.active.Load().(*attemptDev); d != nil {
		fmt.Fprintf(&b, " | карта: клиент забрал=%d, отдал=%d, очередь проб=%d/%d", atomic.LoadInt32(&d.sent), atomic.LoadInt32(&d.recv), len(d.probeQ), cap(d.probeQ))
		if f, ok := d.stats.Load().(func() string); ok && f != nil {
			fmt.Fprintf(&b, " | клиент: %s", strings.ReplaceAll(f(), "\n", "; "))
		}
	} else {
		b.WriteString(" | активной карты нет")
	}
	if e.cfg.Mem != nil {
		fmt.Fprintf(&b, " | в конце очереди (штраф): %s", e.cfg.Mem.deadList(e.cfg.NetKey()))
	}
	if ip := EgressIP(); ip != "" {
		fmt.Fprintf(&b, " | выходной IP: %s", ip)
	}
	fmt.Fprintf(&b, " | приложения: %s", truncStr(strings.ReplaceAll(appFlowBrief(), "\n", " ⏎ "), 2200))
	if fl := FlightLog(8); fl != "" {
		b.WriteString("\n" + fl)
	}
	return b.String()
}

func (m *Memory) deadList(nk string) string {
	m.mu.Lock()
	defer m.mu.Unlock()
	now := time.Now().Unix()
	var out []string
	for k, until := range m.Dead {
		if strings.HasPrefix(k, nk+"|") && until > now {
			out = append(out, fmt.Sprintf("%s (ещё %d с)", strings.TrimPrefix(k, nk+"|"), until-now))
		}
	}
	sort.Strings(out)
	if len(out) == 0 {
		return "нет"
	}
	if len(out) > 8 {
		out = out[:8]
	}
	return strings.Join(out, "; ")
}
