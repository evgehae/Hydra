package hydra

import (
	"sort"
	"strings"
	"sync"
)

// Патч 156: какие имена ИИ-сервисов приложения спрашивают, а подмены для них нет. Так находим, например,
// сервер голосового режима: он должен идти обычным путём, но нам нужно знать его имя.

var aiZones = []string{".claude.ai", ".claude.com", ".anthropic.com", ".chatgpt.com", ".openai.com", ".livekit.cloud"}

var (
	aiMu    sync.Mutex
	aiNames = map[string]bool{}
)

func noteAIName(name string) {
	for _, z := range aiZones {
		if strings.HasSuffix(name, z) {
			aiMu.Lock()
			if len(aiNames) < 40 {
				aiNames[name] = true
			}
			aiMu.Unlock()
			return
		}
	}
}

// AINames — имена через запятую, пустая строка, если таких не было.
func AINames() string {
	aiMu.Lock()
	defer aiMu.Unlock()
	out := make([]string, 0, len(aiNames))
	for n := range aiNames {
		out = append(out, n)
	}
	sort.Strings(out)
	return strings.Join(out, ", ")
}
