package hydra

import "testing"

func TestIdleSkip(t *testing.T) {
	defer SetIdle(false)
	n, run := 0, 0
	SetIdle(true)
	for i := 0; i < 9; i++ {
		if !idleSkip(&n) {
			run++
		}
	}
	if run != 3 {
		t.Fatalf("при погашенном экране из 9 тиков выполнено %d, нужно 3", run)
	}
	SetIdle(false)
	if idleSkip(&n) {
		t.Fatal("при включённом экране тики не пропускаются")
	}
}
