# Подпись релизов

Workflow `build.yml` собирает **подписанный** release-APK и падает, если секреты не заданы. Подпись должна быть **одной и той же** во всех сборках: иначе Android не поставит обновление поверх предыдущей версии (придётся удалять приложение вместе с аккаунтами).

## Секреты репозитория
Settings → Secrets and variables → Actions → New repository secret:

| Секрет | Что это |
|---|---|
| `HYDRA_KEYSTORE_BASE64` | файл `.jks` в base64 (одной строкой) |
| `HYDRA_KEYSTORE_PASSWORD` | пароль хранилища |
| `HYDRA_KEY_ALIAS` | имя ключа внутри хранилища |
| `HYDRA_KEY_PASSWORD` | пароль ключа |

## Создать хранилище (один раз)
```
keytool -genkeypair -v -keystore hydra-release.jks -alias hydra -keyalg RSA -keysize 4096 -validity 10000
base64 -w0 hydra-release.jks    # вывод вставить в секрет HYDRA_KEYSTORE_BASE64
```

## Важно
- Файл `.jks` и пароли **не коммитить**. Храните копию хранилища и паролей отдельно, в надёжном месте.
- Потеряли ключ: обновить уже установленные копии нельзя, только поставить заново с другой подписью.
