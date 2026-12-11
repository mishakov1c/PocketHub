# Разработка PocketHub

Ветка beta.2 — [`feature/beta-0.12.0-2`](https://github.com/mishakov1c/PocketHub/tree/feature/beta-0.12.0-2); синхронизация разрабатывается отдельно. Стек: Kotlin, Jetpack Compose, Room, JDK 17, Android SDK Platform 37, Build Tools 36.0.0 и Gradle 9.6.1.

Сборки и тесты выполняются в [GitHub Actions](https://github.com/mishakov1c/PocketHub/actions/workflows/android.yml). Для полной регрессии сопровождающий запускает **Android CI** с `publish_beta=false`: unit-тесты, сборка dev APK, UI-тесты Android 35 и перенос из оригинального APK `0.11.0-dev` на синтетических данных. На рабочей ветке `verify_signing=true` дополнительно проверяет опубликованный APK beta.1 и доступ к ключу подписи. Dev APK и отчёты доступны в артефактах запуска.

С `publish_beta=true` после полной регрессии CI подписывает beta.2, сверяет подпись с опубликованной beta.1, проверяет обновление поверх неё на Android 35 и публикует pre-release. Затем CI сверяет публичный APK с подписанным файлом, формирует `releases.json` из метаданных релизов и обновляет только этот файл в `main`. Android-клиент читает статический каталог через `raw.githubusercontent.com`.

При предложении правок указывайте шаги воспроизведения, ожидаемый результат и версию Android. Не прикладывайте реальные резервные копии и журналы с личными данными.

- [План развития](../ROADMAP.md)
- [История изменений](../CHANGELOG.md)

