package hydra

import (
	"fmt"
	"sort"
	"strings"
)

// Патч 157: голосовой режим ИИ и звонки идут по UDP на порты STUN/TURN. Если через туннель оттуда не
// приходит ничего (30.12: 34.186.249.240:3478 — ушло 974 пакета, вернулось 0), такой адрес приложение
// пустит мимо туннеля.

func voicePort(p uint16) bool { return p == 3478 || p == 5349 || p == 19302 }

const voiceDeadOut = 20 // столько пакетов без единого ответа — это уже не случайность

// DeadVoiceIPs — адреса через запятую, пустая строка, если всё отвечает.
func DeadVoiceIPs() string {
	flowMu.Lock()
	defer flowMu.Unlock()
	seen := map[string]bool{}
	for k, f := range flowMap {
		if k.proto == 17 && voicePort(k.port) && f.udpIn == 0 && f.udpOut >= voiceDeadOut {
			seen[fmt.Sprintf("%d.%d.%d.%d", k.ip[0], k.ip[1], k.ip[2], k.ip[3])] = true
		}
	}
	out := make([]string, 0, len(seen))
	for ip := range seen {
		out = append(out, ip)
	}
	sort.Strings(out)
	return strings.Join(out, ",")
}
