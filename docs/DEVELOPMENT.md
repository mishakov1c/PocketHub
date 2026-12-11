# Разработка PocketHub

Ветка подготовки `0.20.0-beta.1` — [`feature/sync-integration`](https://github.com/mishakov1c/PocketHub/tree/feature/sync-integration). Стек: Kotlin, Jetpack Compose, Room, JDK 17, Android SDK Platform 37, Build Tools 36.0.0 и Gradle 9.6.1.

Сборки и тесты выполняются только в [GitHub Actions](https://github.com/mishakov1c/PocketHub/actions/workflows/android.yml). Сопровождающий вручную запускает **Android CI** для `feature/sync-integration`. Оба параметра по умолчанию выключены:

- `publish_beta=false`, `verify_signing=false` — unit-тесты, сборка dev APK, UI-тесты Android 35 и перенос из оригинального APK `0.11.0-dev` на синтетических данных. APK и отчёты доступны в артефактах.
- `publish_beta=false`, `verify_signing=true` — после регрессии дополнительно проверяются APK `0.12.0-beta.4` (`versionCode=14`), его SHA-256, сертификат и доступ к прежнему ключу.
- `publish_beta=true` — после регрессии CI подписывает `PocketHub-0.20.0-beta.1.apk` (`versionCode=15`), сверяет пакет и сертификат, устанавливает APK поверх `0.12.0-beta.4` на Android 35 и проверяет, что настройка модуля «Таймеры» сохранилась. После этого CI публикует `v0.20.0-beta.1` как pre-release, сверяет публичный APK с подписанным файлом и обновляет только `releases.json` в `main`. Размер и SHA-256 в каталоге сверяются с фактическим APK.

Для проверки подписи и публикации окружение `pockethub-release` должно разрешать `feature/sync-integration` и предоставлять `POCKETHUB_CERT_SHA256`, `POCKETHUB_KEYSTORE_BASE64` и `POCKETHUB_KEYSTORE_PASSWORD`. Перед запуском с публикацией проверьте это в настройках GitHub. Штатный перенос из `0.11.0-dev` остаётся отдельной проверкой и использует прежний архив из `v0.12.0-beta.1`.

Базовый [CI №48777579152](https://github.com/mishakov1c/PocketHub/actions/runs/48777579152) пройден на `a32feda`, до подготовки версии `0.20.0-beta.1`. Для релизного коммита нужен отдельный запуск. [Ручная приёмка расширенных расписаний](release-0.20.0-beta.1.md#ручная-приёмка).

При предложении правок указывайте шаги воспроизведения, ожидаемый результат и версию Android. Не прикладывайте реальные резервные копии и журналы с личными данными.

- [План развития](../ROADMAP.md)
- [История изменений](../CHANGELOG.md)

