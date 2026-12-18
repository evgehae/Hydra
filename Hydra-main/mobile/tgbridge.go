package mobile

import hydra "hydra/core"

// StartTGBridge запускает мост Telegram; пустая строка — успех, иначе текст ошибки.
func StartTGBridge(secret string) string {
	if err := hydra.StartTGBridge(secret); err != nil {
		return err.Error()
	}
	return ""
}

// StopTGBridge останавливает мост Telegram.
func StopTGBridge() { hydra.StopTGBridge() }

// SetTGBridgeMode: "through" | "ws_only" | "auto".
func SetTGBridgeMode(mode string) { hydra.SetTGBridgeMode(mode) }

// TGBridgeStatus — строка статуса для UI.
func TGBridgeStatus() string { return hydra.TGBridgeStatus() }

// TGBridgePortActual — порт, на котором слушает мост (0 = выключен).
func TGBridgePortActual() int { return hydra.TGBridgePortActual() }

// TGBridgeBinder — Android передаёт реализацию, которая привязывает fd к VPN Network.
type TGBridgeBinder interface {
	BindFd(fd int32) bool
}

var tgbBinder TGBridgeBinder

// SetTGBridgeBinder регистрирует привязку исходящих сокетов моста к VPN.
func SetTGBridgeBinder(b TGBridgeBinder) {
	tgbBinder = b
	if b == nil {
		hydra.TGBBindFD = nil
		return
	}
	hydra.TGBBindFD = func(fd int) bool {
		return tgbBinder.BindFd(int32(fd))
	}
}

// Патч 75: имена без аббревиатур в начале — одинаково видны из Kotlin.
func BridgeStart(secret string) string { return StartTGBridge(secret) }
func BridgePort() int                  { return hydra.TGBridgePortActual() }
func BridgeState() string              { return hydra.TGBridgeStatus() }
