package hydra

import (
	"encoding/json"
	"fmt"
	"strings"
	"time"
)

// ExperienceFile — «поделиться опытом»: без ключей и аккаунтов, только то, что учит генератор.
// Можно скинуть разработчику или влить в другое устройство через ImportExperience.
type ExperienceFile struct {
	Ver     int               `json:"ver"`
	Kind    string            `json:"kind"`
	Created string            `json:"created"`
	Note    string            `json:"note,omitempty"`
	// Nets: netKey → strategyID → {ok, fail, ms}
	Nets map[string]map[string]*expStat `json:"nets,omitempty"`
	// Genes: "net|wg.jc=4" → {ok, fail}
	Genes map[string]*expStat `json:"genes,omitempty"`
	// Hall: netKey → list of strategy ids that worked
	Hall map[string][]string `json:"hall,omitempty"`
	// Proven endpoints / ports seen in successful wg strategies
	Endpoints []string `json:"endpoints,omitempty"`
}

type expStat struct {
	OK   int `json:"ok"`
	Fail int `json:"fail"`
	Ms   int `json:"ms,omitempty"`
}

// ExportExperience собирает опыт из памяти (без секретов).
func ExportExperience(m *Memory, note string) ([]byte, error) {
	if m == nil {
		return nil, fmt.Errorf("нет памяти")
	}
	m.mu.Lock()
	defer m.mu.Unlock()
	ex := ExperienceFile{
		Ver:     1,
		Kind:    "hydra-experience",
		Created: time.Now().UTC().Format(time.RFC3339),
		Note:    strings.TrimSpace(note),
		Nets:    map[string]map[string]*expStat{},
		Genes:   map[string]*expStat{},
		Hall:    map[string][]string{},
	}
	seenEP := map[string]bool{}
	for nk, stmap := range m.Nets {
		if stmap == nil {
			continue
		}
		dst := map[string]*expStat{}
		for id, st := range stmap {
			if st == nil || (st.OK == 0 && st.Fail == 0) {
				continue
			}
			// не тащим id с ключами — только strategy id
			dst[id] = &expStat{OK: st.OK, Fail: st.Fail, Ms: int(st.EWMAms)}
			if st.OK > 0 && strings.HasPrefix(id, "wg/") {
				// wg/host:port/...
				parts := strings.Split(id, "/")
				if len(parts) >= 2 && strings.Contains(parts[1], ":") {
					ep := parts[1]
					if !seenEP[ep] {
						seenEP[ep] = true
						ex.Endpoints = append(ex.Endpoints, ep)
					}
				}
			}
		}
		if len(dst) > 0 {
			ex.Nets[nk] = dst
		}
	}
	for k, st := range m.Genes {
		if st == nil || (st.OK == 0 && st.Fail == 0) {
			continue
		}
		ex.Genes[k] = &expStat{OK: st.OK, Fail: st.Fail}
	}
	for nk, list := range m.Hall {
		var ids []string
		for _, r := range list {
			if r.S.ID != "" {
				ids = append(ids, r.S.ID)
			}
		}
		if len(ids) > 0 {
			ex.Hall[nk] = ids
		}
	}
	return json.MarshalIndent(ex, "", "  ")
}

// MergeExperience вливает чужой опыт в память (аддитивно, без затирания лучших).
func MergeExperience(m *Memory, data []byte) (int, error) {
	if m == nil {
		return 0, fmt.Errorf("нет памяти")
	}
	var ex ExperienceFile
	if err := json.Unmarshal(data, &ex); err != nil {
		return 0, err
	}
	if ex.Kind != "" && ex.Kind != "hydra-experience" {
		return 0, fmt.Errorf("не файл опыта Гидры")
	}
	added := 0
	m.mu.Lock()
	defer m.mu.Unlock()
	if m.Nets == nil {
		m.Nets = map[string]map[string]*stat{}
	}
	if m.Genes == nil {
		m.Genes = map[string]*stat{}
	}
	for nk, stmap := range ex.Nets {
		if m.Nets[nk] == nil {
			m.Nets[nk] = map[string]*stat{}
		}
		for id, es := range stmap {
			if es == nil {
				continue
			}
			st := m.Nets[nk][id]
			if st == nil {
				st = &stat{}
				m.Nets[nk][id] = st
			}
			st.OK += es.OK
			st.Fail += es.Fail
			if es.Ms > 0 && st.EWMAms <= 0 {
				st.EWMAms = float64(es.Ms)
			}
			added++
		}
	}
	for k, es := range ex.Genes {
		if es == nil {
			continue
		}
		st := m.Genes[k]
		if st == nil {
			st = &stat{}
			m.Genes[k] = st
		}
		st.OK += es.OK
		st.Fail += es.Fail
		added++
	}
	for nk, ids := range ex.Hall {
		for _, id := range ids {
			if id == "" {
				continue
			}
			if m.Nets[nk] == nil {
				m.Nets[nk] = map[string]*stat{}
			}
			st := m.Nets[nk][id]
			if st == nil {
				st = &stat{}
				m.Nets[nk][id] = st
			}
			if st.OK == 0 {
				st.OK = 1
				added++
			}
		}
	}
	m.saveSoonLocked()
	return added, nil
}
