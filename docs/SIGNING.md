# Подпись ocm-ag

У ocm-ag **один ключ на всё время жизни приложения**. Каждый релиз подписывается им же,
поэтому новые APK ставятся поверх старых, а обновления по воздуху работают. Временных
ключей сборка не создаёт: без ключа `assembleRelease` падает.

## Что нужно один раз

1. Сгенерировать ключ (JDK 17):

   ```bash
   keytool -genkeypair -v \
     -keystore ocmag-release.jks \
     -alias ocmag \
     -keyalg RSA -keysize 4096 -validity 36500 \
     -dname "CN=ocm-ag, O=ocm-ag, C=RU"
   ```

   Пароль вводится интерактивно. Запишите его: он понадобится как секрет репозитория.

2. Положить ключ в секреты GitHub:

   ```bash
   base64 -w0 ocmag-release.jks | gh secret set KEYSTORE_BASE64 --repo <owner>/ocm-ag
   gh secret set KEYSTORE_PASSWORD --repo <owner>/ocm-ag
   # если alias не ocmag:
   gh secret set KEYSTORE_ALIAS --repo <owner>/ocm-ag
   ```

   Или готовый скрипт: `bash scripts/setup-signing.sh <owner>/ocm-ag ocmag-release.jks`.

3. Сохраните `ocmag-release.jks` в надёжном месте. Потеря ключа означает, что новые
   версии не установятся поверх старых — придётся удалять приложение.

## Локальная сборка

```bash
export KEYSTORE_PASSWORD=...
gradle :app:assembleRelease
```

Файл ключа ищется по пути `keystore/ocmag-release.jks` (или его подкладывает CI из секрета).

## Отпечаток

CI печатает SHA-1 ключа в шаге «Signing key». Один и тот же SHA-1 должен быть у всех
релизов — это и есть проверка, что ключ не менялся.
