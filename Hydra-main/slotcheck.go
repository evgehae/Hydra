package hydra

import "sort"

// Патч 73: помощники проверки аккаунтов слотов.

// onProbation: аккаунт слота ещё ни разу не поднял туннель — его неудачи не записываются в память сети.
func (e *Engine) onProbation() bool { return e.cfg.Probation && !e.everUp.Load() }

// ProvenWG — до max стратегий WireGuard, на которых эта сеть пропускает данные: текущая, затем по свежести успеха.
func (e *Engine) ProvenWG(max int) []Strategy {
	if e.cfg.NetKey == nil || e.cfg.Mem == nil {
		return nil
	}
	nk := e.cfg.NetKey()
	cur := e.Status().Strategy
	type rec struct {
		s  Strategy
		at int64
	}
	var found []rec
	for _, s := range e.allStrategies(nk) {
		if s.Transport != "wg" {
			continue
		}
		if s.ID == cur {
			found = append(found, rec{s, 1<<62})
			continue
		}
		if ok, _, last, _, has := e.cfg.Mem.Stat(nk, s.ID); has && ok > 0 {
			found = append(found, rec{s, last.Unix()})
		}
	}
	sort.SliceStable(found, func(i, j int) bool { return found[i].at > found[j].at })
	var out []Strategy
	for i := 0; i < len(found) && i < max; i++ {
		out = append(out, found[i].s)
	}
	return out
}
