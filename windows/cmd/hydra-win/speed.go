//go:build windows && usque

// Короткий замер скорости приёма через Гидру для левого прибора.
package main

import (
	"context"
	"io"
	"net"
	"net/http"
	"time"
)

// measureSpeed качает до 5 МБ (не дольше 8 с) и возвращает Мбит/с, 0 — не получилось.
func measureSpeed() float64 {
	ips, err := net.LookupIP("speed.cloudflare.com")
	if err != nil {
		return 0
	}
	var ip net.IP
	for _, a := range ips {
		if ip = a.To4(); ip != nil {
			break
		}
	}
	if ip == nil {
		return 0
	}
	// в режиме «по сервисам» этот адрес сам по себе пошёл бы мимо Гидры
	_ = netsh("add", "route", "prefix="+ip.String()+"/32", "interface="+ifName, "metric=1", "store=active")
	ctx, cancel := context.WithTimeout(context.Background(), 8*time.Second)
	defer cancel()
	tr := &http.Transport{
		DisableKeepAlives: true,
		DialContext: func(ctx context.Context, network, _ string) (net.Conn, error) {
			return (&net.Dialer{}).DialContext(ctx, network, net.JoinHostPort(ip.String(), "443"))
		},
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, "https://speed.cloudflare.com/__down?bytes=5000000", nil)
	if err != nil {
		return 0
	}
	resp, err := tr.RoundTrip(req)
	if err != nil {
		return 0
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return 0
	}
	start := time.Now()
	n, _ := io.Copy(io.Discard, resp.Body) // по таймауту засчитываем то, что успело прийти
	sec := time.Since(start).Seconds()
	if n < 100000 || sec <= 0 {
		return 0
	}
	return float64(n) * 8 / 1e6 / sec
}
