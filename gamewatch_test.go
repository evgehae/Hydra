package hydra

import (
	"strings"
	"testing"
	"time"
)

func TestGameProblems(t *testing.T) {
	flowMu.Lock()
	flowMap = map[flowKey]*flowStat{}
	ipNames = map[[4]byte]string{}
	now := time.Now()
	relay := flowKey{ip: [4]byte{81, 17, 20, 86}, port: 9339, proto: 6}
	flowMap[relay] = &flowStat{syn: 2, synack: 0, synAt: now.Add(-9 * time.Second), first: now.Add(-12 * time.Second), last: now.Add(-9 * time.Second)}
	web := flowKey{ip: [4]byte{3, 164, 230, 26}, port: 443, proto: 6}
	ipNames[web.ip] = "accounts.supercell.com"
	flowMap[web] = &flowStat{syn: 1, synack: 1, rst: 3, first: now.Add(-20 * time.Second), last: now.Add(-1 * time.Second)}
	ok := flowKey{ip: [4]byte{81, 17, 20, 82}, port: 9339, proto: 6}
	flowMap[ok] = &flowStat{syn: 1, synack: 1, txB: 5000, rxB: 90000, first: now.Add(-30 * time.Second), last: now}
	other := flowKey{ip: [4]byte{142, 250, 1, 1}, port: 443, proto: 6}
	flowMap[other] = &flowStat{syn: 1, synack: 0, synAt: now.Add(-9 * time.Second), first: now.Add(-12 * time.Second), last: now.Add(-9 * time.Second)}
	flowMu.Unlock()
	got := gameProblems(now)
	if len(got) != 2 {
		t.Fatalf("ожидалось 2 проблемных потока игр, получили %d: %v", len(got), got)
	}
	all := strings.Join(got, "\n")
	if !strings.Contains(all, "GAME_NO_ANSWER|81.17.20.86:9339") || !strings.Contains(all, "GAME_RST|accounts.supercell.com") {
		t.Fatalf("не те проблемы: %s", all)
	}
}
