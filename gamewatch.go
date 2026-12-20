package hydra

import (
	"fmt"
	"strings"
	"time"
)

// Патч 109: «глаза» на сбои игр Supercell. До этого сбой игры (нет ответа от ретранслятора, сброс соединения, «чёрная
// дыра») нигде не оставлял следа: в отчёте была только сводная строка по семейству, а в журнале ничего. 20.12 игры на
// МегаФоне не работали, и по отчёту нельзя было сказать почему. Теперь такие потоки попадают в инциденты (GAME_*) с
// адресом, портом и счётчиками.

// gameProblems возвращает описания проблемных потоков игр Supercell (игровой сервер 9339, вход и ресурсы 443).
func gameProblems(now time.Time) []string {
	var out []string
	flowMu.Lock()
	for k, f := range flowMap {
		if k.proto != 6 {
			continue
		}
		fam := famOf(k)
		if fam != famSupercellGame && fam != famSupercellWeb {
			continue
		}
		kind := ""
		switch {
		case f.syn > 0 && f.synack == 0 && !f.synAt.IsZero() && now.Sub(f.synAt) > 6*time.Second && now.Sub(f.synAt) < 10*time.Minute:
			kind = "GAME_NO_ANSWER" // SYN ушёл, SYN-ACK нет: ретранслятор или адрес не отвечает через туннель
		case f.rst >= 2:
			kind = "GAME_RST" // соединение сбрасывают
		case f.synack > 0 && f.rxB <= uint64(f.synack)*64 && f.txB > uint64(f.synack)*64+300 &&
			now.Sub(f.first) > 8*time.Second && now.Sub(f.last) < 25*time.Second:
			kind = "GAME_STUCK" // рукопожатие есть, запрос ушёл, данных обратно нет
		}
		if kind == "" {
			continue
		}
		out = append(out, fmt.Sprintf("%s|%s [%s]: SYN %d → SYN-ACK %d, RST %d, отправлено %d Б, получено %d Б, живёт %d с",
			kind, flowLabel(k), strings.TrimSuffix(strings.TrimPrefix(fam, "Игры Supercell: "), ""), f.syn, f.synack, f.rst, f.txB, f.rxB, int(now.Sub(f.first).Seconds())))
		if len(out) >= 6 {
			break
		}
	}
	flowMu.Unlock()
	return out
}

// gameWatch пишет проблемы игр в журнал инцидентов (одинаковые не чаще раза в 20 с, это делает Incident).
func gameWatch() {
	for _, p := range gameProblems(time.Now()) {
		kind, msg, _ := strings.Cut(p, "|")
		Incident(kind, "%s", msg)
	}
}
