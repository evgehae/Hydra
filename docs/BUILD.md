# Сборка

## Как собирается в GitHub Actions
Workflow `build.yml` (на push в `main` или вручную): ставит Go и JDK 17, подключает `usque@v1.3.1` (`go get`, перенос `replace`-директив, `go mod tidy`), проверяет ядро (`go vet` и `go test` с тегом `usque`), собирает AAR через `gomobile bind`, затем подписанный release-APK (см. `SIGNING.md`) и публикует релиз `v<номер запуска>`.

## Локально (ПК или Termux)
Нужны: Go 1.22+, JDK 17, Android SDK 35 и NDK, `gomobile`. Шаги те же, что в workflow:

1. Зависимости ядра (в репозитории нет `go.sum`):
   `go get github.com/inipew/usque@v1.3.1`, затем перенос `replace`-директив из `go.mod` usque (см. шаг «Подключить usque» в `.github/workflows/build.yml`) и `go mod tidy`.
2. Проверка ядра без Android: `go vet -tags usque ./...` и `go test -tags usque ./...`.
3. AAR: `go install golang.org/x/mobile/cmd/gomobile@latest`, `gomobile init`, `go get golang.org/x/mobile/bind`, затем
   `gomobile bind -tags usque -target=android/arm,android/arm64 -androidapi 26 -o app/libs/hydra.aar ./mobile`.
4. APK: `gradle :app:assembleDebug` (debug не требует ключа подписи).

Без шагов 1 и 3 приложение не соберётся: `app/libs/hydra.aar` в репозитории нет. Шаги 1–2 не требуют Android SDK и подходят для быстрой проверки ядра.

`go mod tidy` меняет `go.mod` и создаёт `go.sum` в вашей копии. Не коммитьте их, пока не решено, как закреплять версии.

## Версии
`versionCode` задаёт CI (`-PversionCode=<номер запуска>`), `versionName` — `3.<versionCode>`. Версия ядра (`hydra-core …`) отдельная, она показывается в отчёте.
