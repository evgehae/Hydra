package hydra

import (
	"strings"
	"sync"
	"time"
)

// Карантин мёртвого адреса: если к одному и тому же IP несколько разных стратегий (порты, h3/h2) подряд не дали
// ни одного пакета в обе стороны, значит адрес целиком недоступен в этой сети (так было с 162.159.198.2 на МТС:
// 10 портов подряд по ~20 с). Пропускаем адрес целиком на 30 минут, не перебирая остальные порты.
var (
	deadMu  sync.Mutex
	deadCnt = map[string]int{}
	deadAt  = map[string]time.Time{}
)

const (
	deadAfter = 3
	deadFor   = 30 * time.Minute
)

// noteDeadIP вызывается при провале, когда из туннеля не пришло ни одного пакета.
func noteDeadIP(host string) {
	if host == "" {
		return
	}
	deadMu.Lock()
	defer deadMu.Unlock()
	now := time.Now()
	if t, ok := deadAt[host]; ok && now.Sub(t) > deadFor {
		deadCnt[host] = 0
	}
	deadCnt[host]++
	deadAt[host] = now
	if deadCnt[host] == deadAfter {
		Logf("   адрес %s: %d провала подряд без единого пакета — пропускаю все его порты на %d мин", host, deadAfter, int(deadFor.Minutes()))
	}
}

// deadIPUntil: до какого времени адрес в карантине.
func deadIPUntil(host string) (time.Time, bool) {
	deadMu.Lock()
	defer deadMu.Unlock()
	if deadCnt[host] >= deadAfter {
		if t, ok := deadAt[host]; ok && time.Since(t) < deadFor {
			return t.Add(deadFor), true
		}
	}
	return time.Time{}, false
}

// noteAliveIP: адрес ответил — карантин снимается.
func noteAliveIP(host string) {
	deadMu.Lock()
	delete(deadCnt, host)
	delete(deadAt, host)
	deadMu.Unlock()
}

// staleAfterFor: как давно рабочую стратегию пора перепроверять. На сотовой сети — втрое реже (трафик и батарея).
func staleAfterFor(nk string) time.Duration {
	if strings.HasPrefix(nk, "cell:") {
		return 3 * staleAfter
	}
	return staleAfter
}
