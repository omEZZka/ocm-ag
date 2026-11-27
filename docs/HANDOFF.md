# ocm-ag — выжимка проекта

Короткая память для новых сессий. Полные детали — в README.md и docs/SIGNING.md.

## Что это

Отдельное Android-приложение: интерфейс OpenCode Mobile без изменений, но модель отвечает
через официальный Antigravity CLI, под квотой аккаунта Google пользователя. Не зависит от
установленных OpenCode/Antigravity, ставится рядом с OCM.

- Репозиторий: `omEZZka/ocm-ag`, ветка `main`
- База: `omEZZka/OCM` @ `c934423` (OCM 2.30.0, MIT), код в `/root/ocm-ag`
- Пакет: `app.ocmag`; namespace Kotlin оставлен `app.opencodemob` (файлы не переименовывались)
- Label `ocm-ag`, versionName `1.0.0`, versionCode `1000 + номер run`
- Установочный APK: `/sdcard/Download/ocm-ag/ocm-ag-1.0.0-1002.apk` (build-2)

## Архитектура

```
UI (без изменений)
 └ opencode serve 1.x (proot, Ubuntu 24.04 arm64)
    └ provider "antigravity" → 127.0.0.1:<port>/v1
       └ AgShim (Kotlin, локальный OpenAI-совместимый шлюз)
          └ agy acp (официальный CLI, JSON-RPC по stdio)
             └ аккаунт Google → квота Antigravity
```

Ключевое: мы **не** реверсим закрытый API Google. Работаем через документированный ACP.

## Файлы

Добавлены:
- `app/src/main/java/app/opencodemob/Antigravity.kt` — загрузка `agy`, вход, ACP-клиент, модели, `ask()`
- `app/src/main/java/app/opencodemob/AgShim.kt` — `/v1/responses`, `/v1/chat/completions`, `/v1/models`, Bearer-токен
- `docs/SIGNING.md`, `scripts/setup-signing.sh`

Изменены:
- `Runtime.kt` — `prootCmdSplit()` (stdout/stderr не сливаются, иначе ломается JSON-RPC) и `ensureAntigravity()` (провайдер в `opencode.json`)
- `OpenCodeService.kt` — `AgShim.start()` + `Antigravity.bootstrap()` (загрузка/вход/модели)
- `MainActivity.kt` — в `onResume()` подхват кода входа из буфера обмена
- `app/build.gradle.kts` — `applicationId app.ocmag`, GITHUB_REPO, подпись без fallback
- `.github/workflows/build.yml`, `README.md`, `.gitignore`

## Поведение

- **Модели:** из `session/new` → `models.availableModels` (то, что доступно профилю). Кэш в
  Prefs `agModelsJson`, пишется в `opencode.json` как `provider.antigravity.models`.
  Модель по умолчанию `antigravity/<первая>`; если списка нет — `auto`.
- **Вход:** `agy acp --login` печатает OAuth-ссылку → браузер → пользователь копирует код →
  возвращается в приложение → код уходит в stdin `agy`. Новых экранов нет.
- **Без стриминга:** ответ копится и отдаётся одним дельта-блоком.
- **agy в APK не вшит:** скачивается при первом использовании с официального манифеста
  (`.../manifests/linux_arm64.json`), кладётся в `rootfs/usr/local/bin/agy`.
- **Разрешения агента** авто-подтверждаются (`allow_once`) — отдельного UI для них нет.
- **Промпт:** вся история opencode сплющивается в один текст (вложенный агент).

## Подпись (важно)

Один ключ на все релизы, временных ключей нет — без ключа `assembleRelease` падает.

- Ключ вне репозитория: `/root/ocm-ag-signing/ocmag-release.jks`, пароль `password.txt` (600)
- alias `ocmag`, SHA-1 `E3:06:CC:85:D3:21:D3:B0:0A:EF:3D:28:7D:C2:22:F4:0E:10:CD:37`
- Секреты репозитория: `KEYSTORE_BASE64`, `KEYSTORE_PASSWORD`, `KEYSTORE_ALIAS`

## Среда на телефоне (Ubuntu 24.04 arm64)

- JDK 17: `/usr/lib/jvm/java-17-openjdk-arm64`
- Gradle 8.10.2: `/opt/gradle/gradle-8.10.2/bin/gradle`
- SDK: `/root/android-sdk` (platform 35, build-tools 34.0.0); `local.properties` → `sdk.dir`
- **Обязательно** `-Pandroid.aapt2FromMavenOverride=/root/aapt2-arm64/aapt2` (штатный aapt2 не стартует)
- GitHub-токен: `/root/.gh_token` (600). `gh` не установлен — только curl к API.
  Для push: `GIT_ASKPASS=/tmp/opencode/askpass.sh git push`

Сборка локально:

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64 ANDROID_HOME=/root/android-sdk
export KEYSTORE_PASSWORD="$(cat /root/ocm-ag-signing/password.txt)"
/opt/gradle/gradle-8.10.2/bin/gradle :app:assembleRelease --no-daemon \
  -Pandroid.aapt2FromMavenOverride=/root/aapt2-arm64/aapt2
```

Локальный APK без `assets/rootfs.tar.xz` не запускается: rootfs и proot собирает CI
(`scripts/build-runtime.sh`, docker + qemu). Установочный APK берётся из Releases.

## Проверено

- `agy` 1.5.18: `initialize` отвечает, приходят `authMethods` (`oauth-personal`), `--login`
  печатает OAuth-ссылку, без входа `session/new` → `Authentication required`
- Локально: `compileDebugKotlin`, `assembleDebug`, подписанный `assembleRelease`
- `tests/check-bridge.py` (108 методов) и `node --check` всех JS
- CI run 45959910750 → релиз `build-2`, APK 152 МБ, подпись совпадает с ключом

## Не проверено

- запуск `agy` внутри proot на телефоне и полный `session/prompt`
- фактический расход квоты Antigravity через этот путь
- автоподхват кода из буфера на конкретной прошивке
- переключение модели: сначала `session/set_model`, при ошибке fallback на промпт `/model <id>`

## Если что-то менять

- Модели не появились → проверить Prefs `agLoggedIn`, `agStatus`, `agy-login.log` в filesDir
- Ошибка входа → `agy acp --login` вручную внутри proot
- Не собирается release → нет `keystore/ocmag-release.jks` или `KEYSTORE_PASSWORD`
- Не стартует aapt2 → забыт `-Pandroid.aapt2FromMavenOverride`
