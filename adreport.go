package hydra

import (
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"
)

// Патч 175: что спрашивали приложения и что из этого отрезано. Нужно, чтобы по отчёту ловить пропущенную рекламу.

var (
	adMu                   sync.Mutex
	adPassed, adCut, adApp = map[string]int{}, map[string]int{}, map[string]int{}
	adWatching             atomic.Bool
)

const adKeep = 500

func adNote(m map[string]int, name string) {
	if _, ok := m[name]; ok || len(m) < adKeep {
		m[name]++
	}
}

func noteQuery(name string, cut bool) {
	adMu.Lock()
	defer adMu.Unlock()
	if cut {
		adNote(adCut, name)
		return
	}
	adNote(adPassed, name)
	if adWatching.Load() {
		adNote(adApp, name)
	}
}

// AdWatch: на экране одно из выбранных приложений, его имена копим отдельно.
func AdWatch(v bool) { adWatching.Store(v) }

func adTop(title string, m map[string]int, limit int) string {
	keys := make([]string, 0, len(m))
	total := 0
	for k, n := range m {
		keys = append(keys, k)
		total += n
	}
	sort.Slice(keys, func(i, j int) bool {
		if m[keys[i]] != m[keys[j]] {
			return m[keys[i]] > m[keys[j]]
		}
		return keys[i] < keys[j]
	})
	var b strings.Builder
	fmt.Fprintf(&b, "%s: имён %d, запросов %d\n", title, len(keys), total)
	for i, k := range keys {
		if i == limit {
			break
		}
		fmt.Fprintf(&b, "  %s ×%d\n", k, m[k])
	}
	return b.String()
}

// AdReport: сводка DNS с запуска ядра.
func AdReport() string {
	adMu.Lock()
	defer adMu.Unlock()
	return adTop("Отрезано", adCut, 40) + adTop("Пропущено, пока выбранные приложения на экране", adApp, 120) + adTop("Пропущено всего", adPassed, 100)
}
