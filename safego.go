package hydra

import "runtime/debug"

// recoverLog — защита горутин от паники (Патч 54): паника в фоновой проверке не должна валить весь процесс.
// Использовать первой строкой горутины: defer recoverLog().
func recoverLog() {
	if r := recover(); r != nil {
		Logf("⚠ паника в горутине перехвачена: %v\n%s", r, debug.Stack())
	}
}
