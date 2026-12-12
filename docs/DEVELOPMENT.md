# Разработка PocketHub

Ветка подготовки `0.50.0-beta.2` — [`feature/sync-integration`](https://github.com/mishakov1c/PocketHub/tree/feature/sync-integration). Стек: Kotlin, Jetpack Compose, Room, JDK 17, Android SDK Platform 37, Build Tools 36.0.0 и Gradle 9.6.1.

Сборки и тесты выполняются только в [GitHub Actions](https://github.com/mishakov1c/PocketHub/actions/workflows/android.yml). Push в `feature/sync-integration` автоматически запускает **Android CI** без публикации. Релиз можно запросить явно первым заголовком коммита `[publish-beta] ...` или вручную через `workflow_dispatch` с параметром `publish_beta=true`. Публикация по-прежнему происходит только после полной регрессии и проверки подписанного обновления. Оба параметра ручного запуска по умолчанию выключены:

- `publish_beta=false`, `verify_signing=false` — unit-тесты, сборка dev APK, UI-тесты Android 35 и перенос из оригинального APK `0.11.0-dev` на синтетических данных. APK и отчёты доступны в артефактах.
- `publish_beta=false`, `verify_signing=true` — после регрессии дополнительно проверяются APK `0.50.0-beta.1` (`versionCode=17`), его SHA-256, сертификат и доступ к прежнему ключу.
- `publish_beta=true` — после регрессии CI подписывает `PocketHub-0.50.0-beta.2.apk` (`versionCode=18`), сверяет пакет и сертификат, устанавливает APK поверх `0.50.0-beta.1` на Android 35 и проверяет, что настройка модуля «Таймеры» сохранилась. После этого CI публикует `v0.50.0-beta.2` как pre-release, сверяет публичный APK с подписанным файлом и обновляет только `releases.json` в `main`. Размер и SHA-256 в каталоге сверяются с фактическим APK.

Для проверки подписи и публикации окружение `pockethub-release` должно разрешать `feature/sync-integration` и предоставлять `POCKETHUB_CERT_SHA256`, `POCKETHUB_KEYSTORE_BASE64` и `POCKETHUB_KEYSTORE_PASSWORD`. Перед запуском с публикацией проверьте это в настройках GitHub. Штатный перенос из `0.11.0-dev` остаётся отдельной проверкой и использует прежний архив из `v0.12.0-beta.1`.

Зависимости собираются из версий в `app/build.gradle.kts`; репозитории ограничены `google()` и `mavenCentral()`. Отдельного Gradle Wrapper и зафиксированных lockfile/verification-metadata пока нет. CI формирует дерево `releaseRuntimeClasspath` и проверяет разрешённые версии через OSV (`tools/check_dependencies.py`). Для полной checksum-верификации нужен отдельный согласованный шаг `gradle --write-verification-metadata sha256` с проверкой и коммитом результата; без него использовать `--dependency-verification=strict` нельзя.

Релизный CI проверяет новую версию на конкретном коммите. [Ручная приёмка отдельных срабатываний](release-0.50.0-beta.2.md#ручная-приёмка).

При предложении правок указывайте шаги воспроизведения, ожидаемый результат и версию Android. Не прикладывайте реальные резервные копии и журналы с личными данными.

- [План развития](../ROADMAP.md)
- [История изменений](../CHANGELOG.md)

