# PocketHub

PocketHub — приложение для Android с локальными напоминаниями и отключаемым модулем таймеров: Помодоро и Табата. Можно настроить повторы напоминаний, сохранить пресеты Табаты и подписать упражнения в каждом раунде. Для работы не нужна учётная запись.

## Установка и обновление

Нужен Android 8.0 или новее. Скачайте [PocketHub 0.12.0-beta.1 (APK)](https://github.com/mishakov1c/PocketHub/releases/download/v0.12.0-beta.1/PocketHub-0.12.0-beta.1.apk) со [страницы бета-релиза](https://github.com/mishakov1c/PocketHub/releases/tag/v0.12.0-beta.1) и откройте его на устройстве. Архив `legacy-transfer-fixture.zip` на той же странице предназначен для автоматической проверки миграции.

- **Первая установка:** для доставки напоминаний разрешите уведомления, а для точного расписания — системный доступ «Будильники и напоминания», если Android его запрашивает. Энергосбережение некоторых прошивок может задерживать доставку.
- **Ранее установлена `0.11.0-dev`:** бета установится рядом со старой версией. Сохраните старое приложение и перенесите данные по [инструкции](https://github.com/mishakov1c/PocketHub/blob/v0.12.0-beta.1/docs/transfer-from-0.11.md).
- **Уже установлена бета:** последующие сборки релизной линии обновляются поверх неё с сохранением данных при той же подписи. Резервную копию можно создать в **Настройки → Перенос данных**.

## Разработка

Актуальный код доступен в `main`; дальнейшая разработка продолжается в [`feature/android-reminder-notifications`](https://github.com/mishakov1c/PocketHub/tree/feature/android-reminder-notifications). Исходники опубликованной беты зафиксированы в [теге `v0.12.0-beta.1`](https://github.com/mishakov1c/PocketHub/tree/v0.12.0-beta.1). Стек: Kotlin, Jetpack Compose, Room, JDK 17, Android SDK Platform 37, Build Tools 36.0.0 и Gradle 9.6.1.

Сборки и тесты выполняются в [GitHub Actions](https://github.com/mishakov1c/PocketHub/actions/workflows/android.yml). Для полной регрессии сопровождающий запускает **Android CI** с `publish_beta=false`: unit-тесты, сборка dev APK, UI-тесты Android 35 и перенос из оригинального APK `0.11.0-dev` на синтетических данных. На рабочей ветке `verify_signing=true` дополнительно проверяет опубликованный APK и доступ к ключу подписи без выпуска релиза. Dev APK и отчёты доступны в артефактах запуска.

При предложении правок указывайте шаги воспроизведения, ожидаемый результат и версию Android. Не прикладывайте реальные резервные копии и журналы с личными данными.

- [План развития](ROADMAP.md)
- [Изменения в бета-версии](https://github.com/mishakov1c/PocketHub/releases/tag/v0.12.0-beta.1)

## Лицензия

[GNU General Public License, версия 3](LICENSE). Идентификатор SPDX: `GPL-3.0-only`.
