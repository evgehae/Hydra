//go:build windows && usque

// Всё «настольное»: скрытая консоль, установка из одного exe, автозапуск.
package main

import (
	"bytes"
	_ "embed"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"strings"
	"syscall"
	"time"

	"golang.org/x/sys/windows"
)

//go:embed wintun.dll
var wintunDLL []byte

//go:embed icon.png
var iconPNG []byte

const appName = "WARP Claude"

var consoleShown = true

// showConsole прячет или показывает чёрное окно. Дочерние netsh и т.п. наследуют эту же консоль и не мигают.
func showConsole(show bool) {
	hwnd, _, _ := syscall.NewLazyDLL("kernel32.dll").NewProc("GetConsoleWindow").Call()
	if hwnd == 0 {
		return
	}
	cmd := uintptr(0) // SW_HIDE
	if show {
		cmd = 5 // SW_SHOW
	}
	_, _, _ = syscall.NewLazyDLL("user32.dll").NewProc("ShowWindow").Call(hwnd, cmd)
	consoleShown = show
}

func psq(s string) string { return "'" + strings.ReplaceAll(s, "'", "''") + "'" }

func powershell(script string) error {
	return command("powershell", "-NoProfile", "-Command", "$ErrorActionPreference='Stop'; "+script).Run()
}

func urlFile() string { return filepath.Join(dataDir(), "ui.url") }

// runningURL — адрес окна уже запущенной копии (пусто, если её нет).
func runningURL() string {
	b, err := os.ReadFile(urlFile())
	if err != nil {
		return ""
	}
	u := string(b)
	c := &http.Client{Timeout: time.Second}
	r, err := c.Get(strings.Replace(u, "/?", "/state?", 1))
	if err != nil {
		return ""
	}
	r.Body.Close()
	if r.StatusCode != http.StatusOK {
		return ""
	}
	return u
}

// ensureDLL кладёт библиотеку wintun рядом с программой (она вшита в exe).
func ensureDLL(dir string) error {
	p := filepath.Join(dir, "wintun.dll")
	if b, err := os.ReadFile(p); err == nil && bytes.Equal(b, wintunDLL) {
		return nil
	}
	return os.WriteFile(p, wintunDLL, 0o644)
}

// install: запущенный из любого места exe копирует себя в Program Files, делает ярлыки и запускает установленную копию.
// Возвращает true, если дальше работать должна она.
func install(exe string) (bool, error) {
	dir := filepath.Join(os.Getenv("ProgramFiles"), appName)
	target := filepath.Join(dir, appName+".exe")
	if strings.EqualFold(exe, target) {
		return false, ensureDLL(dir)
	}
	if u := runningURL(); u != "" { // обновление: просим старую копию выйти
		if r, err := http.Post(strings.Replace(u, "/?", "/quit?", 1), "text/plain", nil); err == nil {
			r.Body.Close()
		}
		time.Sleep(3 * time.Second)
	}
	b, err := os.ReadFile(exe)
	if err != nil {
		return false, err
	}
	if err := os.MkdirAll(dir, 0o755); err != nil {
		return false, err
	}
	err = os.WriteFile(target, b, 0o755)
	for i := 0; i < 20 && err != nil; i++ { // старая копия ещё закрывается
		time.Sleep(time.Second)
		err = os.WriteFile(target, b, 0o755)
	}
	if err != nil {
		return false, err
	}
	if err := ensureDLL(dir); err != nil {
		return false, err
	}
	_ = powershell("$w=New-Object -ComObject WScript.Shell; foreach($d in @([Environment]::GetFolderPath('Desktop'),[Environment]::GetFolderPath('Programs'))){$l=$w.CreateShortcut((Join-Path $d '" + appName + ".lnk')); $l.TargetPath=" + psq(target) + "; $l.WorkingDirectory=" + psq(dir) + "; $l.Save()}")
	register(target)
	return true, exec.Command(target, append([]string{"up"}, connectArg()...)...).Start()
}

// connectArg передаёт установленной копии просьбу сразу подключиться (после обновления).
func connectArg() []string {
	for _, a := range os.Args[1:] {
		if a == "--connect" {
			return []string{a}
		}
	}
	return nil
}

func autostartOn() bool { return command("schtasks", "/query", "/tn", appName).Run() == nil }

// setAutostart: задача планировщика с правами администратора (обычный автозапуск их не даёт).
func setAutostart(on bool) error {
	if !on {
		return command("schtasks", "/delete", "/tn", appName, "/f").Run()
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	return autostartTask(exe)
}

func autostartTask(exe string) error {
	return powershell(`$u="$env:USERDOMAIN\$env:USERNAME"; ` +
		"$a=New-ScheduledTaskAction -Execute " + psq(exe) + " -Argument 'up --hidden'; " +
		"$t=New-ScheduledTaskTrigger -AtLogOn -User $u; " +
		"$p=New-ScheduledTaskPrincipal -UserId $u -LogonType Interactive -RunLevel Highest; " +
		"$s=New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero); " +
		"Register-ScheduledTask -TaskName '" + appName + "' -Action $a -Trigger $t -Principal $p -Settings $s -Force")
}

const uninstallKey = `HKLM\SOFTWARE\Microsoft\Windows\CurrentVersion\Uninstall\WARPClaude`

// register — запись в «Приложения и возможности», чтобы программу можно было удалить как обычную.
// При первой установке включает и автозапуск.
func register(target string) {
	first := command("reg", "query", uninstallKey).Run() != nil
	for name, value := range map[string]string{
		"DisplayName": appName, "DisplayVersion": strings.Fields(version)[0], "Publisher": appName,
		"DisplayIcon": target, "InstallLocation": filepath.Dir(target), "UninstallString": `"` + target + `" uninstall`,
	} {
		_ = command("reg", "add", uninstallKey, "/v", name, "/d", value, "/f").Run()
	}
	if first {
		_ = autostartTask(target)
	}
}

func uninstall() int {
	showConsole(false)
	exe, err := os.Executable()
	if err != nil {
		return 2
	}
	if !windows.GetCurrentProcessToken().IsElevated() {
		_ = command("powershell", "-NoProfile", "-Command", "Start-Process -FilePath "+psq(exe)+" -ArgumentList 'uninstall' -Verb RunAs").Run()
		return 0
	}
	if !ask("Удалить WARP Claude?") {
		return 0
	}
	if u := runningURL(); u != "" {
		if r, err := http.Post(strings.Replace(u, "/?", "/quit?", 1), "text/plain", nil); err == nil {
			r.Body.Close()
		}
		time.Sleep(3 * time.Second)
	}
	_ = setAutostart(false)
	_ = powershell("foreach($d in @([Environment]::GetFolderPath('Desktop'),[Environment]::GetFolderPath('Programs'))){Remove-Item -Force -ErrorAction SilentlyContinue (Join-Path $d '" + appName + ".lnk')}")
	_ = command("reg", "delete", uninstallKey, "/f").Run()
	dir := filepath.Join(os.Getenv("ProgramFiles"), appName)
	// свой exe удалить можно только после выхода
	later := "Start-Sleep 3; Remove-Item -Recurse -Force " + psq(dir)
	_ = powershell("Start-Process -FilePath " + psq(systemTool("powershell")) + " -WindowStyle Hidden -ArgumentList '-NoProfile','-Command'," + psq(later))
	return 0
}
