# Hydra

Свой VPN-клиент для Android на базе Cloudflare WARP (MASQUE / WireGuard) с обходом DPI.

- Ядро — Go (корень репозитория, пакет `hydra`; обёртка для Android — `mobile/`, сборка через gomobile с тегом `usque`).
- Приложение — Kotlin / Jetpack Compose (`app/`).
- Сборка APK — GitHub Actions (`.github/workflows/build.yml`), только ветка `main`.
- История изменений — `CHANGELOG.md`.
- `tools/collector/` — пример сервера сбора опыта (в приложение не входит).

Главное правило: запрещённые дата-центры (по умолчанию DME) не принимаются ни в одном режиме, кроме явного временного «Подключиться всё равно».
