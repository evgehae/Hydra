package hydra

import (
	"encoding/json"
	"testing"
)

// Патч 110: опыт телефона (дата-центры адресов и входы, на которых проходил Telegram) попадает в экспорт в формате priors.json.
func TestExportPriorsEPColoAndTG(t *testing.T) {
	mem, _ := LoadMemory("")
	nk := "cell:25001"
	mem.NoteColo(nk, "188.114.96.41:2408", "HKG")
	mem.NoteColo(nk+"#tg", "162.159.192.3:2408", "FRA")
	for i := 0; i < 3; i++ {
		mem.RecordService(nk+"#tg", "wg/162.159.192.3:2408/h3", "Telegram", true)
	}
	mem.RecordService(nk+"#tg", "wg/188.114.96.41:2408/h3", "Telegram", false)
	out := map[string]struct {
		Seeds  []string          `json:"seeds"`
		EPColo map[string]string `json:"epcolo"`
	}{}
	if err := json.Unmarshal([]byte(mem.ExportPriors()), &out); err != nil {
		t.Fatal(err)
	}
	if got := out[nk].EPColo["188.114.96.41:2408"]; got != "HKG" {
		t.Fatalf("дата-центр адреса не попал в экспорт: %q", got)
	}
	if got := out[nk].EPColo["162.159.192.3:2408"]; got != "FRA" {
		t.Fatalf("запись ветки #tg должна экспортироваться под базовой сетью: %q", got)
	}
	tg := out[nk+"#tg"].Seeds
	if len(tg) != 1 || tg[0] != "wg/162.159.192.3:2408/h3" {
		t.Fatalf("в посевах TG-ветки должен быть только вход, на котором Telegram проходил: %v", tg)
	}
}

// Опыт других телефонов оператора (epcolo из общей базы) помогает ветке #tg, пока своих сведений нет.
func TestRemoteEPColoHelpsTG(t *testing.T) {
	if err := SetRemotePriors([]byte(`{"cell:25001":{"epcolo":{"188.114.96.41:2408":"HKG","8.47.69.1:2408":"FRA"}}}`)); err != nil {
		t.Fatal(err)
	}
	defer SetRemotePriors([]byte(`{}`))
	if got := remoteEPColo("cell:25001#tg", "8.47.69.1:2408"); got != "FRA" {
		t.Fatalf("запись базовой сети должна быть видна ветке #tg, получили %q", got)
	}
	SetTGPin("")
	SetTGColoHint("FRA,AMS")
	mem, _ := LoadMemory("")
	a := Strategy{ID: "wg/188.114.96.41:2408/h3", Transport: "wg", Params: map[string]string{"endpoint": "188.114.96.41:2408"}}
	b := Strategy{ID: "wg/8.47.69.1:2408/h3", Transport: "wg", Params: map[string]string{"endpoint": "8.47.69.1:2408"}}
	r := mem.Rank("cell:25001#tg", []Strategy{a, b})
	if r[0].ID != b.ID {
		t.Fatalf("адрес, который у оператора ведёт во FRA, должен идти первым, получили %q", r[0].ID)
	}
}
