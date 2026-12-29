package hydra

import (
	"strings"
	"testing"
)

func TestAINames(t *testing.T) {
	noteAIName("voice.claude.ai")
	noteAIName("example.com")
	noteAIName("notclaude.ai")
	got := AINames()
	if !strings.Contains(got, "voice.claude.ai") || strings.Contains(got, "example.com") || strings.Contains(got, "notclaude") {
		t.Fatalf("имена ИИ: %q", got)
	}
}
