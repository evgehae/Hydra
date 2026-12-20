package hydra

import (
	"context"
	"sync/atomic"
	"time"
)

var lastStallHeal atomic.Int64

// Патч 76: «зелёный, но данные не идут». Приложения шлют пакеты, а обратно почти ничего —
// два окна по 8 с подряд → переподключение (не чаще раза в 5 минут).
func (e *Engine) stallWatch(ctx context.Context, dev *attemptDev, actx context.Context, out chan<- string) {
	defer recoverLog()
	t := time.NewTicker(8 * time.Second)
	defer t.Stop()
	ps, pr := atomic.LoadInt32(&dev.sent), atomic.LoadInt32(&dev.recv)
	bad := 0
	bh := 0
	for {
		select {
		case <-ctx.Done():
			return
		case <-actx.Done():
			return
		case <-t.C:
		}
		s, r := atomic.LoadInt32(&dev.sent), atomic.LoadInt32(&dev.recv)
		ds, dr := s-ps, r-pr
		ps, pr = s, r
		if atomic.LoadInt32(&dev.active) == 1 && ds >= 30 && dr < ds/10 {
			bad++
		} else {
			bad = 0
		}
		now := time.Now().Unix()
		if atomic.LoadInt32(&dev.active) == 1 {
			gameWatch() // патч 109: сбои игр Supercell — в инциденты
		}
		// Патч 93: SYN-ACK приходят, а данных у приложений нет ни на одном адресе — два окна подряд (16 с)
		if atomic.LoadInt32(&dev.active) == 1 {
			if stuck, live := appBlackhole(); stuck >= 4 && live == 0 {
				bh++
			} else {
				bh = 0
			}
		}
		if bh >= 2 && now-lastStallHeal.Load() > 300 {
			lastStallHeal.Store(now)
			Logf("✘ чёрная дыра: приложения открывают соединения, но данные не идут (%d адресов без данных) — переподключаюсь и сбрасываю старые соединения", func() int { s, _ := appBlackhole(); return s }())
			e.guard.reset()
			select {
			case out <- "приложения открывают соединения, но данные не идут — переподключаюсь":
			default:
			}
			return
		}
		if bad >= 2 && now-lastStallHeal.Load() > 300 {
			lastStallHeal.Store(now)
			Logf("✘ застой: отправлено %d пакетов, получено %d — переподключаюсь", ds, dr)
			select {
			case out <- "данные не возвращаются (застой) — переподключаюсь":
			default:
			}
			return
		}
	}
}
