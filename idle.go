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
func idleSkip(n *int) bool {
	if !idle.Load() {
		*n = 0
		return false
	}
	*n++
	return *n%idleEvery != 0
}
