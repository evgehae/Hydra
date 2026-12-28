package hydra

import (
	"sync"
	"time"
)

// Патч 150: вход, который подключается и быстро умирает. Обычный штраф снимается первым же удачным
// подключением, и его берут снова (отчёт 29.12: 188.114.97.1 переставал отвечать 4 раза за два часа).

const (
	flapWindow = time.Hour
	flapDeaths = 2
	flapMalus  = 0.3
)

var (
	flapMu  sync.Mutex
	flapLog = map[string][]time.Time{}
)

func recentDeaths(key string) []time.Time {
	var out []time.Time
	for _, t := range flapLog[key] {
		if time.Since(t) < flapWindow {
			out = append(out, t)
		}
	}
	return out
}

func noteDeath(net, id string) {
	flapMu.Lock()
	defer flapMu.Unlock()
	key := net + "|" + id
	flapLog[key] = append(recentDeaths(key), time.Now())
}

// flapPenalty — на сколько опустить вход в очереди.
func flapPenalty(net, id string) float64 {
	flapMu.Lock()
	defer flapMu.Unlock()
	if len(recentDeaths(net+"|"+id)) >= flapDeaths {
		return flapMalus
	}
	return 0
}
