package hydra

import "testing"

func TestDeadVoiceIPs(t *testing.T) {
	flowMu.Lock()
	old := flowMap
	flowMap = map[flowKey]*flowStat{
		{ip: [4]byte{34, 1, 1, 1}, port: 3478, proto: 17}: {udpOut: 900},
		{ip: [4]byte{34, 1, 1, 2}, port: 3478, proto: 17}: {udpOut: 900, udpIn: 5},
		{ip: [4]byte{34, 1, 1, 3}, port: 3478, proto: 17}: {udpOut: 3},
		{ip: [4]byte{34, 1, 1, 4}, port: 9999, proto: 17}: {udpOut: 900},
	}
	flowMu.Unlock()
	defer func() { flowMu.Lock(); flowMap = old; flowMu.Unlock() }()
	if got := DeadVoiceIPs(); got != "34.1.1.1" {
		t.Fatalf("молчащий голосовой адрес: %q", got)
	}
}
