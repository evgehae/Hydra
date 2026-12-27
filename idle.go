package hydra

import "sync/atomic"

// Патч 141: при погашенном экране пробы живости туннеля идут реже — Android убивает фоновые процессы за расход
// процессора (отчёт 27.12: «EXCESSIVE CPU USAGE» трижды).
var idle atomic.Bool

// idleEvery — при погашенном экране выполняется один тик монитора из стольких.
const idleEvery = 3

// SetIdle включает экономный режим (экран погашен).
func SetIdle(v bool) { idle.Store(v) }

// idleSkip — пропустить ли этот тик монитора; n считает тики вызывающего.
// Патч 142: busy (есть неудачная проба или идёт трафик приложений) — проверяем в полном темпе, лечение не откладывается.
func idleSkip(n *int, busy bool) bool {
	if !idle.Load() || busy {
		*n = 0
		return false
	}
	*n++
	return *n%idleEvery != 0
}

// idleTraffic — шёл ли трафик приложений с прошлого тика (больше 2 КБ: мелкий фоновый шум не в счёт).
func idleTraffic(total int64, seen *int64) bool {
	moved := total-*seen > 2048
	*seen = total
	return moved
}
