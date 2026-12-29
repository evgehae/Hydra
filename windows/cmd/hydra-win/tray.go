//go:build windows && usque

// Значок возле часов: меню и уведомления Windows. Чистые вызовы WinAPI, без сторонних библиотек.
package main

import (
	"os"
	"runtime"
	"syscall"
	"unsafe"
)

var (
	user32  = syscall.NewLazyDLL("user32.dll")
	shell32 = syscall.NewLazyDLL("shell32.dll")

	pRegisterClassEx  = user32.NewProc("RegisterClassExW")
	pCreateWindowEx   = user32.NewProc("CreateWindowExW")
	pDefWindowProc    = user32.NewProc("DefWindowProcW")
	pGetMessage       = user32.NewProc("GetMessageW")
	pDispatchMessage  = user32.NewProc("DispatchMessageW")
	pCreatePopupMenu  = user32.NewProc("CreatePopupMenu")
	pAppendMenu       = user32.NewProc("AppendMenuW")
	pTrackPopupMenu   = user32.NewProc("TrackPopupMenu")
	pDestroyMenu      = user32.NewProc("DestroyMenu")
	pGetCursorPos     = user32.NewProc("GetCursorPos")
	pSetForeground    = user32.NewProc("SetForegroundWindow")
	pSetWindowPos     = user32.NewProc("SetWindowPos")
	pRegisterMessage  = user32.NewProc("RegisterWindowMessageW")
	pMessageFilter    = user32.NewProc("ChangeWindowMessageFilterEx")
	pFindWindow       = user32.NewProc("FindWindowW")
	pShowWindow       = user32.NewProc("ShowWindow")
	pMessageBox       = user32.NewProc("MessageBoxW")
	pShellNotifyIcon  = shell32.NewProc("Shell_NotifyIconW")
	pExtractIconEx    = shell32.NewProc("ExtractIconExW")
)

const trayMsg = 0x8001 // WM_APP+1

type wndClassEx struct {
	size, style                        uint32
	wndProc                            uintptr
	clsExtra, wndExtra                 int32
	instance, icon, cursor, background uintptr
	menuName, className                *uint16
	iconSm                             uintptr
}

type winMsg struct {
	hwnd           uintptr
	message        uint32
	wParam, lParam uintptr
	time           uint32
	x, y           int32
	private        uint32
}

type notifyIconData struct {
	size             uint32
	wnd              uintptr
	id, flags, msg   uint32
	icon             uintptr
	tip              [128]uint16
	state, stateMask uint32
	info             [256]uint16
	version          uint32
	infoTitle        [64]uint16
	infoFlags        uint32
	guid             [16]byte
	balloonIcon      uintptr
}

type trayItem struct {
	title string // пустая строка — разделитель
	do    func()
}

var (
	trayData  notifyIconData
	trayReady = make(chan struct{})
)

func u16(s string) *uint16 {
	p, _ := syscall.UTF16PtrFromString(s)
	return p
}

func fill(dst []uint16, s string) {
	src, _ := syscall.UTF16FromString(s)
	n := copy(dst[:len(dst)-1], src)
	dst[n] = 0
}

func trayCall(action uintptr, d notifyIconData) {
	_, _, _ = pShellNotifyIcon.Call(action, uintptr(unsafe.Pointer(&d)))
}

