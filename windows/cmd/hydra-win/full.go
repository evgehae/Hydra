//go:build windows && usque

// W2: режим «весь интернет» и обход ИИ через Smart DNS (как в Android: адреса сервисов ИИ берутся у Smart DNS,
// а сами прокси идут напрямую, мимо туннеля).
package main

import (
	"context"
	"crypto/tls"
	"errors"
	"net"
	"sort"
	"strings"
	"sync"
	"time"

	hydra "hydra/core"
)

// сети входов WARP: идут напрямую, иначе туннель попытается пройти сам через себя
var warpNets = []string{
	"162.159.192.0/22", "162.159.198.0/23", "188.114.96.0/22", "8.6.112.0/24", "8.34.70.0/24", "8.34.146.0/24",
	"8.35.211.0/24", "8.39.125.0/24", "8.39.204.0/24", "8.39.214.0/24", "8.47.69.0/24",
}

type gateway struct{ index, hop string }

// defaultGateway — интерфейс и шлюз, через которые компьютер выходит в интернет БЕЗ Гидры.
func defaultGateway() (gateway, error) {
	const ps = `Get-NetRoute -DestinationPrefix '0.0.0.0/0' -AddressFamily IPv4 | Sort-Object { $_.RouteMetric + (Get-NetIPInterface -InterfaceIndex $_.InterfaceIndex -AddressFamily IPv4).InterfaceMetric } | Select-Object -First 1 | ForEach-Object { "$($_.InterfaceIndex) $($_.NextHop)" }`
	out, err := command("powershell", "-NoProfile", "-Command", ps).Output()
	if err != nil {
		return gateway{}, err
	}
	f := strings.Fields(string(out))
	if len(f) != 2 {
		return gateway{}, errors.New("шлюз по умолчанию не найден")
	}
	return gateway{f[0], f[1]}, nil
}

// directRoutes пускает сети мимо Гидры; возвращает те, что реально добавились (их и убирать).
func directRoutes(gw gateway, prefixes []string) []string {
	var added []string
	for _, p := range prefixes {
		args := []string{"add", "route", "prefix=" + p, "interface=" + gw.index, "metric=1", "store=active"}
		if gw.hop != "0.0.0.0" {
			args = append(args, "nexthop="+gw.hop)
		}
		// после аварийного закрытия маршрут остаётся в системе и повторно не добавляется
		_ = netsh("delete", "route", "prefix="+p, "interface="+gw.index)
		if netsh(args...) == nil {
			added = append(added, p)
		}
	}
	return added
}

func removeDirect(gw gateway, prefixes []string) {
	for _, p := range prefixes {
		_ = netsh("delete", "route", "prefix="+p, "interface="+gw.index)
	}
}

// endpointNets — сети WARP плюс всё, что встречается во входах.
func endpointNets(list []hydra.Strategy) []string {
	seen := map[string]bool{}
	for _, p := range warpNets {
		seen[p] = true
	}
	for _, s := range list {
		host, _, err := net.SplitHostPort(s.Params["endpoint"])
		if err != nil {
			continue
		}
		ip := net.ParseIP(host).To4()
		if ip == nil { // свой конфиг с именем вместо адреса: иначе туннель пойдёт сам через себя
			if found, err := net.LookupIP(host); err == nil {
				for _, a := range found {
					if ip = a.To4(); ip != nil {
						break
					}
				}
			}
		}
		if ip == nil {
			continue
		}
		covered := false
		for _, p := range warpNets {
			if _, n, err := net.ParseCIDR(p); err == nil && n.Contains(ip) {
				covered = true
				break
			}
		}
		if !covered {
			seen[ip.String()+"/32"] = true
		}
	}
	var out []string
	for p := range seen {
		out = append(out, p)
	}
	sort.Strings(out)
	return out
}

// addRoutes направляет сети на карту Гидры.
func addRoutes(rep *reporter, prefixes []string) bool {
	for _, p := range prefixes {
		if err := netsh("add", "route", "prefix="+p, "interface="+ifName, "metric=1", "store=active"); err != nil {
			rep.say("   маршрут %s не добавился: %v", p, err)
			return false
		}
	}
	return true
}

// useDNS — DNS компьютера идёт через карту Гидры (нужно для подмены адресов ИИ).
func useDNS(rep *reporter) {
	_ = netsh("set", "interface", ifName, "metric=1")
	if err := netsh("set", "dnsservers", "name="+ifName, "source=static", "address=1.1.1.1", "register=none", "validate=no"); err != nil {
		rep.say("   не удалось задать DNS карте: %v", err)
	}
	_ = command("ipconfig", "/flushdns").Run()
}

