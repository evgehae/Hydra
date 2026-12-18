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

// TGTunnelStatus — заглушка (патч 99).
func TGTunnelStatus() string { return "off" }
