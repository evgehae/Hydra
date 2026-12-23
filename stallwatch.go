package hydra

import (
	"context"
	"fmt"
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
	pbig, pdrop, perr := bigIn.Load(), outDrops.Load(), tunErrs.Load()
	flowWindow() // отметка начала первого окна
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
			w := flowWindow()
			big, drops, werr := bigIn.Load(), outDrops.Load(), tunErrs.Load()
			flightAdd(fmt.Sprintf("пакеты ↑%d ↓%d · SYN %d · данные ↑%d Б ↓%d Б · крупных ↓%d · адресов без ответа %d, живых %d · потери очереди %d, ошибки TUN %d",
				ds, dr, w.syn, w.dataOut, w.dataIn, big-pbig, w.stuck, w.live, drops-pdrop, werr-perr))
			pbig, pdrop, perr = big, drops, werr
			if kill := trapCheck(w.groups, w.dnsSilent, w.dnsOK, fmt.Sprintf("пакеты ↑%d ↓%d за 8 с", ds, dr)); len(kill) > 0 {
				e.guard.killDst(kill)
			}
			switch {
			case w.live > 0:
				bh = 0
			case w.stuck >= 3:
				bh++
			case w.syn > 0 || w.dataOut > 0:
				bh = 0
			} // тихое окно счётчик не меняет: приложения повторяют попытки раз в несколько секунд
			if bh >= 2 && now-lastStallHeal.Load() > 90 {
				lastStallHeal.Store(now)
				blackholes.Add(1)
				pctx, cancel := context.WithTimeout(actx, 12*time.Second)
				ok, note := dev.mediaPathOK(pctx, "www.youtube.com", "www.cloudflare.com")
				cancel()
				Incident("BLACKHOLE", "адресов без ответа %d; честная проверка TLS: %v (%s)\n%s", w.stuck, ok, note, FlightLog(8))
				e.guard.reset()
				select {
				case out <- "приложения открывают соединения, но данные не идут — переподключаюсь":
				default:
				}
				return
			}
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