var aiServices = []struct {
	name, main string
	domains    []string
}{
	{"ChatGPT", "chatgpt.com", []string{"chatgpt.com", "www.chatgpt.com", "chat.openai.com", "api.openai.com", "ab.chatgpt.com", "cdn.oaistatic.com", "auth.openai.com", "files.oaiusercontent.com", "sentinel.openai.com", "ws.chatgpt.com", "android.chat.openai.com", "ios.chat.openai.com", "persistent.oaistatic.com", "auth0.openai.com", "cdn.openai.com"}},
	{"Claude", "claude.ai", []string{"claude.ai", "www.claude.ai", "api.claude.ai", "api.anthropic.com", "console.anthropic.com", "statsig.anthropic.com", "claude.com", "www.claude.com", "api.claude.com", "anthropic.com", "www.anthropic.com", "auth.anthropic.com", "claudeusercontent.com", "a-api.anthropic.com", "a-cdn.anthropic.com", "s-cdn.anthropic.com", "assets-proxy.anthropic.com", "platform.claude.com", "platform.claude.ai", "downloads.claude.ai"}},
	{"Gemini", "gemini.google.com", []string{"gemini.google.com", "aistudio.google.com", "notebooklm.google.com", "generativelanguage.googleapis.com", "alkalimakersuite-pa.clients6.google.com", "geminiweb-pa.clients6.google.com"}},
	{"Grok", "grok.com", []string{"grok.com", "www.grok.com", "assets.grok.com", "x.ai", "api.x.ai", "accounts.x.ai"}},
}

var smartDNS = []struct {
	name    string
	servers []string
}{
	{"Comss.one", []string{"212.109.221.20", "212.109.195.93", "94.250.253.55"}},
	{"GeoHide EU", []string{"5.175.161.3", "5.175.161.40", "45.13.237.213"}},
	{"Malw.link", []string{"84.21.189.133", "193.23.209.189"}},
	{"DNS-AI", []string{"194.87.196.13", "45.151.102.219"}},
	{"WLRus", []string{"95.85.240.254", "138.124.254.134"}},
}

func lookupVia(server, host string) []net.IP {
	r := &net.Resolver{PreferGo: true, Dial: func(ctx context.Context, _, _ string) (net.Conn, error) {
		return (&net.Dialer{}).DialContext(ctx, "udp", net.JoinHostPort(server, "53"))
	}}
	ctx, cancel := context.WithTimeout(context.Background(), 2*time.Second)
	defer cancel()
	ips, err := r.LookupIP(ctx, "ip4", host)
	if err != nil {
		return nil
	}
	return ips
}

func tlsOK(ip net.IP, sni string) bool {
	c, err := tls.DialWithDialer(&net.Dialer{Timeout: 3 * time.Second}, "tcp", net.JoinHostPort(ip.String(), "443"), &tls.Config{ServerName: sni})
	if err != nil {
		return false
	}
	c.Close()
	return true
}

// proxied — адрес отличается от того, что отвечает обычный DNS (сравниваем по /16), то есть это прокси.
func proxied(ips, real []net.IP) []net.IP {
	var out []net.IP
	for _, a := range ips {
		a4 := a.To4()
		if a4 == nil || a4.IsUnspecified() || a4.IsLoopback() || a4.IsPrivate() {
			continue
		}
		same := false
		for _, b := range real {
			if b4 := b.To4(); b4 != nil && a4[0] == b4[0] && a4[1] == b4[1] {
				same = true
			}
		}
		if !same {
			out = append(out, a4)
		}
	}
	return out
}

var aiOK sync.Map // какие сервисы ИИ получили прокси (для окна)

// aiBypass подбирает для каждого сервиса первый Smart DNS, чей прокси открывается по TLS. Сервисы проверяются
// одновременно, уже после подключения; allow пускает адрес мимо Гидры.
func aiBypass(rep *reporter, on map[string]bool, allow func(string)) string {
	var (
		text strings.Builder
		mu   sync.Mutex
		wg   sync.WaitGroup
	)
	for _, svc := range aiServices {
		if on[svc.name] {
			aiOK.Delete(svc.name)
		}
	}
	for _, svc := range aiServices {
		if !on[svc.name] {
			continue
		}
		name, main, domains := svc.name, svc.main, svc.domains
		wg.Add(1)
		go func() {
			defer wg.Done()
			real := lookupVia("1.1.1.1", main)
			for _, p := range smartDNS {
				for _, srv := range p.servers {
					ips := proxied(lookupVia(srv, main), real)
					if len(ips) == 0 {
						continue
					}
					allow(ips[0].String())
					if !tlsOK(ips[0], main) {
						continue
					}
					n := 0
					for _, d := range domains {
						got := proxied(lookupVia(srv, d), lookupVia("1.1.1.1", d))
						if len(got) == 0 {
							continue
						}
						allow(got[0].String())
						mu.Lock()
						text.WriteString(d + "=" + got[0].String() + "\n")
						mu.Unlock()
						n++
					}
					if n > 0 {
						aiOK.Store(name, true)
						rep.say("   %s: прокси найден через %s", name, p.name)
						return
					}
				}
			}
			rep.say("   %s: рабочий прокси не найден", name)
		}()
	}
	wg.Wait()
	return text.String()
}

