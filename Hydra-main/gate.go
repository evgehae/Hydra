package hydra

import (
	"context"
	"errors"
	"net"
	"strings"
	"time"
)

// tgCritical — дата-центры, без которых Telegram у большинства (Европа, Россия) не работает.
var tgCritical = []struct {
	name, ip string
}{
	{"DC2", "149.154.167.51"},
	{"DC4", "149.154.167.91"},
}

var tgTargets = []struct {
	ip   string
	port uint16
}{
	{"149.154.167.51", 443}, {"149.154.175.50", 443}, {"149.154.167.91", 443}, {"91.108.56.130", 443},
}

const badColoFor = 25 * time.Minute // было 6ч — слишком долго держали HEL/FRA в бане

// coloAllowed: разрешён ли дата-центр настройками и не «плохой» ли он (Telegram не доходит).
func (e *Engine) coloAllowed(nk, colo string) bool {
	if !e.policy().Allows(colo) {
		return false
	}
	if e.soft.Load() {
		return true
	}
	return !e.isBadColo(nk, colo)
}

func (e *Engine) isBadColo(nk, colo string) bool {
	e.mu.Lock()
	defer e.mu.Unlock()
	t, ok := e.badColo[nk+"|"+colo]
	return ok && time.Since(t) < badColoFor
}

func (e *Engine) noteBadColo(nk, colo string) {
	if colo == "" {
		return
	}
	e.mu.Lock()
	if e.badColo == nil {
		e.badColo = map[string]time.Time{}
	}
	if e.badColoHits == nil {
		e.badColoHits = map[string]int{}
	}
	k := nk + "|" + colo
	e.badColoHits[k]++
	// один сбой не банит colo (иначе HEL умирает после единичного «нет 1.1.1.1»)
	if e.badColoHits[k] < 2 {
		e.mu.Unlock()
		Logf("   дата-центр %s: сбой %d/2 — пока не запрещаю", colo, e.badColoHits[k])
		return
	}
	e.badColo[k] = time.Now()
	e.mu.Unlock()
	Logf("   дата-центр %s: запрет на %s после повторного сбоя", colo, badColoFor)
}

// clearBadColos снимает временные запреты дата-центров (при тупике «все пути закрыты»).
func (e *Engine) clearBadColos(nk string) {
	e.mu.Lock()
	defer e.mu.Unlock()
	for k := range e.badColo {
		if nk == "" || strings.HasPrefix(k, nk+"|") {
			delete(e.badColo, k)
		}
	}
	for k := range e.badColoHits {
		if nk == "" || strings.HasPrefix(k, nk+"|") {
			delete(e.badColoHits, k)
		}
	}
	Logf("♻ сняты временные запреты дата-центров для сети %s", nk)
}

func (e *Engine) badColoCount(nk string) int {
	e.mu.Lock()
	defer e.mu.Unlock()
	n := 0
	for k, t := range e.badColo {
		if strings.HasPrefix(k, nk+"|") && time.Since(t) < badColoFor {
			n++
		}
	}
	return n
}

// knownBlocked: по памяти известно, что адрес этой стратегии в этой сети попадает в запрещённый дата-центр.
func (e *Engine) knownBlocked(nk string, s Strategy) bool {
	ep := s.Params["endpoint"]
	if ep == "" {
		return false
	}
	kc := e.cfg.Mem.KnownColo(nk, ep)
	return kc != "" && !e.coloAllowed(nk, kc)
}

// Сервисы «мягкой» проверки: у них нет постоянных адресов, адрес берётся DNS-запросом внутри туннеля. Результат
// идёт в память (влияет на порядок стратегий и запускает придумывание новых), но дата-центр из-за них не банится:
// запрет дата-центров без запасных оставил бы VPN без выхода.
var svcSoft = []struct{ name, host string }{
	{"YouTube", "redirector.googlevideo.com"},
	{"WhatsApp", "web.whatsapp.com"},
}

// serviceGate проверяет через только что поднятый туннель, доходят ли Telegram, YouTube и WhatsApp.
// Если интернет работает, а ни один сервер Telegram не отвечает, — дата-центр помечается плохим, и Гидра
// ищет другой путь. Больше трёх плохих дата-центров в одной сети не набираем: значит, дело не в них.
// Результаты по всем сервисам запоминаются: стратегии, через которые доходит всё, получают приоритет.
func (e *Engine) serviceGate(ctx context.Context, nk string, a *attempt, out chan<- string) {
	go e.stallWatch(ctx, a.dev, a.ctx, out) // патч 76
	e.serviceGateDev(ctx, nk, a.dev, a.ctx, a.s.ID, a.colo, out)
}

