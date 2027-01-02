//go:build !usque

package mobile

import hydra "hydra/core"

// vpnMem есть и в сборке с движком (там он заполняется), чтобы общий код мог на него ссылаться.
var vpnMem *hydra.Memory

// Сборка без клиента MASQUE (без тега usque): подключение недоступно.

func StartTunnel(dir string, tunFd int) string {
	return "сборка без движка MASQUE (нет тега usque)"
}

func StopTunnel() {}

// ProbeSlot без движка недоступен.
func ProbeSlot(dir, id, spec string, timeoutSec int) string { return "0|0|0|0|||нет движка (сборка без тега usque)" }

func EngineStatus() string { return "off||||" }


func SpeedTest() string { return "туннель не подключён" }

// RelayCheck — заглушка (патч 85).
func RelayCheck(ip, sni string) string { return "down" }

// TgTunnelState — заглушка (патч 99).
func TgTunnelState() string { return "off" }

func TrapCount() int64    { return 0 }
func TrapSummary() string { return "" }
func TrapNote(msg string)  {}
func SetBlockList(text string) int { return 0 }
func AINames() string          { return "" }
func AdReport() string         { return "" }
func AdWatch(v bool)           {}
func DeadVoiceIPs() string     { return "" }
func SetIdle(v bool)      {}
func SetTrapHeal(v bool)  {}

func TunnelPost(ip, host, path, body string) string { return "туннель не поднят" }
