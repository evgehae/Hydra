package hydra

// Патч 117: самописец — раз в 8 секунд одна строка о том, что реально происходит с трафиком. Попадает в отчёт
// и в снимки инцидентов, чтобы зависание было видно задним числом, без команд в Termux.

import (
	"strings"
	"sync"
	"sync/atomic"
	"time"
)

var (
	flightMu    sync.Mutex
	flightLines []string

	outDrops   atomic.Uint64 // пакеты приложений, выброшенные из-за переполненной очереди к туннелю
	tunErrs    atomic.Uint64 // ошибки записи ответов в TUN
	blackholes atomic.Int64  // сколько раз сработал детектор чёрной дыры
)

const flightMax = 45 // около 6 минут

func flightAdd(s string) {
	flightMu.Lock()
	defer flightMu.Unlock()
	flightLines = append(flightLines, time.Now().Format("15:04:05")+" "+s)
	if len(flightLines) > flightMax {
		flightLines = flightLines[len(flightLines)-flightMax:]
	}
}

// FlightLog — последние n строк самописца.
func FlightLog(n int) string {
	flightMu.Lock()
	defer flightMu.Unlock()
	l := flightLines
	if len(l) > n {
		l = l[len(l)-n:]
	}
	if len(l) == 0 {
		return ""
	}
	return "самописец (окна по 8 с; пакеты ↑↓ — в туннель и из него):\n  " + strings.Join(l, "\n  ") + "\n"
}

// BlackholeCount — счётчик срабатываний: по нему служба решает, что пора перезапуститься целиком.
func BlackholeCount() int64 { return blackholes.Load() }