// keepAI подбирает прокси и раз в минуту проверяет их: мёртвый заменяется без разрыва туннеля.
// Старые записи не стираются, пока нет новых.
func keepAI(ctx context.Context, rep *reporter, on map[string]bool, allow func(string), apply func(string)) {
	known := map[string]string{} // домен -> адрес прокси
	want := on
	next := map[string]time.Time{}
	tries := map[string]int{}
	for round := 0; ctx.Err() == nil; round++ {
		if len(want) > 0 {
			changed := false
			for _, line := range strings.Split(aiBypass(rep, want, allow), "\n") {
				if d, ip, ok := strings.Cut(line, "="); ok && known[d] != ip {
					known[d], changed = ip, true
				}
			}
			if changed && ctx.Err() == nil {
				var b strings.Builder
				for d, ip := range known {
					b.WriteString(d + "=" + ip + "\n")
				}
				apply(b.String())
			}
		}
		select {
		case <-ctx.Done():
			return
		case <-time.After(time.Minute):
		}
		want = map[string]bool{}
		for _, svc := range aiServices {
			if !on[svc.name] {
				continue
			}
			ip := net.ParseIP(known[svc.main])
			if ip == nil {
				if round%5 == 4 { // не нашёлся — ищем снова раз в 5 минут
					want[svc.name] = true
				}
				continue
			}
			if !tlsOK(ip, svc.main) {
				time.Sleep(2 * time.Second)
				if !tlsOK(ip, svc.main) {
					if time.Now().After(next[svc.name]) { // повторные замены всё реже
						rep.say("%s: прокси %s не отвечает, ищу замену", svc.name, ip)
						want[svc.name] = true
						pause := []time.Duration{1, 2, 4, 8}[tries[svc.name]%4]
						next[svc.name] = time.Now().Add(pause * time.Minute)
						if tries[svc.name] < 3 {
							tries[svc.name]++
						}
					}
				}
			}
		}
	}
}

// ruDirect — адреса основных российских сайтов: они идут мимо Гидры, а DNS отвечает теми же адресами.
func ruDirect() (string, []string) {
	hosts := []string{"gosuslugi.ru", "esia.gosuslugi.ru", "nalog.gov.ru", "lkfl2.nalog.ru", "mos.ru", "sberbank.ru", "online.sberbank.ru",
		"tbank.ru", "alfabank.ru", "online.alfabank.ru", "vtb.ru", "online.vtb.ru", "gazprombank.ru", "nspk.ru", "ozon.ru", "wildberries.ru",
		"avito.ru", "yandex.ru", "ya.ru", "vk.com", "mail.ru", "rutube.ru", "kinopoisk.ru", "2gis.ru", "rzd.ru", "pochta.ru"}
	var (
		mu   sync.Mutex
		wg   sync.WaitGroup
		text strings.Builder
		seen = map[string]bool{}
	)
	ctx, cancel := context.WithTimeout(context.Background(), 4*time.Second)
	defer cancel()
	for _, h := range hosts {
		for _, name := range []string{h, "www." + h} {
			wg.Add(1)
			go func(name string) {
				defer wg.Done()
				ips, err := net.DefaultResolver.LookupIP(ctx, "ip4", name)
				if err != nil {
					return
				}
				var list []string
				mu.Lock()
				defer mu.Unlock()
				for _, ip := range ips {
					if len(list) < 4 && !ip.IsPrivate() && !ip.IsLoopback() && !ip.IsUnspecified() {
						list = append(list, ip.String())
						seen[ip.String()+"/32"] = true
					}
				}
				if len(list) > 0 {
					text.WriteString(name + "=" + strings.Join(list, ",") + "\n")
				}
			}(name)
		}
	}
	wg.Wait()
	var out []string
	for p := range seen {
		out = append(out, p)
	}
	return text.String(), out
}
