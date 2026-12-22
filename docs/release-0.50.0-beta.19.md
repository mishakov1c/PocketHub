## Русский

- В настройках синхронизации напоминаний появился добровольно подключаемый «Сигнал с ПК». Привязанный AppShelf может попросить PocketHub проверить облако через ntfy/UnifiedPush без Google. Сигнал не содержит текста напоминаний или облачных реквизитов. По умолчанию функция выключена.
- Уведомления о напоминаниях, уже загруженных на телефон, по-прежнему работают отдельно. Сигнал ускоряет проверку новых записей, но не гарантирует, что Android завершит обмен сразу.
- В «О приложении» заметки к обновлению показываются только на языке интерфейса. Старые заметки без языковых разделов отображаются как есть.

## English

- Reminder sync has an opt-in PC wake signal. A paired AppShelf can request a PocketHub cloud check through ntfy/UnifiedPush without Google. The signal contains no reminder text or cloud credentials. It is off by default.
- Existing local reminder delivery is unchanged. The wake signal requests a cloud check; Android may still defer or interrupt the exchange.
- About shows tagged release notes only in the interface language and preserves older notes without language sections.
