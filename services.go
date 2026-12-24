package hydra

import (
	"context"
	"fmt"
	"net"
	"strings"
	"time"
)

var serviceTargets = []struct {
	name, ip string
	port     uint16
}{
	{"Telegram DC2", "149.154.167.51", 443},
	{"Telegram DC1/3", "149.154.175.50", 443},
	{"Telegram DC4", "149.154.167.91", 443},
	{"Telegram DC5", "91.108.56.130", 443},
	{"Google", "8.8.8.8", 443},
	{"Cloudflare", "1.1.1.1", 443},
	{"GitHub", "140.82.121.4", 443},
}

// Сервисы, у которых нет постоянных адресов: адрес берём по имени.
var serviceNames = []struct{ name, host string }{
	{"YouTube", "www.youtube.com"},
	// Медиа-путь: без него лента/ролики часто серые при «живом» www
	{"Медиа YouTube (googlevideo)", "redirector.googlevideo.com"},
	{"Медиа YouTube (ytimg)", "i.ytimg.com"},
	// Патч 70: Telegram «по-настоящему» — TLS до API/Web, не только SYN к DC
	{"Telegram API", "api.telegram.org"},
	{"Telegram Web", "web.telegram.org"},
	{"WhatsApp", "web.whatsapp.com"},
	{"Instagram", "www.instagram.com"},
	{"Discord", "discord.com"},
}

// resolveV4 возвращает первый IPv4-адрес имени.
// Сначала пробует настоящий DoH (не зависит от DNS оператора), потом обычный резолвер.
func resolveV4(ctx context.Context, host string) (net.IP, error) {
	return ResolveA(ctx, host)
}

