package hydra

import "testing"

func TestFlowWindow(t *testing.T) {
	flowMu.Lock()
	flowMap = map[flowKey]*flowStat{}
	ipNames = map[[4]byte]string{}
	// адреса, которые раньше отдавали много данных: прежний детектор считал их живыми навсегда
	for i := 0; i < 4; i++ {
		k := flowKey{ip: [4]byte{142, 250, 1, byte(i)}, port: 443, proto: 6}
		flowMap[k] = &flowStat{synack: 1, rxB: 90000, dataIn: 80000, mRx: 90000, mIn: 80000, dataOut: 700, syn: 3}
	}
	flowMu.Unlock()
	if w := flowWindow(); w.stuck != 4 || w.live != 0 {
		t.Fatalf("ожидалось 4 зависших и 0 живых: %+v", w)
	}
	if w := flowWindow(); w.stuck != 0 {
		t.Fatalf("тихое окно не должно давать зависших: %+v", w)
	}
}
