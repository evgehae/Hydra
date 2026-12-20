package hydra

import (
	"strings"
	"sync/atomic"
)

// Патч 106: подсказки для TG-туннеля (ветка памяти «…#tg»).
//
// Раньше TG-туннель после каждого перезапуска (ползунок, смена сети) искал вход почти вслепую: Rank знал о ветке «#tg»
// только то, что TG-движок сам успел записать, поэтому адреса, которые в этой сети заведомо ведут в HEL (запрещён
// для TG-туннеля), снова пробовались по ~20 с, а вход, на котором Telegram только что работал, мог оказаться не первым.
//
//   - tgPin: вход, на котором Telegram проходил в этой сети в последний раз. Rank ставит его первым.
//   - tgColoHint: дата-центры, разрешённые TG-туннелю. Адрес, который по базовой сети ведёт в один из них, получает
//     небольшой бонус, адрес, который ведёт в другой (HEL, DME…), штраф: пробуем сначала тех, кто хотя бы туда попадает.
var (
	tgPin      atomic.Value // string
	tgColoHint atomic.Value // []string
)

// SetTGPin задаёт идентификатор стратегии, которую TG-движок должен попробовать первой ("" — не задано).
func SetTGPin(id string) { tgPin.Store(id) }

// SetTGColoHint задаёт список дата-центров, разрешённых TG-туннелю («FRA,AMS,HKG»).
func SetTGColoHint(colos string) { tgColoHint.Store(ParseColoList(colos)) }

// tgBonusLocked — добавка к оценке стратегии в ветке «#tg». Вызывать под m.mu.
func (m *Memory) tgBonusLocked(net string, s Strategy) float64 {
	bonus := 0.0
	if pin, _ := tgPin.Load().(string); pin != "" && pin == s.ID {
		bonus += 5
	}
	// Патч 108: собственный опыт TG-ветки с Telegram важнее общих бонусов. Вход, на котором Telegram в этой сети чаще
	// молчал, чем отвечал (МТС 20.12: 188.114.97.3 — 1/7, 188.114.96.41 — 1/8), не должен снова идти впереди непробованных.
	// Вход, который стабильно пропускал (Билайн Wi-Fi: 188.114.96.41 — 11/0), наоборот, идёт впереди.
	prefix := net + "|" + s.ID + "|"
	tgOK, tgFail := 0, 0
	for k, st := range m.Svc {
		if strings.HasPrefix(k, prefix) && strings.Contains(strings.ToLower(k[len(prefix):]), "telegram") {
			tgOK += st.OK
			tgFail += st.Fail
		}
	}
	switch {
	case tgFail >= 4 && tgOK*3 < tgFail:
		bonus -= 1.0
	case tgOK >= 3 && tgFail*3 <= tgOK:
		bonus += 0.5
	}
	ep := s.Params["endpoint"]
	if ep == "" {
		return bonus
	}
	w := 1.0
	kc := m.knownColoLocked(net, ep)
	if kc == "" { // патч 110: своих сведений нет — берём опыт других телефонов этого оператора (слабее живого)
		kc = remoteEPColo(net, ep)
		w = 0.6
	}
	if kc == "" {
		return bonus
	}
	allow, _ := tgColoHint.Load().([]string)
	if len(allow) == 0 {
		return bonus
	}
	for _, c := range allow {
		if strings.EqualFold(c, kc) {
			return bonus + 0.3*w
		}
	}
	return bonus - 0.6*w
}
