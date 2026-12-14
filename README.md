<div align="center">
  <img src="assets/icons/pockethub.png" width="112" alt="PocketHub">

  <h1>PocketHub</h1>
  <p>Напоминания и таймеры для Android в одном приложении.</p>

  <a href="https://github.com/mishakov1c/PocketHub/releases"><img alt="Скачать APK" src="https://img.shields.io/badge/Скачать-APK-2ea44f?style=for-the-badge"></a>
  <a href="LICENSE"><img alt="GPL-3.0-only" src="https://img.shields.io/badge/Лицензия-GPL--3.0-blue?style=for-the-badge"></a>

  Android 8.0+ · Без учётной записи · Открытый исходный код
</div>

PocketHub помогает организовать повседневные дела, сосредоточиться на работе и проводить интервальные тренировки. Данные хранятся локально на устройстве.

## Скриншоты

Главный экран, Табата и дневник тренировок в [0.50.0-beta.11](https://github.com/mishakov1c/PocketHub/releases/tag/v0.50.0-beta.11). Снимки сделаны в эмуляторе Android на тестовых данных.

<p align="center">
  <a href="docs/screenshots/home.png"><img src="docs/screenshots/home.png" width="31%" alt="Главный экран с напоминаниями и двумя работающими таймерами"></a>
  <a href="docs/screenshots/tabata.png"><img src="docs/screenshots/tabata.png" width="31%" alt="Табата: обратный отсчёт для приседаний с гантелями, следующее упражнение — планка"></a>
  <a href="docs/screenshots/workout-entry.png"><img src="docs/screenshots/workout-entry.png" width="31%" alt="Новая запись в дневнике: отдельные поля для повторов в двух подходах и дополнительного веса"></a>
</p>

## Возможности

### Напоминания
- Разовые и повторяющиеся напоминания.
- Настройка расписания и уведомления.

### Таймеры

| Помодоро | Табата |
| :---: | :---: |
| <img src="assets/icons/pomodoro.png" width="72" alt="Помодоро"> | <img src="assets/icons/tabata.png" width="72" alt="Табата"> |
| Интервалы работы и отдыха | Интервальные тренировки с настраиваемыми раундами |
| Настраиваемая продолжительность этапов | Пресеты, названия упражнений и настройка размера текста |

Модуль таймеров можно отключить, если он не нужен. Для таймеров предусмотрены звуковые сигналы и вибрация.

### Данные
- Локальное хранение без обязательной регистрации.
- Резервное копирование и перенос данных через файл.

## Скачать и установить

PocketHub находится на стадии бета-тестирования.

**[Скачать актуальную версию APK](https://github.com/mishakov1c/PocketHub/releases)**

1. Скачайте файл APK со страницы релиза.
2. Откройте его на устройстве Android 8.0 или новее. При необходимости разрешите установку из выбранного источника.
3. Разрешите уведомления и, если система запрашивает, доступ «Будильники и напоминания».

Ограничения энергосбережения некоторых прошивок могут задерживать уведомления.

При обновлении рекомендуется предварительно сохранить резервную копию: **Настройки → Перенос данных**.

Если у вас установлена старая версия `0.11.0-dev`, воспользуйтесь [инструкцией по переносу данных](docs/transfer-from-0.11.md).

## Развитие проекта

- [План развития (ROADMAP)](ROADMAP.md)
- [История релизов](https://github.com/mishakov1c/PocketHub/releases)
- [Сообщить об ошибке или предложить улучшение](https://github.com/mishakov1c/PocketHub/issues)

## Для разработчиков

Kotlin · Jetpack Compose · Room

[Документация по разработке и CI](docs/DEVELOPMENT.md)

## Лицензия

[GNU General Public License v3.0](LICENSE) — `GPL-3.0-only`.
