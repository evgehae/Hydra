package hydra

import "testing"

func TestFlapPenalty(t *testing.T) {
	noteDeath("n1", "wg/a")
	if flapPenalty("n1", "wg/a") != 0 {
		t.Fatal("одна смерть — ещё не мигающий вход")
	}
	noteDeath("n1", "wg/a")
	if flapPenalty("n1", "wg/a") == 0 {
		t.Fatal("две смерти за час должны опускать вход")
	}
	if flapPenalty("n2", "wg/a") != 0 || flapPenalty("n1", "wg/b") != 0 {
		t.Fatal("штраф только для этой сети и этого входа")
	}
}
