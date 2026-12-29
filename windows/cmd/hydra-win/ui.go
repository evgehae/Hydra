//go:build windows && usque

// Окно управления — страница на 127.0.0.1 с переключателями. Ключ в адресе не даёт чужим сайтам ей командовать.
package main

import (
	"crypto/rand"
	_ "embed"
	"encoding/hex"
	"encoding/json"
	"net"
	"net/http"
	"os"
	"os/exec"
	"os/signal"
	"path/filepath"
	"strconv"
	"strings"
	"sync"
	"syscall"
	"time"
	"unsafe"

	hydra "hydra/core"

	"golang.org/x/sys/windows"
)

//go:embed ui.html
var page []byte

//go:embed theme.js
var themeJS []byte

//go:embed layout.js
var layoutJS []byte

type settings struct {
	On     map[string]bool `json:"on"`
	Custom string          `json:"custom"`
	SNI      string        `json:"sni"`
	Endpoint string        `json:"endpoint"`
	Conf     string        `json:"conf"`
	Slot     int           `json:"slot"`
	avoid  map[string]bool // входы, отвергнутые кнопкой «Сменить конфиг»
}

func mark(ok bool) string {
	if ok {
		return "✔"
	}
	return "✘"
}

func runUI(hidden bool) (code int) {
	showConsole(false)
	defer func() {
		if code != 0 {
			showConsole(true)
		}
	}()
	// без прав администратора перезапускаем себя с запросом Windows
	// спрашиваем саму Windows: «net session» врёт, если отключена служба «Сервер» (LTSC, облегчённые сборки)
	if !windows.GetCurrentProcessToken().IsElevated() {
		exe, err := os.Executable()
		if err == nil && !(len(os.Args) > 2 && os.Args[2] == "--elevated") { // второй раз не перезапускаемся
			q := "'" + strings.ReplaceAll(exe, "'", "''") + "'"
			if command("powershell", "-NoProfile", "-Command", "Start-Process -FilePath "+q+" -ArgumentList 'up','--elevated' -Verb RunAs").Run() == nil {
				return 0
			}
		}
		tell("Нужны права администратора: правой кнопкой по программе → «Запуск от имени администратора».")
		return 2
	}
	exe, err := os.Executable()
	if err != nil {
		return 2
	}
	moved, ierr := install(exe)
	if ierr != nil {
		showConsole(true)
		tell("Не удалось установить: " + ierr.Error())
		return 2
	}
	if moved {
		return 0
	}
	if u := runningURL(); u != "" { // уже запущена: просто показать окно
		if !hidden {
			openWindow(u)
		}
		return 0
	}
	rep := &reporter{}
	dir := dataDir()
	hydra.SetJournalFile(filepath.Join(dir, "journal.log"))
	rep.say("hydra-win %s, %s", version, time.Now().Format("2006-01-02 15:04:05"))
	reports := filepath.Join(dir, "reports")
	_ = os.MkdirAll(reports, 0o755)

	set := settings{On: map[string]bool{"telegram": true, "youtube": true, "masque": true, "wireguard": true, "check": true, "speed": true, "ru_direct": true,
		"ai_ChatGPT": true, "ai_Claude": true, "ai_Gemini": true, "ai_Grok": true}}
	setPath := filepath.Join(dir, "settings.json")
	if b, err := os.ReadFile(setPath); err == nil {
		_ = json.Unmarshal(b, &set)
	}

	var mu sync.Mutex // сеанс и состояние
	var cur *session
	busy := false
	lastErr := "" // почему не включилось — показываем в окне
	report := filepath.Join(reports, "hydra-win-up-"+time.Now().Format("20060102-150405")+".txt")
	logText := func() string {
		rep.mu.Lock()
		defer rep.mu.Unlock()
		return rep.buf.String()
	}
	save := func() {
		_ = os.WriteFile(report, []byte(logText()+"\n---- журнал ядра ----\n"+hydra.JournalText(250)+"\n"), 0o644)
	}

	start := func(n settings) {
		fix := map[string]bool{}
		for k, v := range n.On {
			fix[k] = v
		}
		if !fix["masque"] && !fix["wireguard"] { // без протокола подключаться нечем
			fix["masque"], fix["wireguard"] = true, true
		}
		picked := strings.TrimSpace(n.Custom) != ""
		for k, v := range fix {
			if v && k != "masque" && k != "wireguard" && k != "check" && k != "speed" && k != "special" && k != "ru_direct" && k != "adblock" && k != "quic" {
				picked = true
			}
		}
		if !picked {
			fix["telegram"], fix["youtube"] = true, true
		}
		n.On = fix
		mu.Lock()
		if busy {
			mu.Unlock()
			return
		}
		busy = true
		lastErr = ""
		if n.Slot == 0 {
			n.Slot = set.Slot
		}
		if n.avoid == nil {
			n.avoid = set.avoid
		}
		old := cur
		cur = nil
		set = n
		mu.Unlock()
		if b, err := json.Marshal(n); err == nil {
			_ = os.WriteFile(setPath, b, 0o600)
		}
		go func() {
			if old != nil {
				old.stop()
				time.Sleep(time.Second)
			}
			var on []string
			for k, v := range n.On {
				if v {
					on = append(on, k)
				}
			}
			rep.say("%s  включаю: %s %s", time.Now().Format("15:04:05"), strings.Join(on, " "), n.Custom)
			s, err := startSession(rep, n)
			if err != nil {
				rep.say("Не получилось: %v", err)
			}
			mu.Lock()
			cur, busy = s, false
			if err != nil {
				lastErr = err.Error()
			}
			mu.Unlock()
			save()
		}()
	}
	stopNow := func() {
		mu.Lock()
		if busy {
			mu.Unlock()
			return
		}
		old := cur
		cur = nil
		mu.Unlock()
		if old != nil {
			old.stop()
			rep.say("%s  выключено", time.Now().Format("15:04:05"))
		}
		save()
	}

	// живой пинг через Гидру (1.1.1.1 всегда идёт через карту) — для прибора «Качество»
	var pings []int // мс, -1 = нет ответа
	go func() {
		for range time.Tick(2 * time.Second) {
			mu.Lock()
			on := cur != nil && !busy
			if !on {
				pings = nil
			}
			mu.Unlock()
			if !on {
				continue
			}
			t, ms := time.Now(), -1
			if c, err := net.DialTimeout("tcp", "1.1.1.1:443", 2*time.Second); err == nil {
				ms = int(time.Since(t).Milliseconds())
				c.Close()
			}
			mu.Lock()
			pings = append(pings, ms)
			if len(pings) > 20 {
				pings = pings[1:]
			}
			mu.Unlock()
		}
	}()
	var speed float64 // последний замер, Мбит/с
	go func() {
		var next time.Time
		for range time.Tick(time.Second) {
			mu.Lock()
			if cur == nil {
				speed, next = 0, time.Time{}
			}
			on := cur != nil && !busy && set.On["speed"] && cur.engine.Status().State == "up"
			mu.Unlock()
			if !on || time.Now().Before(next) {
				continue
			}
			next = time.Now().Add(5 * time.Minute)
			if v := measureSpeed(); v > 0 {
				mu.Lock()
				speed = v
				mu.Unlock()
				rep.say("%s  скорость: %.1f Мбит/с", time.Now().Format("15:04:05"), v)
			}
		}
	}()
	var moreSeq int // «Настройки» из трея
	auto := autostartOn()
	var quit func()
	var selfURL string

	// обновление, трафик, «Что нового»
	var upd *update
	updState := ""
	look := func() {
		u, err := checkUpdate()
		mu.Lock()
		fresh := u != nil && (upd == nil || upd.Build != u.Build)
		upd = u
		switch {
		case err != nil:
			updState = "Не удалось проверить: " + err.Error()
		case u == nil:
			updState = "У тебя последняя версия"
		default:
			updState = ""
		}
		mu.Unlock()
		if fresh {
			notify(appName, "Вышло обновление. Открой программу, чтобы установить.")
		}
	}
	go func() {
		time.Sleep(20 * time.Second)
		for {
			look()
			time.Sleep(6 * time.Hour)
		}
	}()
	tr := loadTraffic(dir)
	go func() {
		for i := 1; ; i++ {
			time.Sleep(5 * time.Second)
			mu.Lock()
			if cur != nil && !busy {
				tr.add(cur.engine.Traffic())
			}
			if i%12 == 0 {
				tr.save(dir)
			}
			mu.Unlock()
		}
	}()
	seenPath := filepath.Join(dir, "seen.txt")
	seen, _ := os.ReadFile(seenPath)
	news := string(seen) != version

	raw := make([]byte, 16)
	if _, err := rand.Read(raw); err != nil {
		return 2
	}
	key := hex.EncodeToString(raw)
	mux := http.NewServeMux()
	guard := func(h http.HandlerFunc) http.HandlerFunc {
		return func(w http.ResponseWriter, r *http.Request) {
			if r.URL.Query().Get("k") != key {
				http.Error(w, "нет доступа", http.StatusForbidden)
				return
			}
			h(w, r)
		}
	}
	mux.HandleFunc("/", guard(func(w http.ResponseWriter, r *http.Request) {
		w.Header().Set("Content-Type", "text/html; charset=utf-8")
		_, _ = w.Write(page)
	}))
	mux.HandleFunc("/state", guard(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		status, st := "выключено", set
		if busy {
			status = "запускается…"
		} else if cur != nil {
			e := cur.engine.Status()
			rx, tx := cur.engine.Traffic()
			status = e.State + " " + e.Strategy + " " + e.Colo + " · ↓" + kb(rx) + " ↑" + kb(tx)
		}
		running := cur != nil
		info := map[string]any{"busy": busy}
		if cur != nil {
			e := cur.engine.Status()
			info["up"] = e.State == "up"
			info["colo"] = e.Colo
			info["ms"] = e.RTT.Milliseconds()
			info["via"] = e.Strategy
			info["checks"], _ = cur.checks.Load().(string)
			info["rx"], info["tx"] = cur.engine.Traffic()
			info["speed"] = speed
			if set.On["special"] && strings.TrimSpace(set.Conf) == "" {
				info["slot"] = set.Slot%poolSize + 1
			}
			lost := 0
			for _, p := range pings {
				if p < 0 {
					lost++
				}
			}
			if n := len(pings); n > 0 {
				info["ping"] = pings[n-1]
				info["loss"] = lost * 100 / n
			}
		}
		var ai []string
		for _, s := range aiServices {
			if _, ok := aiOK.Load(s.name); ok && running {
				ai = append(ai, s.name)
			}
		}
		info["ai"] = ai
		info["error"] = lastErr
		info["build"] = version + " (сборка " + build + ")"
		info["update"], info["updstate"] = 0, updState
		if upd != nil {
			info["update"] = upd.Build
		}
		info["traffic"] = tr.text()
		if news {
			info["news"] = whatsNew
		}
		info["more"] = moreSeq
		info["auto"], info["console"] = auto, consoleShown
		mu.Unlock()
		text := logText()
		if len(text) > 6000 {
			text = text[len(text)-6000:]
		}
		w.Header().Set("Content-Type", "application/json")
		_ = json.NewEncoder(w).Encode(map[string]any{"status": status, "running": running, "settings": st, "log": text, "report": report, "info": info})
	}))
	mux.HandleFunc("/start", guard(func(w http.ResponseWriter, r *http.Request) {
		var n settings
		if r.Method == http.MethodPost && json.NewDecoder(r.Body).Decode(&n) == nil && n.On != nil {
			start(n)
		}
	}))
	mux.HandleFunc("/next", guard(func(w http.ResponseWriter, r *http.Request) {
		mu.Lock()
		if r.Method != http.MethodPost || busy || cur == nil {
			mu.Unlock()
			return
		}
		n := set
		if set.On["special"] { // следующий слот
			n.Slot = set.Slot%poolSize + 1
			n.avoid = map[string]bool{}
		} else {
			n.avoid = map[string]bool{cur.engine.Status().Strategy: true}
			for k := range set.avoid {
				n.avoid[k] = true
			}
		}
		mu.Unlock()
		start(n)
	}))
	mux.HandleFunc("/stop", guard(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost {
			stopNow()
		}
	}))

	// кнопки настроек
	action := func(path string, f func(on bool)) {
		mux.HandleFunc(path, guard(func(w http.ResponseWriter, r *http.Request) {
			if r.Method == http.MethodPost {
				f(r.URL.Query().Get("on") == "1")
			}
		}))
	}
	action("/console", showConsole)
	action("/mini", func(bool) { go openMini(selfURL + "&mini=1") })
	action("/getconf", func(bool) { _ = exec.Command("rundll32", "url.dll,FileProtocolHandler", "https://awgconfig.com").Start() })
	mux.HandleFunc("/theme.js", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		_, _ = w.Write(themeJS)
	})
	mux.HandleFunc("/layout.js", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "text/javascript; charset=utf-8")
		_, _ = w.Write(layoutJS)
	})
	mux.HandleFunc("/theme", guard(func(w http.ResponseWriter, r *http.Request) {
		themePath := filepath.Join(dir, "theme.json")
		if r.URL.Query().Get("name") == "widgets" {
			themePath = filepath.Join(dir, "widgets.json")
		}
		if r.Method == http.MethodPost {
			var m map[string]string
			if json.NewDecoder(http.MaxBytesReader(w, r.Body, 4096)).Decode(&m) == nil {
				if b, err := json.Marshal(m); err == nil {
					_ = os.WriteFile(themePath, b, 0o600)
				}
			}
			return
		}
		b, err := os.ReadFile(themePath)
		if err != nil {
			b = []byte("{}")
		}
		w.Header().Set("Content-Type", "application/json")
		_, _ = w.Write(b)
	}))
	action("/autostart", func(on bool) {
		if err := setAutostart(on); err != nil {
			rep.say("Автозапуск: не получилось (%v)", err)
		}
		v := autostartOn()
		mu.Lock()
		auto = v
		mu.Unlock()
	})
	action("/reports", func(bool) { _ = exec.Command("explorer", reports).Start() })
	action("/quit", func(bool) { go quit() })
	action("/check", func(bool) {
		mu.Lock()
		updState = "Проверяю…"
		mu.Unlock()
		go look()
	})
	action("/update", func(bool) {
		mu.Lock()
		u, on := upd, cur != nil
		if u != nil {
			updState = "Скачиваю обновление…"
		}
		mu.Unlock()
		if u == nil {
			return
		}
		go func() {
			if err := applyUpdate(u, on); err != nil {
				mu.Lock()
				updState = "Не получилось обновить: " + err.Error()
				mu.Unlock()
				rep.say("Обновление: %v", err)
			}
		}()
	})
	action("/seen", func(bool) {
		mu.Lock()
		news = false
		mu.Unlock()
		_ = os.WriteFile(seenPath, []byte(version), 0o644)
	})
	action("/fix", func(bool) { // забыть неудачный опыт и подключиться заново
		_ = os.Remove(filepath.Join(dir, "memory.json"))
		_ = command("ipconfig", "/flushdns").Run()
		mu.Lock()
		n := set
		n.avoid = map[string]bool{}
		mu.Unlock()
		rep.say("%s  «Почини всё»", time.Now().Format("15:04:05"))
		start(n)
	})
	mux.HandleFunc("/icon.png", func(w http.ResponseWriter, _ *http.Request) {
		w.Header().Set("Content-Type", "image/png")
		_, _ = w.Write(iconPNG)
	})
	quit = func() {
		for i := 0; i < 60; i++ {
			mu.Lock()
			b := busy
			mu.Unlock()
			if !b {
				break
			}
			time.Sleep(time.Second)
		}
		stopNow()
		mu.Lock()
		tr.save(dir)
		mu.Unlock()
		trayRemove()
		_ = os.Remove(urlFile())
		os.Exit(0)
	}

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		rep.say("Не открылось окно управления: %v", err)
		return 2
	}
	url := "http://" + ln.Addr().String() + "/?k=" + key
	selfURL = url
	go func() { _ = http.Serve(ln, mux) }()
	os.Stdout.WriteString("\nОкно управления открыто. Если его нет, открой адрес:\n  " + url + "\nЧтобы выйти, закрой это чёрное окно или нажми Ctrl+C.\n\n")
	_ = os.WriteFile(urlFile(), []byte(url), 0o600)
	if hidden { // автозапуск при входе в Windows: окно не открываем, подключаемся сами
		go func() {
			for i := 0; i < 6; i++ {
				mu.Lock()
				n := set
				ok := cur != nil || busy
				mu.Unlock()
				if !ok {
					start(n)
				}
				time.Sleep(20 * time.Second)
				mu.Lock()
				ok = cur != nil
				mu.Unlock()
				if ok {
					return
				}
			}
		}()
	} else {
		openWindow(url)
	}
	if len(connectArg()) > 0 {
		mu.Lock()
		n := set
		mu.Unlock()
		start(n)
	}

	show := func() {
		if !focusWindow() {
			openWindow(url)
		}
	}
	startTray(show, func() []trayItem {
		mu.Lock()
		on := cur != nil || busy
		mu.Unlock()
		power := trayItem{"Включить", func() {
			mu.Lock()
			n := set
			mu.Unlock()
			start(n)
		}}
		if on {
			power = trayItem{"Выключить", stopNow}
		}
		next := trayItem{"Сменить конфиг", func() {
			if r, err := http.Post(strings.Replace(url, "/?", "/next?", 1), "text/plain", nil); err == nil {
				r.Body.Close()
			}
		}}
		return []trayItem{{"Открыть", show}, power, next, {"Мини-окно", func() { openMini(url + "&mini=1") }}, {"Настройки", func() {
			if focusWindow() { // окно уже открыто: переключаем его
				mu.Lock()
				moreSeq++
				mu.Unlock()
			} else {
				openWindow(url + "#more")
			}
		}}, {}, {"Выход", quit}}
	})
	notify(appName, "Работает в панели возле часов. Нажми значок, чтобы открыть.")
	go func() { // подпись значка и сообщения о подключении
		was := ""
		rotated := 0 // сколько слотов уже перебрали сами
		fails := map[int]int{}
		for range time.Tick(2 * time.Second) {
			mu.Lock()
			state, colo := "Отключено", ""
			if busy {
				state = "Подключение…"
			} else if cur != nil {
				st := cur.engine.Status()
				state = "Подключение…"
				if st.State == "up" {
					state, colo = "Подключено", st.Colo
				}
			}
			var next *settings
			if cur != nil && !busy && set.On["special"] && strings.TrimSpace(set.Conf) == "" {
				if checks, _ := cur.checks.Load().(string); strings.Contains(checks, "✘") && rotated < poolSize-1 {
					i := set.Slot % poolSize
					if fails[i]++; fails[i] >= 2 { // умер второй раз: заменим новым аккаунтом
						_ = os.Remove(slotFile(dir, i))
						fails[i] = 0
					}
					n := set
					n.Slot = set.Slot%poolSize + 1
					next = &n
					rotated++
				} else if checks != "" && !strings.Contains(checks, "✘") {
					rotated = 0
				}
			}
			mu.Unlock()
			if next != nil {
				rep.say("Особые подключения: TG/YT не отвечают, беру следующий слот")
				start(*next)
				continue
			}
			if state == was {
				continue
			}
			trayTip(appName + ": " + state)
			if state == "Подключено" {
				notify(appName, "Подключено · "+colo)
			} else if state == "Отключено" && was != "" {
				notify(appName, "Отключено")
			}
			was = state
		}
	}()

	sig := make(chan os.Signal, 2)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-sig:
			save()
			stopNow()
			trayRemove()
			return 0
		case <-tick.C:
			save()
		}
	}
}

