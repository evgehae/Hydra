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
	ep := s.Params["endpoint"]
	if ep == "" {
		return bonus
	}
	kc := m.knownColoLocked(net, ep)
	if kc == "" {
		return bonus
	}
	allow, _ := tgColoHint.Load().([]string)
	if len(allow) == 0 {
		return bonus
	}
	for _, c := range allow {
		if strings.EqualFold(c, kc) {
			return bonus + 0.3
		}
	}
	return bonus - 0.6
}
