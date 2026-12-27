//go:build windows && usque

// Программа собрана без консоли, поэтому служебные команды запускаем скрыто, иначе они мигают чёрными окнами.
package main

import (
	"os"
	"os/exec"
	"path/filepath"
	"syscall"
	"unsafe"
)

func command(name string, args ...string) *exec.Cmd {
	c := exec.Command(systemTool(name), args...)
	c.SysProcAttr = &syscall.SysProcAttr{HideWindow: true, CreationFlags: 0x08000000} // CREATE_NO_WINDOW
	return c
}

// systemTool — полный путь к системной программе: на некоторых сборках (IoT LTSC) PATH неполный.
func systemTool(name string) string {
	root := os.Getenv("SystemRoot")
	if root == "" {
		root = `C:\Windows`
	}
	sys := filepath.Join(root, "System32")
	paths := []string{filepath.Join(sys, name+".exe")}
	if name == "powershell" {
		paths = []string{
			filepath.Join(sys, "WindowsPowerShell", "v1.0", "powershell.exe"),
			filepath.Join(os.Getenv("ProgramFiles"), "PowerShell", "7", "pwsh.exe"),
		}
	}
	for _, p := range paths {
		if _, err := os.Stat(p); err == nil {
			return p
		}
	}
	return name
}

// tell — сообщение об ошибке окном Windows (консоли нет).
func tell(text string) {
	_, _, _ = pMessageBox.Call(0, uintptr(unsafe.Pointer(u16(text))), uintptr(unsafe.Pointer(u16(appName))), 0x30)
}
