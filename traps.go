package hydra

// Патч 127: ловушки. Раз в 8 секунд смотрят на трафик приложений по каждому сервису и адресу отдельно и сами
// записывают сбой в инциденты (они переживают перезапуск). Ничего не чинят и не переключают — только ловят.

import (
	"bufio"
	"fmt"
	"os"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

type trapState struct {
	stuck, quiet int
	fired        time.Time
	since        time.Time
	healed       int
}

var trapHealOn atomic.Bool

// SetTrapHeal — лечить пойманное (настройка «Автолечение»).
func SetTrapHeal(v bool) { trapHealOn.Store(v) }

var (
	trapMu    sync.Mutex
	trapMap   = map[string]*trapState{}
	trapCount atomic.Int64
)

// trapGroup — что случилось за окно с одним сервисом: сколько его адресов молчит и сколько отвечает.
type trapGroup struct {
	stuck, live int
	ips         [][4]byte
}

// trapCheck вызывается после каждого окна. named: сервис узнан по имени — ему хватает 2 окон, безымянному адресу 3.
func trapCheck(groups map[string]*trapGroup, dnsSilent, dnsOK int, state string) (kill [][4]byte) {
	trapMu.Lock()
	defer trapMu.Unlock()
	g := map[string]*trapGroup{}
	for k, v := range groups {
		g[k] = v
	}
	if dnsSilent > 0 || dnsOK > 0 {
		d := &trapGroup{live: dnsOK}
		if dnsSilent >= 3 && dnsOK == 0 {
			d.stuck = dnsSilent
		}
		g["DNS (имена не находятся)"] = d
	}
	now := time.Now()
	names := make([]string, 0, len(g))
	for k := range g {
		names = append(names, k)
	}
	for k := range trapMap {
		if g[k] == nil {
			names = append(names, k)
		}
	}
	sort.Strings(names)
	for _, name := range names {
		v, t := g[name], trapMap[name]
		if t == nil {
			if v == nil || v.stuck == 0 || v.live > 0 {
				continue
			}
			if len(trapMap) > 200 {
				trapMap = map[string]*trapState{}
			}
			t = &trapState{since: now}
			trapMap[name] = t
		}
		switch {
		case v != nil && v.live > 0:
			if !t.fired.IsZero() && t.stuck > 0 && trapImportant(name) {
				Incident("TRAP_OK", "%s снова отвечает, не отвечал около %d с, сбросов соединений: %d", name, int(now.Sub(t.since).Seconds()), t.healed)
			}
			delete(trapMap, name)
			continue
		case v != nil && v.stuck > 0:
			if t.stuck == 0 {
				t.since = now
			}
			t.stuck++
			t.quiet = 0
		default:
			// приложения повторяют попытки не каждые 8 с: забываем только после 4 тихих окон
			if t.quiet++; t.quiet >= 4 {
				delete(trapMap, name)
			}
			continue
		}
		need := 2
		// патч 129: один молчащий адрес часто просто ждёт ответа — даём ему ещё окно
		if strings.HasPrefix(name, "адрес ") || v.stuck < 2 {
			need = 3
		}
		// патч 135: незаметные адреса (счётчики, случайные серверы) не пишем и не лечим вовсе: по отчёту 26.12
		// один network-lc.ru занимал почти весь хвост инцидентов и вытеснял настоящие сбои
		if !trapImportant(name) {
			continue
		}
		if t.stuck >= need && now.Sub(t.fired) > 10*time.Minute {
			t.fired, t.healed = now, 0
			trapCount.Add(1)
			Incident("TRAP", "не отвечает: %s · адресов без ответа %d · %s\n%s", name, v.stuck, state, FlightLog(4))
		}
		// лечим только этот сервис: сброс сразу и ещё раз через полминуты, если не помогло
		if trapHealOn.Load() && len(v.ips) > 0 && !strings.HasPrefix(name, "адрес ") && (t.fired == now && t.healed == 0 || t.healed == 1 && now.Sub(t.fired) >= 30*time.Second) {
			t.healed++
			kill = append(kill, v.ips...)
			Incident("TRAP_HEAL", "%s: сбрасываю только его соединения (попытка %d из 2)", name, t.healed)
		}
	}
	return
}

// TrapNote — сбой, замеченный приложением (прямой прокси мимо туннеля).
func TrapNote(msg string) {
	trapCount.Add(1)
	Incident("TRAP", "%s", msg)
}

// TrapCount — сколько раз сработали ловушки с запуска процесса.
func TrapCount() int64 { return trapCount.Load() }

// TrapSummary — последние пойманные сбои из файла инцидентов, для начала отчёта.
func TrapSummary() string {
	inc.mu.Lock()
	path := inc.path
	inc.mu.Unlock()
	var last []string
	for _, p := range []string{path + ".old", path} {
		f, err := os.Open(p)
		if err != nil {
			continue
		}
		sc := bufio.NewScanner(f)
		sc.Buffer(make([]byte, 64<<10), 1<<20)
		for sc.Scan() {
			l := sc.Text()
			if strings.Contains(l, "[TRAP") || strings.Contains(l, "[BLACKHOLE]") {
				if i := strings.Index(l, " ⏎ "); i > 0 {
					l = l[:i]
				}
				last = append(last, l)
			}
		}
		f.Close()
	}
	if len(last) > 40 {
		last = last[len(last)-40:]
	}
	if len(last) == 0 {
		return "пойманных сбоев нет\n"
	}
	return fmt.Sprintf("последние %d (новые внизу):\n%s\n", len(last), strings.Join(last, "\n"))
}

// trapNoise — реклама и счётчики: они молчат постоянно и никому не мешают (патч 128, по отчётам 24.12).
func trapNoise(name string) bool {
	for _, s := range []string{"amplitude", "mc.yandex", "appmetrica", "googletagmanager", "google-analytics", "doubleclick",
		"googlesyndication", "googleadservices", "app-measurement", "crashlytics", "appsflyer", "adjust.com", "sentry.io", "edna.ru", "network-test", "test-gateway", "connectivitycheck"} {
		if strings.Contains(name, s) {
			return true
		}
	}
	return false
}

// trapImportant — сбой, который человек замечает (патч 134): по 40 отчётам 25–26.12 большинство срабатываний
// были на безымянных адресах и случайных серверах и только забивали автоотчёты.
func trapImportant(name string) bool {
	for _, s := range []string{"YouTube", "Telegram", "ChatGPT", "Claude", "Grok", "Gemini", "Supercell", "WhatsApp", "whatsapp", "DNS",
		"discord", "Discord", "instagram", "Instagram", "4pda", "4PDA"} {
		if strings.Contains(name, s) {
			return true
		}
	}
	return false
}
