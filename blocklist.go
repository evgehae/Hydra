package hydra

import (
	"hash/fnv"
	"strings"
	"sync/atomic"
)

// Патч 147: блокировка рекламы и трекеров по DNS. Список приходит из приложения (по домену в строке),
// храним только хеши — сотня тысяч имён не должна съедать память на слабых устройствах.

var blockSet atomic.Value // map[uint64]struct{}

func blockHash(s string) uint64 {
	h := fnv.New64a()
	_, _ = h.Write([]byte(s))
	return h.Sum64()
}

// SetBlockList принимает домены по одному в строке («#» — комментарий). Пустая строка выключает блокировку.
func SetBlockList(text string) int {
	m := map[uint64]struct{}{}
	for _, line := range strings.Split(text, "\n") {
		s := strings.ToLower(strings.TrimSpace(line))
		s = strings.TrimPrefix(s, "*.")
		if s == "" || s[0] == '#' || s[0] == '!' || !strings.Contains(s, ".") || strings.ContainsAny(s, " /:") {
			continue
		}
		m[blockHash(s)] = struct{}{}
	}
	blockSet.Store(m)
	return len(m)
}

func blockActive() bool {
	m, _ := blockSet.Load().(map[uint64]struct{})
	return len(m) > 0
}

// blocked: сам домен или любой его родитель есть в списке (голую зону вроде «com» не проверяем).
func blocked(name string) bool {
	m, _ := blockSet.Load().(map[uint64]struct{})
	if len(m) == 0 {
		return false
	}
	for strings.Contains(name, ".") {
		if _, ok := m[blockHash(name)]; ok {
			return true
		}
		name = name[strings.IndexByte(name, '.')+1:]
	}
	return false
}
