package hydra

import (
	"testing"
	"time"
)

func TestAppBlackhole(t *testing.T) {
	flowMu.Lock()
	flowMap = map[flowKey]*flowStat{}
	ipNames = map[[4]byte]string{}
	now := time.Now()
	for i := 0; i < 5; i++ { // пять адресов: SYN-ACK есть, приложение отправило запрос, ответа нет
		k := flowKey{ip: [4]byte{142, 250, 1, byte(i)}, port: 443, proto: 6}
		flowMap[k] = &flowStat{syn: 1, synack: 1, txB: 700, rxB: 0, first: now.Add(-10 * time.Second), last: now.Add(-3 * time.Second)}
	}
	// Telegram не считается
	flowMap[flowKey{ip: [4]byte{149, 154, 167, 51}, port: 443, proto: 6}] = &flowStat{syn: 1, synack: 1, txB: 4000, first: now.Add(-10 * time.Second), last: now}
	flowMu.Unlock()
	if s, l := appBlackhole(); s != 5 || l != 0 {
		t.Fatalf("ожидалось 5 зависших и 0 живых, получили %d и %d", s, l)
	}
	// одно живое соединение с данными снимает тревогу (live > 0 проверяет вызывающий код)
	flowMu.Lock()
	flowMap[flowKey{ip: [4]byte{1, 1, 1, 1}, port: 443, proto: 6}] = &flowStat{syn: 1, synack: 1, txB: 900, rxB: 90000, first: now.Add(-10 * time.Second), last: now}
	flowMu.Unlock()
	if _, l := appBlackhole(); l != 1 {
		t.Fatalf("живых должно быть 1, получили %d", l)
	}
}