// ServiceCheck проверяет через действующий туннель, проходит ли TCP до популярных сервисов
// (SYN-ACK от самого сервиса). Помогает отличить «туннель не пускает» от «сервис режет этот дата-центр».
// YouTube: www + googlevideo + ytimg. Падение медиа-хостов = видео через этот путь, скорее всего, не смотрится.
// Это TCP через туннель (SYN-ACK), не полный HTTP Range — сильнее обычного ping, без root.
func (e *Engine) ServiceCheck(ctx context.Context) string {
	d, _ := e.active.Load().(*attemptDev)
	st := e.Status()
	if d == nil || st.State != "up" {
		return "туннель сейчас не подключён: проверять нечего\n"
	}
	// Патч 60: проверки не должны идти параллельно (кнопка в «Диагностике» + фоновая) — они делят очередь проб на 16 мест
	if !e.svcMu.TryLock() {
		return "проверка сервисов уже выполняется — повтори через несколько секунд\n"
	}
	defer e.svcMu.Unlock()
	// и не должны жить дольше туннеля: после STOP/START старая проверка гоняла пробы в мёртвую карту, получала «0 из 13»
	// и штрафовала хорошую стратегию на 4 минуты — из-за этого после перезапусков выбирались худшие пути
	cctx, cancel := context.WithCancel(ctx)
	defer cancel()
	go func() {
		select {
		case <-d.done:
			cancel()
		case <-cctx.Done():
		}
	}()
	ctx = cctx
	var b strings.Builder
	fmt.Fprintf(&b, "Через туннель %s (дата-центр %s):\n", st.Strategy, st.Colo)
	okN, total := 0, 0
	for _, t := range serviceTargets {
		total++
		rtt, err := d.tcpProbeTo(ctx, net.ParseIP(t.ip).To4(), t.port, 3*time.Second)
		if err == nil && strings.HasPrefix(t.name, "Telegram DC") && ctx.Err() == nil {
			// Патч 90: SYN-ACK дата-центра Telegram ничего не доказывает — спрашиваем настоящим MTProto-запросом
			mrtt, mn, merr := d.mtProbeTo(ctx, net.ParseIP(t.ip).To4(), 2500*time.Millisecond)
			if merr == nil {
				okN++
				fmt.Fprintf(&b, "  ✔ %s (%s:%d) MTProto %d Б за %d мс\n", t.name, t.ip, t.port, mn, mrtt.Milliseconds())
			} else {
				fmt.Fprintf(&b, "  ✘ %s (%s:%d): %v\n", t.name, t.ip, t.port, merr)
			}
			continue
		}
		if err == nil {
			okN++
			fmt.Fprintf(&b, "  ✔ %s (%s:%d) %d мс\n", t.name, t.ip, t.port, rtt.Milliseconds())
		} else {
			fmt.Fprintf(&b, "  ✘ %s (%s:%d): %v\n", t.name, t.ip, t.port, err)
		}
	}
	b.WriteString("По именам (адрес узнан DNS-запросом внутри туннеля, поэтому блокировка имён на DNS оператора не мешает):\n")
	for _, t := range serviceNames {
		total++
		tip, terr := d.resolveA(ctx, t.host, 3*time.Second)
		if terr != nil && ctx.Err() == nil {
			// Патч 57: одиночный сбой DNS сразу после подключения не должен выглядеть как «сервис недоступен»
			time.Sleep(250 * time.Millisecond)
			tip, terr = d.resolveA(ctx, t.host, 3*time.Second)
		}
		if terr != nil {
			fmt.Fprintf(&b, "  ✘ %s (%s): %v\n", t.name, t.host, terr)
			continue
		}
		if _, oerr := resolveV4(ctx, t.host); oerr != nil {
			fmt.Fprintf(&b, "  ℹ %s: DNS оператора не отдаёт адрес (%v), через туннель адрес есть: имя блокируется на DNS оператора, внутри VPN это не мешает\n", t.name, oerr)
		}
		needTLS := strings.Contains(t.host, "googlevideo") || strings.Contains(t.host, "ytimg") ||
			strings.Contains(t.host, "telegram.org")
		if needTLS {
			// Патч 39/70: YouTube media и Telegram API/Web — TLS с данными, не только SYN
			rtt, n, perr := d.tlsProbeTo(ctx, tip, t.host, 3500*time.Millisecond)
			if perr != nil && ctx.Err() == nil {
				time.Sleep(450 * time.Millisecond)
				if ctx.Err() == nil { // Патч 89: не пробуем заново, если проверку уже отменили (смена туннеля)
					rtt, n, perr = d.tlsProbeTo(ctx, tip, t.host, 4*time.Second)
				}
			}
			if perr != nil && ctx.Err() == nil && strings.HasPrefix(t.name, "Медиа") {
				time.Sleep(2500 * time.Millisecond) // патч 128: разовый обрыв видео не повод краснить карту
				if ctx.Err() == nil {
					rtt, n, perr = d.tlsProbeTo(ctx, tip, t.host, 4*time.Second)
				}
			}
			if perr == nil {
				okN++
				fmt.Fprintf(&b, "  ✔ %s (%s → %s) TLS %d Б за %d мс\n", t.name, t.host, tip.String(), n, rtt.Milliseconds())
			} else {
				fmt.Fprintf(&b, "  ✘ %s (%s → %s): %v\n", t.name, t.host, tip.String(), perr)
			}
			continue
		}
		rtt, err := d.tcpProbeTo(ctx, tip, 443, 2500*time.Millisecond)
		if err == nil {
			okN++
			fmt.Fprintf(&b, "  ✔ %s (%s → %s) %d мс\n", t.name, t.host, tip.String(), rtt.Milliseconds())
		} else {
			fmt.Fprintf(&b, "  ✘ %s (%s → %s): %v\n", t.name, t.host, tip.String(), err)
		}
	}
	fmt.Fprintf(&b, "Доступно %d из %d.\n", okN, total)
	cur, _ := e.active.Load().(*attemptDev)
	valid := cctx.Err() == nil && cur == d && e.Status().Strategy == st.Strategy &&
		!strings.Contains(b.String(), "очередь проб переполнена")
	if total >= 8 && okN == 0 {
		if valid {
			e.markActiveDead(st, total)
		} else {
			b.WriteString("  ℹ проверка прервана (туннель сменился или очередь проб) — результат не учитываю, стратегию не штрафую\n")
			Incident("CHECK_ABORTED", "проверка сервисов прервана (0 из %d): стратегия %s, туннель сменился/закрыт или очередь проб переполнена — штраф НЕ поставлен", total, st.Strategy)
		}
	}
	return b.String()
}

var errRelayDown = fmt.Errorf("туннель не подключён")

// RelayProbe — патч 85: TLS-проба до ip с заданным SNI ЧЕРЕЗ действующий туннель (для проверки hosts-ретрансляторов,
// которые у оператора напрямую закрыты). Ошибка errRelayDown — туннеля нет; «занято» — идёт ServiceCheck.
func (e *Engine) RelayProbe(ctx context.Context, ip, sni string) (time.Duration, int, error) {
	d, _ := e.active.Load().(*attemptDev)
	if d == nil || e.Status().State != "up" {
		return 0, 0, errRelayDown
	}
	dst := net.ParseIP(ip).To4()
	if dst == nil {
		return 0, 0, fmt.Errorf("не IPv4: %s", ip)
	}
	// Патч 86: раньше «занято» возвращалось сразу, пока шла проверка сервисов (она длится 20–130 с), и карта обхода
	// показывала не результат, а догадку. Теперь ждём очереди до 25 с; «занято» остаётся только если очередь так и не освободилась.
	locked := false
	for i := 0; i < 125; i++ {
		if e.svcMu.TryLock() {
			locked = true
			break
		}
		select {
		case <-ctx.Done():
			return 0, 0, fmt.Errorf("занято")
		case <-time.After(200 * time.Millisecond):
		}
	}
	if !locked {
		return 0, 0, fmt.Errorf("занято")
	}
	defer e.svcMu.Unlock()
	return d.tlsProbeTo(ctx, dst, sni, 4*time.Second)
}
