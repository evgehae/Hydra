package mobile

import (
	"os"
	"path/filepath"
	"regexp"
	"strings"
	"sync"

	hydra "hydra/core"
)

// Патч 39: настоящие слоты пула «Особых подключений».
// Слот = свой аккаунт WARP (отдельный файл slot_<id>.json, отдельный ключ) + «вкус» стратегий
// (spec вида "wg:q3,q3r", "wg:j4", "h3:*", "h2:*"). Раньше слоты были только подписями в приложении,
// а ядро всегда поднимало одни и те же аккаунт №1 и стратегию.

var (
	slotMu   sync.Mutex
	slotCur  string
	slotSpec string
)

var slotIDRe = regexp.MustCompile(`^[a-z0-9]{1,16}$`)

func slotPath(dir, id string) string { return filepath.Join(dir, "slot_"+id+".json") }

// SetPoolSlot выбирает слот, на котором ядро поднимется при следующем StartTunnel.
// Пустой id — обычный режим (глобальные аккаунты, все стратегии).
func SetPoolSlot(id, spec string) {
	slotMu.Lock()
	slotCur = strings.TrimSpace(id)
	slotSpec = strings.TrimSpace(spec)
	slotMu.Unlock()
}

func currentSlot() (string, string) {
	slotMu.Lock()
	defer slotMu.Unlock()
	return slotCur, slotSpec
}

// RegisterSlotReport регистрирует НОВЫЙ аккаунт WARP для слота (wg=true — WireGuard, иначе MASQUE).
// Формат ответа как у RegisterReport: первая строка "OK" или "FAIL <вид>".
func RegisterSlotReport(dir, id string, wg bool) string {
	if !slotIDRe.MatchString(id) {
		return "FAIL internal\nплохой id слота"
	}
	return registerReport(slotPath(dir, id), wg)
}

// SlotAccountID — ID аккаунта слота или "" (слота нет).
func SlotAccountID(dir, id string) string {
	if !slotIDRe.MatchString(id) {
		return ""
	}
	a, err := hydra.LoadAccount(slotPath(dir, id))
	if err != nil || a == nil {
		return ""
	}
	return a.ID
}

// ExportSlotConfig — текст конфигурации слота для «Подробно».
func ExportSlotConfig(dir, id string) string {
	if !slotIDRe.MatchString(id) {
		return ""
	}
	a, err := hydra.LoadAccount(slotPath(dir, id))
	if err != nil || a == nil {
		return ""
	}
	if a.Kind == "wg" {
		return a.WGConfig()
	}
	return "# MASQUE-аккаунт WARP\n# id: " + a.ID + "\n# адрес в туннеле: " + stripMask(a.AddrV4) + "\n"
}

// FinalizeSlotAmnezia — патч 67: после регистрации WG наложить j4+I1, вернуть .conf.
func FinalizeSlotAmnezia(dir, id string) string {
	if !slotIDRe.MatchString(id) {
		return ""
	}
	path := slotPath(dir, id)
	a, err := hydra.LoadAccount(path)
	if err != nil || a == nil || a.Kind != "wg" {
		return ""
	}
	hydra.ApplyAmneziaClientProfile(a)
	_ = a.Save(path)
	return a.WGConfig()
}

// ImportSlotConfig — сохранить сторонний WireGuard/WARP .conf в слот пула.
// Пустой ответ — успех; иначе текст ошибки. Патч 63.
func ImportSlotConfig(dir, id, text string) string {
	if !slotIDRe.MatchString(id) {
		return "плохой id слота"
	}
	a, err := hydra.ParseWGConfig(text)
	if err != nil {
		return err.Error()
	}
	if err := a.Save(slotPath(dir, id)); err != nil {
		return err.Error()
	}
	return ""
}

// DeleteSlot удаляет аккаунт слота.
func DeleteSlot(dir, id string) {
	if !slotIDRe.MatchString(id) {
		return
	}
	os.Remove(slotPath(dir, id))
}

// slotMatch: подходит ли стратегия под «вкус» слота. spec: "<семейство>:<псевдонимы через запятую или *>",
// семейство — первый сегмент ID стратегии: wg, h3, h2.
func slotMatch(spec, id string) bool {
	if spec == "" {
		return true
	}
	parts := strings.SplitN(spec, ":", 2)
	if !strings.HasPrefix(id, parts[0]+"/") {
		return false
	}
	if len(parts) < 2 || parts[1] == "" || parts[1] == "*" {
		return true
	}
	alias := id[strings.LastIndex(id, "/")+1:]
	if j := strings.Index(alias, "@"); j >= 0 {
		alias = alias[:j]
	}
	for _, a := range strings.Split(parts[1], ",") {
		if alias == strings.TrimSpace(a) {
			return true
		}
	}
	return false
}
