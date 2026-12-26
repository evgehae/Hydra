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

	hydra "hydra/core"
)

//go:embed ui.html
var page []byte

type settings struct {
	On     map[string]bool `json:"on"`
	Custom string          `json:"custom"`
	avoid  map[string]bool // входы, отвергнутые кнопкой «Сменить конфиг»
}

func runUI() int {
	// без прав администратора перезапускаем себя с запросом Windows
	if exec.Command("net", "session").Run() != nil {
		exe, err := os.Executable()
		if err == nil {
			q := "'" + strings.ReplaceAll(exe, "'", "''") + "'"
			if exec.Command("powershell", "-NoProfile", "-Command", "Start-Process -FilePath "+q+" -ArgumentList up -Verb RunAs").Run() == nil {
				return 0
			}
		}
		os.Stdout.WriteString("Нужны права администратора: правой кнопкой → «Запуск от имени администратора».\n")
		return 2
	}
	rep := &reporter{}
	dir := dataDir()
	hydra.SetJournalFile(filepath.Join(dir, "journal.log"))
	rep.say("hydra-win %s, %s", version, time.Now().Format("2006-01-02 15:04:05"))
	if _, err := os.Stat(filepath.Join(reportDir(dir), "wintun.dll")); err != nil {
		rep.say("Рядом с программой нет wintun.dll: распакуй весь архив в одну папку.")
		return 2
	}

	set := settings{On: map[string]bool{"telegram": true, "youtube": true, "masque": true, "wireguard": true, "check": true,
		"ai_ChatGPT": true, "ai_Claude": true, "ai_Gemini": true, "ai_Grok": true}}
	setPath := filepath.Join(dir, "settings.json")
	if b, err := os.ReadFile(setPath); err == nil {
		_ = json.Unmarshal(b, &set)
	}

	var mu sync.Mutex // сеанс и состояние
	var cur *session
	busy := false
	report := filepath.Join(reportDir(dir), "hydra-win-up-"+time.Now().Format("20060102-150405")+".txt")
	logText := func() string {
		rep.mu.Lock()
		defer rep.mu.Unlock()
		return rep.buf.String()
	}
	save := func() {
		_ = os.WriteFile(report, []byte(logText()+"\n---- журнал ядра ----\n"+hydra.JournalText(250)+"\n"), 0o644)
	}

	start := func(n settings) {
		mu.Lock()
		if busy {
			mu.Unlock()
			return
		}
		busy = true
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
		}
		var ai []string
		for _, s := range aiServices {
			if _, ok := aiOK.Load(s.name); ok && running {
				ai = append(ai, s.name)
			}
		}
		info["ai"] = ai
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
		n.avoid = map[string]bool{cur.engine.Status().Strategy: true}
		for k := range set.avoid {
			n.avoid[k] = true
		}
		mu.Unlock()
		start(n)
	}))
	mux.HandleFunc("/stop", guard(func(w http.ResponseWriter, r *http.Request) {
		if r.Method == http.MethodPost {
			stopNow()
		}
	}))

	ln, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		rep.say("Не открылось окно управления: %v", err)
		return 2
	}
	url := "http://" + ln.Addr().String() + "/?k=" + key
	go func() { _ = http.Serve(ln, mux) }()
	os.Stdout.WriteString("\nОкно управления открыто. Если его нет, открой адрес:\n  " + url + "\nЧтобы выйти, закрой это чёрное окно или нажми Ctrl+C.\n\n")
	openWindow(url)

	sig := make(chan os.Signal, 2)
	signal.Notify(sig, os.Interrupt, syscall.SIGTERM)
	tick := time.NewTicker(5 * time.Second)
	defer tick.Stop()
	for {
		select {
		case <-sig:
			save()
			stopNow()
			return 0
		case <-tick.C:
			save()
		}
	}
}

// openWindow открывает управление отдельным окном (режим приложения Edge, есть в Windows 10/11);
// если Edge не найден — обычной вкладкой браузера.
func openWindow(url string) {
	for _, base := range []string{os.Getenv("ProgramFiles(x86)"), os.Getenv("ProgramFiles")} {
		edge := filepath.Join(base, "Microsoft", "Edge", "Application", "msedge.exe")
		if _, err := os.Stat(edge); err == nil && exec.Command(edge, "--app="+url, "--window-size=430,820").Start() == nil {
			return
		}
	}
	_ = exec.Command("rundll32", "url.dll,FileProtocolHandler", url).Start()
}

func kb(n uint64) string {
	if n > 10<<20 {
		return strconv.FormatUint(n>>20, 10) + " МБ"
	}
	return strconv.FormatUint(n>>10, 10) + " КБ"
}
