//go:build usque

package hydra

import (
	"context"
	"encoding/base64"
	"strconv"
	"strings"
	"time"

	"golang.zx2c4.com/wireguard/device"
)

// Патч 44: слежение за сессией WireGuard.
//
// В отчёте 194353 (МТС, сотовая) туннель «жил» 3–5 минут и потом переставал отвечать («проба без ответа»,
// «рукопожатие есть, данных нет»), а перерукопожатий по расписанию (раз в ~2 минуты) в журнале не было:
// новое рукопожатие случалось только когда приходил очередной пакет после тишины. Здесь раз в 20 секунд смотрим возраст
// последнего рукопожатия; если он больше 100 с — инициируем новое рукопожатие заранее, пока ключи ещё живы
// (они действуют 180 с), и пишем в журнал состояние сессии, чтобы в отчёте было видно, что происходит.
func wgSessionWatch(ctx context.Context, d *device.Device, peerPubB64 string) {
	defer recoverLog()
	raw, err := base64.StdEncoding.DecodeString(strings.TrimSpace(peerPubB64))
	if err != nil || len(raw) != 32 {
		return
	}
	var pk device.NoisePublicKey
	copy(pk[:], raw)
	t := time.NewTicker(20 * time.Second)
	defer t.Stop()
	var lastLog time.Time
	for {
		select {
		case <-ctx.Done():
			return
		case <-t.C:
		}
		dump, derr := d.IpcGet()
		if derr != nil {
			continue
		}
		var hs, rx, tx int64
		for _, ln := range strings.Split(dump, "\n") {
			k, v, ok := strings.Cut(ln, "=")
			if !ok {
				continue
			}
			switch k {
			case "last_handshake_time_sec":
				hs, _ = strconv.ParseInt(strings.TrimSpace(v), 10, 64)
			case "rx_bytes":
				rx, _ = strconv.ParseInt(strings.TrimSpace(v), 10, 64)
			case "tx_bytes":
				tx, _ = strconv.ParseInt(strings.TrimSpace(v), 10, 64)
			}
		}
		if hs == 0 {
			continue
		}
		age := time.Since(time.Unix(hs, 0))
		if time.Since(lastLog) >= 90*time.Second {
			lastLog = time.Now()
			Logf("   wg: сессия: последнее рукопожатие %d с назад, принято %d КБ, отправлено %d КБ", int(age.Seconds()), rx/1024, tx/1024)
		}
		if age > 100*time.Second {
			if p := d.LookupPeer(pk); p != nil {
				Logf("   wg: рукопожатию %d с — обновляю сессию заранее (ключи живут 180 с)", int(age.Seconds()))
				_ = p.SendHandshakeInitiation(false)
			}
		}
	}
}
