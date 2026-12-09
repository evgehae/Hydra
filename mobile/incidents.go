package mobile

import (
	"path/filepath"

	hydra "hydra/core"
)

// IncidentInit включает файл инцидентов (вызывается при старте приложения, до запуска туннеля).
func IncidentInit(dir string) { hydra.SetIncidentFile(filepath.Join(dir, "incidents.log")) }

// IncidentAdd — Kotlin-сторона записывает происшествие (вылет, лечение, команды службы).
func IncidentAdd(kind, msg string) { hydra.Incident(kind, "%s", msg) }

// IncidentLog — последние n строк файла инцидентов.
func IncidentLog(n int) string { return hydra.IncidentText(n) }
