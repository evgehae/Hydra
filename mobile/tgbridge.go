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
