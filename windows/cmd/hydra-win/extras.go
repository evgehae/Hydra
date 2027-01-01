//go:build windows && usque

// Блокировка рекламы, учёт трафика и «Что нового».
package main

import (
	"encoding/json"
	"fmt"
	"os"
	"path/filepath"
	"time"

	hydra "hydra/core"
)

const whatsNew = `• 13 обводов экрана, новые эффекты, живность и наборы «Страсть», «Сакура», «Гроза»
• Жесты: нажми на глаза, надпись или прибор
• Три новых виджета и их настройка
• Обновлены адреса ChatGPT и Claude
• Настройки по разделам, как на телефоне, меню ☰
• Виджеты: часы, графики пинга и скорости, трафик, кнопки; мини-окно
• Обновление прямо из программы
• Новые наборы оформления: космос, киберпанк, лёд, океан и другие, случайная тема и тема по времени суток
• Новая живность, глаза и ползунки
• Блокировка рекламы и трекеров, блокировка QUIC
• Кнопка «Почини всё» и учёт трафика`

// loadAdList включает список HaGeZi Light; свежий скачивается раз в 3 дня.
func loadAdList(dir string) int {
	p := filepath.Join(dir, "adlist.txt")
	st, err := os.Stat(p)
	if err != nil || time.Since(st.ModTime()) > 72*time.Hour {
		for _, url := range []string{
			"https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/light-onlydomains.txt",
			"https://cdn.jsdelivr.net/gh/hagezi/dns-blocklists@main/wildcard/light-onlydomains.txt",
		} {
			if b, err := httpGet(url, 30*time.Second, 20<<20); err == nil && len(b) > 10000 {
				_ = os.WriteFile(p, b, 0o644)
				break
			}
		}
	}
	b, err := os.ReadFile(p)
	if err != nil {
		return 0
	}
	return hydra.SetBlockList(string(b))
}

type traffic struct {
	Days           map[string]uint64 `json:"days"`
	lastRx, lastTx uint64
}

func loadTraffic(dir string) *traffic {
	t := &traffic{}
	if b, err := os.ReadFile(filepath.Join(dir, "traffic.json")); err == nil {
		_ = json.Unmarshal(b, t)
	}
	if t.Days == nil {
		t.Days = map[string]uint64{}
	}
	return t
}

// add принимает счётчики сеанса (они начинаются с нуля после каждого включения).
func (t *traffic) add(rx, tx uint64) {
	if rx < t.lastRx || tx < t.lastTx {
		t.lastRx, t.lastTx = 0, 0
	}
	t.Days[time.Now().Format("2006-01-02")] += rx - t.lastRx + tx - t.lastTx
	t.lastRx, t.lastTx = rx, tx
}

func (t *traffic) save(dir string) {
	old := time.Now().AddDate(0, 0, -31).Format("2006-01-02")
	for d := range t.Days {
		if d < old {
			delete(t.Days, d)
		}
	}
	if b, err := json.Marshal(t); err == nil {
		_ = os.WriteFile(filepath.Join(dir, "traffic.json"), b, 0o644)
	}
}

func (t *traffic) text() string {
	sum := func(days int) string {
		var n uint64
		for i := 0; i < days; i++ {
			n += t.Days[time.Now().AddDate(0, 0, -i).Format("2006-01-02")]
		}
		return fmt.Sprintf("%.2f ГБ", float64(n)/(1<<30))
	}
	return "Сегодня " + sum(1) + " · 7 дней " + sum(7) + " · 30 дней " + sum(30)
}
