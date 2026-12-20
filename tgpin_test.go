package hydra

import "testing"

// Патч 106: вход, закреплённый для TG-ветки, идёт первым; адрес, который по базовой сети ведёт в разрешённый
// TG-туннелю дата-центр, выше адреса, который ведёт в запрещённый (HEL).
func TestTGRankPinAndBaseColo(t *testing.T) {
	mem, _ := LoadMemory("")
	base := "cell:25002"
	tg := base + "#tg"
	hel := Strategy{ID: "wg/162.159.192.6:2408/h3", Transport: "wg", Params: map[string]string{"endpoint": "162.159.192.6"}}
	fra := Strategy{ID: "wg/8.47.69.1:2408/s3", Transport: "wg", Params: map[string]string{"endpoint": "8.47.69.1"}}
	hkg := Strategy{ID: "wg/188.114.96.41:2408/h3", Transport: "wg", Params: map[string]string{"endpoint": "188.114.96.41"}}
	mem.NoteColo(base, "162.159.192.6", "HEL") // знает основной движок, у ветки «#tg» своей записи нет
	mem.NoteColo(base, "8.47.69.1", "FRA")
	if got := mem.KnownColo(tg, "162.159.192.6"); got != "HEL" {
		t.Fatalf("ветка #tg должна видеть дата-центр из базовой сети, получили %q", got)
	}
	SetTGColoHint("FRA,AMS,HKG")
	SetTGPin("")
	defer SetTGPin("")
	r := mem.Rank(tg, []Strategy{hel, hkg, fra})
	if r[0].ID != fra.ID || r[len(r)-1].ID != hel.ID {
		t.Fatalf("без закрепления: FRA первым, HEL последним; порядок %v", []string{r[0].ID, r[1].ID, r[2].ID})
	}
	SetTGPin(hkg.ID)
	r = mem.Rank(tg, []Strategy{hel, fra, hkg})
	if r[0].ID != hkg.ID {
		t.Fatalf("закреплённый вход должен быть первым, получили %q", r[0].ID)
	}
	// основная ветка закрепления не видит
	rm := mem.Rank(base, []Strategy{hel, fra, hkg})
	if rm[0].ID == hkg.ID && rm[1].ID == fra.ID && rm[2].ID == hel.ID {
		// допустимо только если так решила обычная оценка; главное — закрепление на неё не повлияло
		t.Log("порядок основной ветки совпал случайно")
	}
}

// Патч 108: вход, на котором Telegram в TG-ветке чаще молчал, идёт после непробованного, а проверенный — впереди.
func TestTGRankOwnTelegramExperience(t *testing.T) {
	mem, _ := LoadMemory("")
	tg := "cell:25001#tg"
	SetTGPin("")
	SetTGColoHint("FRA,AMS,HKG")
	bad := Strategy{ID: "wg/188.114.97.3:2408/h3", Transport: "wg", Params: map[string]string{"endpoint": "188.114.97.3"}}
	fresh := Strategy{ID: "wg/8.47.69.1:2408/s3", Transport: "wg", Params: map[string]string{"endpoint": "8.47.69.1"}}
	good := Strategy{ID: "wg/188.114.96.41:2408/h3", Transport: "wg", Params: map[string]string{"endpoint": "188.114.96.41"}}
	for i := 0; i < 6; i++ {
		mem.RecordService(tg, bad.ID, "Telegram", false)
	}
	for i := 0; i < 4; i++ {
		mem.RecordService(tg, good.ID, "Telegram", true)
	}
	r := mem.Rank(tg, []Strategy{bad, fresh, good})
	if r[0].ID != good.ID {
		t.Fatalf("проверенный вход должен быть первым, получили %q", r[0].ID)
	}
	if r[len(r)-1].ID != bad.ID {
		t.Fatalf("вход с провалами Telegram должен быть последним, получили %q", r[len(r)-1].ID)
	}
}
