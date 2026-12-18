package hydra

import (
	"runtime/debug"
	"strings"
)

// recoverLog — защита горутин от паники (Патч 54): паника в фоновой проверке не должна валить весь процесс.
// Использовать первой строкой горутины: defer recoverLog().
func recoverLog() {
	if r := recover(); r != nil {
		st := strings.Split(string(debug.Stack()), "\n")
		if len(st) > 16 {
			st = st[:16]
		}
		Incident("PANIC", "паника в горутине перехвачена: %v ⏎ %s", r, strings.Join(st, " ⏎ "))
	}
}
