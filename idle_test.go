package hydra

import "testing"

func TestIdleSkip(t *testing.T) {
	defer SetIdle(false)
	n, run := 0, 0
	SetIdle(true)
	for i := 0; i < 9; i++ {
		if !idleSkip(&n, false) {
			run++
		}
	}
	if run != 3 {
		t.Fatalf("при погашенном экране из 9 тиков выполнено %d, нужно 3", run)
	}
	for i := 0; i < 4; i++ {
		if idleSkip(&n, true) {
			t.Fatal("при сбое или трафике тики не пропускаются и с погашенным экраном")
		}
	}
	var seen int64
	if !idleTraffic(10000, &seen) || idleTraffic(10500, &seen) {
		t.Fatal("трафик: большой прирост виден, мелкий — нет")
	}
	SetIdle(false)
	if idleSkip(&n, false) {
		t.Fatal("при включённом экране тики не пропускаются")
	}
}

func TestScreenWake(t *testing.T) {
	select {
	case <-screenWake:
	default:
	}
	SetIdle(false)
	if len(screenWake) != 0 {
		t.Fatal("без гашения экрана будить некого")
	}
	SetIdle(true)
	SetIdle(false)
	if len(screenWake) != 1 {
		t.Fatal("включение экрана должно будить ожидание сети")
	}
	<-screenWake
}
