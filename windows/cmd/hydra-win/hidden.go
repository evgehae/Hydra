//go:build windows && usque

// Программа собрана без консоли, поэтому служебные команды запускаем скрыто, иначе они мигают чёрными окнами.
package main

import (
	"os/exec"
	"syscall"
	"unsafe"
)

func command(name string, args ...string) *exec.Cmd {
	c := exec.Command(name, args...)
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
	return c
}

// tell — сообщение об ошибке окном Windows (консоли нет).
func tell(text string) {
	_, _, _ = pMessageBox.Call(0, uintptr(unsafe.Pointer(u16(text))), uintptr(unsafe.Pointer(u16(appName))), 0x30)
}