// openWindow открывает управление отдельным окном (режим приложения Edge, есть в Windows 10/11);
// если Edge не найден — обычной вкладкой браузера.
func openWindow(url string) { openApp(url, "1000,820") }

func openApp(url, size string) {
	for _, base := range []string{os.Getenv("ProgramFiles(x86)"), os.Getenv("ProgramFiles")} {
		edge := filepath.Join(base, "Microsoft", "Edge", "Application", "msedge.exe")
		if _, err := os.Stat(edge); err == nil && exec.Command(edge, "--app="+url, "--window-size="+size).Start() == nil {
			return
		}
	}
	_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
}

// openMini — маленькое окно поверх всех окон (виджет на рабочем столе).
func openMini(url string) {
	title := u16("WARP Мини") // держим указатель, чтобы строку не убрал сборщик мусора
	if h, _, _ := pFindWindow.Call(0, uintptr(unsafe.Pointer(title))); h == 0 {
		openApp(url, "300,420")
	}
	for i := 0; i < 30; i++ {
		if h, _, _ := pFindWindow.Call(0, uintptr(unsafe.Pointer(title))); h != 0 {
			_, _, _ = pSetWindowPos.Call(h, ^uintptr(0), 60, 60, 320, 440, 0x40) // поверх всех
			_, _, _ = pSetForeground.Call(h)
			return
		}
		time.Sleep(300 * time.Millisecond)
	}
}

func kb(n uint64) string {
	if n > 10<<20 {
		return strconv.FormatUint(n>>20, 10) + " МБ"
	}
	return strconv.FormatUint(n>>10, 10) + " КБ"
}
