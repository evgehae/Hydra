package hydra

import (
	"testing"
	"time"
)

func TestTrapFiresOnceAndRecovers(t *testing.T) {
	trapMap = map[string]*trapState{}
	start := TrapCount()
	bad := map[string]*trapGroup{"YouTube": {stuck: 1}, "Telegram": {live: 1}}
	for i := 0; i < 5; i++ {
		trapCheck(bad, 0, 0, "")
	}
	if TrapCount()-start != 1 {
		t.Fatalf("ожидалось одно срабатывание, было %d", TrapCount()-start)
	}
	trapCheck(map[string]*trapGroup{"YouTube": {live: 1}}, 0, 0, "")
	if trapMap["YouTube"] != nil {
		t.Fatal("после ответа состояние должно сброситься")
	}
}

func TestTrapHealsOnlySickService(t *testing.T) {
	trapMap = map[string]*trapState{}
	SetTrapHeal(true)
	defer SetTrapHeal(false)
	sick := [4]byte{1, 2, 3, 4}
	g := map[string]*trapGroup{"YouTube": {stuck: 1, ips: [][4]byte{sick}}, "Claude": {live: 1}}
	var kill [][4]byte
	for i := 0; i < 4; i++ {
		kill = append(kill, trapCheck(g, 0, 0, "")...)
	}
	if len(kill) != 1 || kill[0] != sick {
		t.Fatalf("ожидался один сброс больного адреса: %v", kill)
	}
	guard := &staleGuard{}
	guard.killDst(kill)
	p := make([]byte, 40)
	p[0], p[9], p[32], p[33] = 0x45, 6, 0x50, 0x10
	p[3] = 40
	copy(p[16:20], sick[:])
	if guard.check(p) == nil {
		t.Fatal("старое соединение больного сервиса должно сбрасываться")
	}
	p[19] = 9
	if r := guard.killed(p, 20, time.Now()); r != nil {
		t.Fatal("чужие адреса не трогаем")
	}
}
