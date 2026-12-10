# Разработка PocketHub

Актуальный код доступен в `main`; дальнейшая разработка продолжается в [`feature/android-reminder-notifications`](https://github.com/mishakov1c/PocketHub/tree/feature/android-reminder-notifications). Исходники опубликованной беты зафиксированы в [теге `v0.12.0-beta.1`](https://github.com/mishakov1c/PocketHub/tree/v0.12.0-beta.1). Стек: Kotlin, Jetpack Compose, Room, JDK 17, Android SDK Platform 37, Build Tools 36.0.0 и Gradle 9.6.1.

Сборки и тесты выполняются в [GitHub Actions](https://github.com/mishakov1c/PocketHub/actions/workflows/android.yml). Для полной регрессии сопровождающий запускает **Android CI** с `publish_beta=false`: unit-тесты, сборка dev APK, UI-тесты Android 35 и перенос из оригинального APK `0.11.0-dev` на синтетических данных. На рабочей ветке `verify_signing=true` дополнительно проверяет опубликованный APK и доступ к ключу подписи без выпуска релиза. Dev APK и отчёты доступны в артефактах запуска.

При предложении правок указывайте шаги воспроизведения, ожидаемый результат и версию Android. Не прикладывайте реальные резервные копии и журналы с личными данными.

- [План развития](../ROADMAP.md)
- [Изменения в бета-версии](https://github.com/mishakov1c/PocketHub/releases/tag/v0.12.0-beta.1)

