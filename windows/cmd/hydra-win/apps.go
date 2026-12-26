//go:build windows && usque

// Выбор по приложениям (опытный): смотрим, куда подключаются выбранные программы, и добавляем эти адреса на карту Гидры.
// Ограничения: только TCP и IPv4; самое первое соединение может не пройти (программа повторит); тот же адрес у других
// программ тоже пойдёт через Гидру.
package main

import (
	"context"
	"encoding/csv"
	"net"
	"os/exec"
	"strconv"
	"strings"
	"time"
)

func pidsOf(apps []string) map[string]string {
	out, err := exec.Command("tasklist", "/fo", "csv", "/nh").Output()
	if err != nil {
		return nil
	}
	r := csv.NewReader(strings.NewReader(string(out)))
	r.FieldsPerRecord = -1
	rows, _ := r.ReadAll()
	res := map[string]string{}
	for _, row := range rows {
		if len(row) < 2 {
			continue
		}
		for _, a := range apps {
			if strings.EqualFold(row[0], a) {
				res[row[1]] = row[0]
			}
		}
	}
	return res
}

func watchApps(ctx context.Context, rep *reporter, apps []string, skip map[string]bool, self int) {
	_, warp1, _ := net.ParseCIDR("162.159.192.0/21")
	added := map[string]bool{}
	var pids map[string]string
	for i := 0; ctx.Err() == nil; i++ {
		if i%5 == 0 {
			pids = pidsOf(apps)
		}
		out, _ := exec.Command("netstat", "-ano", "-p", "tcp").Output()
		for _, line := range strings.Split(string(out), "\n") {
			f := strings.Fields(line)
			if len(f) != 5 || (f[3] != "SYN_SENT" && f[3] != "ESTABLISHED") || f[4] == strconv.Itoa(self) {
				continue
			}
			app, ok := pids[f[4]]
			if !ok {
				continue
			}
			host, _, err := net.SplitHostPort(f[2])
			if err != nil || added[host] || skip[host] || len(added) >= 2000 {
				continue
			}
			ip := net.ParseIP(host).To4()
			if ip == nil || ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsMulticast() || warp1.Contains(ip) {
				continue
			}
			added[host] = true
			if netsh("add", "route", "prefix="+host+"/32", "interface="+ifName, "metric=1", "store=active") == nil {
				rep.say("   %s → %s через Гидру", app, host)
			}
		}
		select {
		case <-ctx.Done():
		case <-time.After(700 * time.Millisecond):
		}
	}
}
