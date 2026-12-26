package mobile

import (
	"sync"

	hydra "hydra/core"
)

var (
	chainMu   sync.Mutex
	chainConf string
)

// SetChain — .conf внутреннего WireGuard («двойной VPN»); пустая строка выключает. Действует со следующего запуска.
func SetChain(conf string) {
	chainMu.Lock()
	chainConf = conf
	chainMu.Unlock()
}

func currentChain() string {
	chainMu.Lock()
	defer chainMu.Unlock()
	return chainConf
}

// CheckChain возвращает пустую строку, если .conf годится, иначе что в нём не так.
func CheckChain(conf string) string {
	if _, err := hydra.ParseWGConfig(conf); err != nil {
		return err.Error()
	}
	return ""
}
