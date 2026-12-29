//go:build windows && usque

// Обновление из программы: сборщик кладёт свежий exe в релиз «windows-latest» (предварительный, чтобы
// не мешать обновлениям Android, которые смотрят releases/latest).
package main

import (
	"context"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"io"
	"net/http"
	"os"
	"os/exec"
	"path/filepath"
	"regexp"
	"strconv"
	"time"
)

var build = "0" // номер сборки, подставляется сборщиком

const updateAPI = "https://api.github.com/repos/evgehae/Hydra/releases/tags/windows-latest"

type update struct {
	Build    int
	URL, SHA string
}

var (
	reBuild = regexp.MustCompile(`build=(\d+)`)
	reSHA   = regexp.MustCompile(`sha256=([0-9a-f]{64})`)
)

func httpGet(url string, timeout time.Duration, limit int64) ([]byte, error) {
	ctx, cancel := context.WithTimeout(context.Background(), timeout)
	defer cancel()
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, url, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("User-Agent", "WARPClaude-Windows")
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		return nil, err
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, errors.New("ответ " + resp.Status)
	}
	return io.ReadAll(io.LimitReader(resp.Body, limit))
}

// checkUpdate возвращает nil без ошибки, если стоит свежая версия.
func checkUpdate() (*update, error) {
	b, err := httpGet(updateAPI, 20*time.Second, 1<<20)
	if err != nil {
		return nil, err
	}
	var r struct {
		Body   string `json:"body"`
		Assets []struct {
			Name string `json:"name"`
			URL  string `json:"browser_download_url"`
		} `json:"assets"`
	}
	if err := json.Unmarshal(b, &r); err != nil {
		return nil, err
	}
	m, s := reBuild.FindStringSubmatch(r.Body), reSHA.FindStringSubmatch(r.Body)
	if m == nil || s == nil {
		return nil, errors.New("в релизе нет номера сборки")
	}
	n, _ := strconv.Atoi(m[1])
	cur, _ := strconv.Atoi(build)
	if n <= cur {
		return nil, nil
	}
	for _, a := range r.Assets {
		if a.Name == "hydra-win.exe" {
			return &update{n, a.URL, s[1]}, nil
		}
	}
	return nil, errors.New("в релизе нет файла")
}

// applyUpdate скачивает новый exe в свою папку (туда пишет только администратор), сверяет и запускает его:
// он сам закроет старую копию и установится на её место.
func applyUpdate(u *update, connected bool) error {
	b, err := httpGet(u.URL, 5*time.Minute, 100<<20)
	if err != nil {
		return err
	}
	sum := sha256.Sum256(b)
	if hex.EncodeToString(sum[:]) != u.SHA {
		return errors.New("файл повреждён при скачивании")
	}
	exe, err := os.Executable()
	if err != nil {
		return err
	}
	p := filepath.Join(filepath.Dir(exe), "update.exe")
	if err := os.WriteFile(p, b, 0o755); err != nil {
		return err
	}
	args := []string{"up"}
	if connected {
		args = append(args, "--connect")
	}
	return exec.Command(p, args...).Start()
}
