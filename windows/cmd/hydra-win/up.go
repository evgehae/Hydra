//go:build windows && usque

// Общее для карты wintun «Hydra»: обёртка пакетного интерфейса, netsh и команда cleanup.
package main

import (
	"net"
	"os"
	"os/exec"
	"sync"

	hydra "hydra/core"

	"golang.zx2c4.com/wireguard/tun"
)

const ifName = "Hydra"

// официальные сети Telegram (core.telegram.org/resources/cidr.txt)
var telegramNets = []string{
	"91.105.192.0/23", "91.108.4.0/22", "91.108.8.0/22", "91.108.12.0/22", "91.108.16.0/22",
	"91.108.20.0/22", "91.108.56.0/22", "95.161.64.0/20", "149.154.160.0/20", "185.76.151.0/24",
}

// проверены probe на этом компьютере: с них начинаем
var provenIDs = []string{"h2/162.159.198.2/std", "wg/8.6.112.0:2408/s3"}

// winTun переводит пакетный интерфейс wireguard-go (пачками) в «один пакет за Read/Write», как ждёт движок.
type winTun struct {
	dev   tun.Device
	rmu   sync.Mutex
	rbuf  [][]byte
	sizes []int
	once  sync.Once
}

func (t *winTun) Read(p []byte) (int, error) {
	t.rmu.Lock()
	defer t.rmu.Unlock()
	for {
		n, err := t.dev.Read(t.rbuf, t.sizes, 0)
		if err != nil {
			return 0, err
		}
		if n > 0 && t.sizes[0] > 0 {
			return copy(p, t.rbuf[0][:t.sizes[0]]), nil
		}
	}
}

func (t *winTun) Write(p []byte) (int, error) {
	if _, err := t.dev.Write([][]byte{p}, 0); err != nil {
		return 0, err
	}
	return len(p), nil
}

func (t *winTun) Close() error {
	var err error
	t.once.Do(func() { err = t.dev.Close() })
	return err
}

func netsh(args ...string) error {
	return exec.Command("netsh", append([]string{"interface", "ipv4"}, args...)...).Run()
}

func cleanup() int {
	if gw, err := defaultGateway(); err == nil {
		removeDirect(gw, warpNets)
	}
	if _, err := net.InterfaceByName(ifName); err != nil {
		os.Stdout.WriteString("Карты Hydra в системе нет: убирать нечего.\n")
		return 0
	}
	for _, p := range telegramNets {
		_ = netsh("delete", "route", "prefix="+p, "interface="+ifName)
	}
	os.Stdout.WriteString("Маршруты Telegram удалены. Если hydra-win ещё запущена, закрой её окно: карта исчезнет сама.\n")
	return 0
}

// upStrategies: сначала проверенные входы, затем остальные MASQUE и WireGuard по очереди.
func upStrategies(acc, macc *hydra.Account) []hydra.Strategy {
	all := mixStrategies(hydra.WGStrategies(acc))
	if macc != nil {
		all = alternate(masqueList(macc), all)
	}
	var first, rest []hydra.Strategy
	for _, id := range provenIDs {
		for _, s := range all {
			if s.ID == id {
				first = append(first, s)
			}
		}
	}
	for _, s := range all {
		if s.ID != provenIDs[0] && s.ID != provenIDs[1] {
			rest = append(rest, s)
		}
	}
	return append(first, rest...)
}

