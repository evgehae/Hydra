//go:build usque

package hydra

import (
	"context"
	"fmt"
	"io"
	"net"
	"strings"

	"golang.zx2c4.com/wireguard/conn"
	"golang.zx2c4.com/wireguard/device"
	"golang.zx2c4.com/wireguard/tun"
)

// StartChain поднимает внутренний WireGuard поверх основного туннеля. Возвращает замену TUN для движка.
func StartChain(ctx context.Context, rw io.ReadWriteCloser, src net.IP, conf string) (*Chain, error) {
	acc, err := ParseWGConfig(conf)
	if err != nil {
		return nil, err
	}
	c, err := NewChain(rw, src, acc.EndpointV4)
	if err != nil {
		return nil, err
	}
	uapi, err := WGUAPI(acc, c.RelayAddr())
	if err != nil {
		c.relay.Close()
		return nil, err
	}
	mt := &memTun{dev: c.Apps(), mtu: chainMTU, events: make(chan tun.Event, 4)}
	if a4 := net.ParseIP(strings.Split(acc.AddrV4, "/")[0]).To4(); a4 != nil {
		mt.wgAddr = []byte(a4)
	}
	logger := &device.Logger{
		Verbosef: func(format string, args ...any) {
			if l := fmt.Sprintf(format, args...); strings.Contains(l, "andshake") && !strings.Contains(l, "Routine:") {
				Logf("   двойной VPN: %s", l)
			}
		},
		Errorf: func(format string, args ...any) { Logf("   двойной VPN ✘ %s", fmt.Sprintf(format, args...)) },
	}
	d := device.NewDevice(mt, conn.NewDefaultBind(), logger)
	if err := d.IpcSet(uapi); err != nil {
		d.Close()
		c.relay.Close()
		return nil, err
	}
	if err := d.Up(); err != nil {
		d.Close()
		c.relay.Close()
		return nil, err
	}
	Logf("🔗 двойной VPN: приложения выходят через %s", acc.EndpointV4)
	go func() {
		<-ctx.Done()
		d.Close()
	}()
	return c, nil
}