// startTray показывает значок; items вызывается при каждом открытии меню (пункты зависят от состояния).
func startTray(open func(), items func() []trayItem) {
	go func() {
		runtime.LockOSThread() // окно и его сообщения живут в одном потоке
		class := u16("WarpClaudeTray")
		taskbarCreated, _, _ := pRegisterMessage.Call(uintptr(unsafe.Pointer(u16("TaskbarCreated"))))
		proc := syscall.NewCallback(func(hwnd, msg, wParam, lParam uintptr) uintptr {
			switch {
			case msg == trayMsg && lParam&0xffff == 0x202: // левая кнопка
				go open()
				return 0
			case msg == trayMsg && lParam&0xffff == 0x205: // правая кнопка: меню
				list := items()
				menu, _, _ := pCreatePopupMenu.Call()
				for i, it := range list {
					if it.title == "" {
						_, _, _ = pAppendMenu.Call(menu, 0x800, 0, 0)
						continue
					}
					_, _, _ = pAppendMenu.Call(menu, 0, uintptr(i+1), uintptr(unsafe.Pointer(u16(it.title))))
				}
				var pt struct{ x, y int32 }
				_, _, _ = pGetCursorPos.Call(uintptr(unsafe.Pointer(&pt)))
				_, _, _ = pSetForeground.Call(hwnd)
				id, _, _ := pTrackPopupMenu.Call(menu, 0x100|0x80, uintptr(pt.x), uintptr(pt.y), 0, hwnd, 0)
				_, _, _ = pDestroyMenu.Call(menu)
				if id > 0 && int(id) <= len(list) {
					go list[id-1].do()
				}
				return 0
			case msg == taskbarCreated: // проводник перезапустился: вернуть значок
				trayCall(0, trayData)
				return 0
			}
			r, _, _ := pDefWindowProc.Call(hwnd, msg, wParam, lParam)
			return r
		})
		wc := wndClassEx{wndProc: proc, className: class}
		wc.size = uint32(unsafe.Sizeof(wc))
		_, _, _ = pRegisterClassEx.Call(uintptr(unsafe.Pointer(&wc)))
		hwnd, _, _ := pCreateWindowEx.Call(0, uintptr(unsafe.Pointer(class)), uintptr(unsafe.Pointer(u16("WARP Claude tray"))), 0, 0, 0, 0, 0, 0, 0, 0, 0)
		// программа с правами администратора: разрешаем сообщения от обычного проводника
		_, _, _ = pMessageFilter.Call(hwnd, trayMsg, 1, 0)
		_, _, _ = pMessageFilter.Call(hwnd, taskbarCreated, 1, 0)
		var icon uintptr
		if exe, err := os.Executable(); err == nil {
			_, _, _ = pExtractIconEx.Call(uintptr(unsafe.Pointer(u16(exe))), 0, 0, uintptr(unsafe.Pointer(&icon)), 1)
		}
		trayData = notifyIconData{wnd: hwnd, id: 1, flags: 1 | 2 | 4, msg: trayMsg, icon: icon}
		trayData.size = uint32(unsafe.Sizeof(trayData))
		fill(trayData.tip[:], appName)
		trayCall(0, trayData)
		close(trayReady)
		var m winMsg
		for {
			r, _, _ := pGetMessage.Call(uintptr(unsafe.Pointer(&m)), 0, 0, 0)
			if int32(r) <= 0 {
				return
			}
			_, _, _ = pDispatchMessage.Call(uintptr(unsafe.Pointer(&m)))
		}
	}()
	<-trayReady
}

func trayTip(text string) {
	d := trayData
	d.flags = 4
	fill(d.tip[:], text)
	trayData.tip = d.tip
	trayCall(1, d)
}

func notify(title, text string) {
	d := trayData
	d.flags = 0x10
	fill(d.infoTitle[:], title)
	fill(d.info[:], text)
	d.infoFlags = 4 // со значком программы
	d.balloonIcon = d.icon
	trayCall(1, d)
}

func trayRemove() { trayCall(2, trayData) }

// focusWindow поднимает уже открытое окно управления.
func focusWindow() bool {
	h, _, _ := pFindWindow.Call(0, uintptr(unsafe.Pointer(u16(appName))))
	if h == 0 {
		return false
	}
	_, _, _ = pShowWindow.Call(h, 9) // SW_RESTORE
	_, _, _ = pSetForeground.Call(h)
	return true
}

// ask — вопрос «Да / Нет».
func ask(text string) bool {
	r, _, _ := pMessageBox.Call(0, uintptr(unsafe.Pointer(u16(text))), uintptr(unsafe.Pointer(u16(appName))), 4|0x20)
	return r == 6
}