// serviceGateDev — та же проверка, но работает и в классическом (не race) режиме.
// Жёсткие правила (чтобы не было «up, а YouTube/Telegram молчат»):
//  1) Telegram недоступен → сразу смена пути (если ещё не слишком много плохих ДЦ).
//  2) Telegram ок, но YouTube и WhatsApp оба недоступны → тоже смена пути.
//  3) Только один soft-сервис упал → запоминаем, генерируем варианты, путь не рвём.
func (e *Engine) serviceGateDev(ctx context.Context, nk string, dev *attemptDev, actx context.Context, sid, colo string, out chan<- string) {
	defer recoverLog()
	hard := e.badColoCount(nk) < 3
	select {
	case <-ctx.Done():
		return
	case <-actx.Done():
		return
	case <-time.After(800 * time.Millisecond): // быстрее: не ждём 2.5 с, пока юзер смотрит на «пустой» YouTube
	}
	base := false
	for _, ip := range []string{"1.1.1.1", "8.8.8.8"} {
		if _, err := dev.tcpProbeTo(actx, net.ParseIP(ip).To4(), 443, 2*time.Second); err == nil {
			base = true
			break
		}
		if actx.Err() != nil {
			return
		}
	}
	if !base {
		// Базовый интернет через туннель не отвечает — считаем путь мёртвым.
		if hard {
			select {
			case out <- "через туннель нет ответа даже до 1.1.1.1/8.8.8.8 — ищу другой путь":
			default:
			}
		}
		return
	}
	// Проверка Telegram — только если включена (на ТВ Telegram нет: там включают проверку YouTube).
	if e.cfg.ServiceGate {
		// Патч 90: Telegram жив, только если оба «европейских» DC (DC2 и DC4, где живёт большинство аккаунтов) отвечают на
		// настоящий MTProto-запрос. Раньше хватало SYN-ACK от любого DC, а на HEL DC2/DC4 молчали на данные.
		tgDC := true
		for _, t := range tgCritical {
			_, _, err := dev.mtProbeTo(actx, net.ParseIP(t.ip).To4(), 2500*time.Millisecond)
			if actx.Err() != nil {
				return
			}
			if err != nil {
				tgDC = false
				Logf("   Telegram %s (%s): %v", t.name, t.ip, err)
				break
			}
		}
		// Патч 70: TLS до api/web.telegram.org (как media YouTube) — иначе DC✔ при мёртвом клиенте
		tgPath, pathNote := dev.mediaPathOK(actx, "api.telegram.org", "web.telegram.org")
		if tgPath {
			Logf("   Telegram path: %s", pathNote)
		} else {
			Logf("   Telegram path fail: %s", pathNote)
		}
		tgOK := tgDC // патч 71: TLS до api/web только в журнал, туннель из-за него не рвём
		if tgDC && !tgPath {
			Logf("✘ Telegram: DC отвечают, API/Web TLS нет — учитываю только DC")
		}
		e.cfg.Mem.RecordService(nk, sid, "Telegram", tgOK)
		if tgOK {
			Logf("✔ Telegram через %s (дата-центр %s) достижим", sid, colo)
		} else {
			Logf("✘ Telegram через %s (дата-центр %s) не достижим", sid, colo)
			if hard {
				select {
				case out <- "Telegram не доходит через дата-центр " + colo + " (остальной интернет работает) — ищу другой путь":
				default:
				}
				return
			}
		}
	}
	// Список сервисов: при включённом Telegram — YouTube и WhatsApp; только YouTube-проверка — один YouTube.
	targets := svcSoft
	if !e.cfg.ServiceGate && len(svcSoft) > 0 {
		targets = svcSoft[:1] // только YouTube/googlevideo
	}
	failed := 0
	softTotal := 0
	dnsFail := 0
	ytFailed := false
	for _, t := range targets {
		if actx.Err() != nil || ctx.Err() != nil {
			return
		}
		ip, err := dev.resolveA(actx, t.host, 2*time.Second)
		if err != nil {
			dnsFail++
			softTotal++
			failed++
			if strings.Contains(strings.ToLower(t.name), "youtube") || strings.Contains(t.host, "googlevideo") || strings.Contains(t.host, "ytimg") {
				ytFailed = true
			}
			Logf("✘ %s: DNS через туннель не ответил (%v)", t.name, err)
			e.cfg.Mem.RecordService(nk, sid, t.name, false)
			continue
		}
		softTotal++
		if strings.Contains(t.host, "googlevideo") {
			// Патч 39: YouTube = медиа-путь с данными (TLS до googlevideo или ytimg), не только SYN
			if ok, note := dev.mediaPathOK(actx, t.host, "i.ytimg.com"); ok {
				err = nil
				Logf("   медиа YouTube: %s", note)
			} else {
				err = errors.New("медиа-канал не отдаёт данные: " + note)
			}
		} else {
			_, err = dev.tcpProbeTo(actx, ip, 443, 2*time.Second)
		}
		if actx.Err() != nil {
			return
		}
		e.cfg.Mem.RecordService(nk, sid, t.name, err == nil)
		if err == nil {
			Logf("✔ %s через %s достижим", t.name, sid)
		} else {
			failed++
			if strings.Contains(strings.ToLower(t.name), "youtube") || strings.Contains(t.host, "googlevideo") || strings.Contains(t.host, "ytimg") {
				ytFailed = true
			}
			Logf("✘ %s через %s (дата-центр %s) не достижим: %v", t.name, sid, colo, err)
		}
	}
	// PATCH38: при YouTubeGate падение YouTube/медиа само по себе → смена пути (не ждём WA)
	if hard && e.cfg.YouTubeGate && ytFailed {
		// быстрый повтор только youtube-хостов
		select {
		case <-actx.Done():
			return
		case <-ctx.Done():
			return
		case <-time.After(800 * time.Millisecond):
		}
		alive := false
		for _, h := range []string{"redirector.googlevideo.com", "www.youtube.com", "i.ytimg.com"} {
			if actx.Err() != nil || ctx.Err() != nil {
				return
			}
			aip, aerr := dev.resolveA(actx, h, 2*time.Second)
			if aerr != nil {
				continue
			}
			if _, perr := dev.tcpProbeTo(actx, aip, 443, 2*time.Second); perr == nil {
				Logf("✔ повтор YouTube: %s достижим через %s", h, sid)
				alive = true
				break
			}
		}
		if !alive {
			select {
			case out <- "YouTube/медиа не доходят через " + colo + " — ищу другой путь":
			default:
			}
			return
		}
		ytFailed = false
	}
	// DNS в туннеле мёртв → путь бесполезен для приложений (YouTube и т.д.)
	if hard && dnsFail >= 2 {
		select {
		case out <- "DNS через туннель не отвечает (" + colo + ") — ищу другой путь":
		default:
		}
		return
	}
	// Подтверждение: единичный «нет SYN-ACK» (googlevideo и WhatsApp часто отвечают не с первого раза) — не повод рвать
	// рабочий путь (на МегаФоне это давало 20+ обрывов за вечер). Перепроверяем по запасным именам: хоть один ответ — путь живой.
	if hard && softTotal >= len(targets) && failed >= softTotal {
		select {
		case <-actx.Done():
			return
		case <-ctx.Done():
			return
		case <-time.After(1500 * time.Millisecond):
		}
		alt := []string{"www.youtube.com", "i.ytimg.com"}
		if e.cfg.ServiceGate {
			alt = append(alt, "g.whatsapp.net", "www.whatsapp.com")
		}
		for _, h := range alt {
			if actx.Err() != nil || ctx.Err() != nil {
				return
			}
			aip, aerr := dev.resolveA(actx, h, 2*time.Second)
			if aerr != nil {
				continue
			}
			if _, perr := dev.tcpProbeTo(actx, aip, 443, 2*time.Second); perr == nil {
				Logf("✔ повторная проверка: %s достижим через %s — путь живой, не меняю", h, sid)
				failed = 0
				break
			}
		}
	}
	// Все soft-сервисы лежат — путь плохой, даже если Telegram «ок» по IP.
	if hard && softTotal >= len(targets) && failed >= softTotal {
		select {
		case out <- "YouTube/WhatsApp не доходят через " + colo + " при живом Telegram — ищу другой путь":
		default:
		}
		return
	}
	if failed > 0 {
		e.svcGrow(nk)
	}
}
