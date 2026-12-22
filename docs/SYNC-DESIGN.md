# PocketHub synchronization — draft

Priority: 10/10. Separate beta after 0.12.0-beta.2.
Goal: free for developer and users, offline-first, no mandatory developer-operated backend.

## Proposed architecture
- SQLite remains the local source of truth. Never upload or overwrite the live database.
- Transport interface independent of provider; evaluate WebDAV, Yandex Disk and Google Drive before choosing.
- First scope: reminders, explicit active state and deletion. Timer presets are a subsequent candidate; running timers and device settings remain local.
- Stable record UUIDs, device identity, schema-versioned change envelopes, durable tombstones, idempotent application.
- Record local mutations and sync journal atomically. Do not advance remote cursor until local transaction commits.
- Conflict resolution must be deterministic and independent of unreliable device wall clocks; evaluate logical revisions and explicit concurrent edit/delete policy.
- Preserve unsent changes on failures; retry with bounded backoff. No destructive automatic reset.
- Credentials stored locally using Android Keystore-backed protection; never log credentials or personal payloads.
- Provider must support safe concurrent writes (conditional writes or immutable change objects); validate before implementation.
- First inspect existing Room entities, recurrence and completion semantics, backup/import and migrations. Design migration and tests before changing production tables.

## Acceptance
Two devices: offline creation, editing, completion, deletion, concurrent changes, retries, duplicate delivery, interrupted sync, reinstall/recovery, old schema, and no data loss.
All builds/tests via GitHub CI. Separate branch; merge/rebase beta.2 after its acceptance. No release until manual acceptance.

## Open decisions
Provider, authentication, remote encryption, conflict UX, sync frequency, scope beyond reminders, final version number. No provider selected yet.

## Existing schema audit (base 11b97bf)
Room database version 3, pockethub-reminders.db. Existing reminders already use a String primary key; verify UUID generation and legacy import before assuming all IDs are UUIDs. Preserve existing IDs during migration.
ReminderEntity fields: id, title, dueLocal, repeat, active, repeatDay, repeatMonth, hourInterval, lastHandledLocal.
ReminderRepository serializes save, setActive and delete using a shared mutationLock. DAO markHandled atomically records a delivered slot and disables once-only reminders. A delivery is not necessarily a user completion; do not conflate these concepts. Existing repository preserves active state and lastHandledLocal on ordinary edits, resets delivery state on schedule changes.
Proposed migration 3→4 adds separate sync metadata and outbox tables, leaving existing reminder columns intact. Audit all DAO writers (including receivers and backup restore) before implementation. Local user changes and outbox writes must share a Room transaction, not just a mutex. Remote apply must not enqueue the same change again.
Keep delivery bookkeeping device-local; once-only automatic deactivation must not propagate or suppress delivery on another device. No new completion field without a product decision. Existing active toggle and deletion are in scope.
Timer tables already share the database but remain unchanged in the first migration. No destructive migration.

## Approved backup transition
Keep existing manual export/import during transition. After stable synchronization is verified, remove manual export/import from the UI. Do not implement a separate manual restore mechanism for sync. Reinstall and new devices recover through the connected cloud. During transition, existing imports must not silently bypass sync tracking. Preserve cloud data against accidental loss. Notification delivery policy is approved below.

## Approved decisions (2026-12-11)
- No developer-operated public backend, mandatory app registration, telemetry or collection of user data. User connects their own storage; shared lists must use provider access controls. Supabase excluded as a central backend. Validate shared folder API, revocation and availability without VPN before selecting provider.
- Sync explicit create/edit/enable/disable/delete actions. Delivery, dismissal and automatic once-only deactivation are device-local. Separate explicit active intent from local effective active state; remote title-only edits must not replay a delivered slot. Schedule changes reset local delivery. An offline device applies its own overdue delivery policy. No global completion action in this scope.
- Preserve existing local behavior and migration compatibility. Test two devices, local delivery followed by edits, explicit disable after delivery, re-enable, changed schedule, bootstrap and remote replay.

## Reminder schedule contract in `feature/sync-integration` (0.20.0 scope)

- `weekdays` runs Monday–Friday; `weekends` runs Saturday–Sunday. `custom_weekdays` requires `repeatWeekdays` in `1..127`, with Monday at bit 0 and Sunday at bit 6. The original anchor is the earliest possible date and supplies the time of day; if excluded, it does not produce an occurrence.
- For `hourly`, both `quietStartHour` and `quietEndHour` are either absent or different integers in `0..23`. The quiet interval includes its start and excludes its end, including when it crosses midnight. The filter skips slots of the original wall-clock sequence. Validation checks one complete cycle of hour-of-day values; a schedule with no allowed slot is invalid.
- The list and the Android scheduler both use `ReminderEntity.pendingOccurrences` in the current timezone and compare against `lastHandledLocal`. The first offset is used in DST overlaps; gap times resolve forward. A shifted slot must also pass the applicable filter at the resolved local time. Reconciliation after a missed alarm, resume, reboot or clock change retains the latest allowed unseen slot only; it can catch up on an earlier allowed slot during quiet hours.
- SQLite migration 5→6 adds three nullable reminder columns. Timer tables, sync tables and existing delivery markers are untouched. Sync payloads and version-1 manual backups accept absent or `null` values for the three new fields; invalid types and combinations are rejected. Only manual backups carry local delivery state. Readers predating 0.20.0 do not support the new rules.
- Title edits and enable/disable changes preserve delivery state for the same schedule. A schedule change clears it, including a change to the weekday mask or either quiet-hour boundary. The UI switch represents `explicitlyActive`; a delivered one-time reminder may be explicitly disabled, and re-enabling it with the same schedule does not replay delivery.
- Manual import journals new reminder rows transactionally and rejects conflicts with existing sync records, including tombstones. Remote apply updates SQLite without enqueueing an echo. There is no cloud transport; a future sync caller must reconcile Android alarms after committed remote changes.

The Android workflow on this branch is manually dispatched. To validate the branch without publishing, run **Android CI** with `publish_beta=false` and `verify_signing=false`. Emulator tests cover the editor and legacy transfer; verify real Android idle/reboot delivery separately from the scheduler's simulated clock/reconciliation tests.

## Single-occurrence contract in `feature/sync-integration` (0.30.0 scope)

- `reminder_occurrences` stores one exception per concrete occurrence: a deterministic id (`occ-` + SHA-256 of series id and original slot), `seriesId`, `originalSlot`, `state` (`snoozed`, `moved`, `skipped`) and `effectiveLocal` for snooze/move. The series row remains the only schedule owner.
- Delivery and per-device delivery markers stay local. A deliberate snooze, move, single skip or day-end skip is journaled in the existing outbox as collection `reminder_occurrences`; automatic delivery and notification dismissal do not change the journal.
- The 30-minute gap before the next planned occurrence, the 30-minute end-of-day rule, the current-day limit and quiet-hour shifting are fixed for snooze. Manual moves ignore those limits. Skip for the rest of the day only affects the same series and only today, including earlier snoozes/moves that land today.
- The scheduler delivers the latest allowed unhandled scheduled slot plus every due occurrence exception. Same series and same effective time form one notification; different series never merge. After posting, the planned slot is acknowledged with `markHandled`, exceptions with `deliveredLocal`, so the original slot is never delivered again.
- `SyncJournal` reserves a revision before the mutation. Derived local changes (for example occurrence tombstones written when a series schedule changes) therefore get a later counter and cannot collide in the outbox. Remote apply rejects an occurrence whose original slot is absent from the current schedule and never enqueues an echo. A series schedule change or tombstone creates occurrence tombstones, so a stale occurrence change cannot resurrect an invalid exception.
- SQLite migration 6→7 creates `reminder_occurrences` and `index_reminder_occurrences_seriesId` using only `CREATE TABLE`/`CREATE INDEX`. Manual backup format 1 gains an optional `reminder_occurrences` array; local delivery markers are included only in manual backups. Snooze intervals remain device-local and are not backed up or synchronized.
- `ReminderSyncCoordinator` is the future transport entry point: it applies the remote change through the journal, cancels the affected visible notification and reconciles the alarm. No cloud transport is implemented in this scope.

## Provider-independent exchange (next stage after accepted 0.30.0-beta.1)

- At least two interchangeable cloud providers are required. Candidates: WebDAV (including Nextcloud and Mail Cloud) and Yandex Disk REST; Google Drive remains an alternative. Each provider must implement the same immutable exchange contract. No simultaneous multi-cloud replication in this stage: switching a populated sync space requires an explicit safe migration design because acknowledged changes are no longer in the outbox.
- `SyncTransport` reads a complete inventory and conditionally creates immutable change objects keyed by (device ID, logical counter). Identical retries succeed, conflicting content fails. A failed or incomplete listing must not be interpreted as an empty cloud.
- `ReminderSyncEngine` bootstraps locally, validates change identity and collection, reduces historical revisions to the latest per record, applies series before exceptions, then uploads at most 100 pending changes per pass. Each upload is acknowledged only after confirmed persistence. There is no remote cursor yet; replay is idempotent, and history cannot be compacted until a safe snapshot/acknowledgment protocol exists.
- An occurrence for a known series whose authoritative schedule no longer contains the slot is retired with a durable tombstone in the same transaction; an unknown series still fails. The direct non-transport API remains strict. This prevents a concurrent outdated action from reappearing when the schedule changes back.
- Provider-independent tests simulate two databases and a shared immutable store, concurrent offline edits, lost upload confirmation, reinstall, deletion, invalid occurrence conflicts and bounded retries. These are not live cloud integration tests.
- Still required: live provider conformance tests, secure credentials/account binding, no-VPN connectivity and sharing/revocation validation against actual services, alarm reconciliation across partial failures, sync scheduling/backoff and UI. Keep the engine disconnected from production UI until those are complete.


### Candidate provider audit (2026-12-12, documentation only)

| Service | Integration | Write safety to verify | Sharing |
| --- | --- | --- | --- |
| Nextcloud / generic WebDAV | HTTPS, DAV folder and app password | Conditional PUT with `If-None-Match: *` must prevent overwrite (including races) | Nextcloud OCS sharing API supports granting/revoking folder access |
| Mail Cloud | `https://webdav.cloud.mail.ru`, account email and external application password; 8 GB free tier | Same conditional PUT test; actual implementation has not been verified | Named Mail accounts, edit access and revocation via service UI; DAV access to shared folders must be verified |
| Yandex Disk | HTTPS REST API and OAuth | Request upload URL with `overwrite=false`, confirm persistence (including HTTP 202 and retries), test concurrent upload URLs | Named accounts can share a folder with edit access; access/revocation through API still requires verification |

Official references:
- [Nextcloud WebDAV](https://docs.nextcloud.com/server/stable/developer_manual/client_apis/WebDAV/basic.html), [OCS Share API](https://docs.nextcloud.com/server/stable/developer_manual/client_apis/OCS/ocs-share-api.html), [HTTP conditional writes](https://www.rfc-editor.org/rfc/rfc9110.html#name-if-none-match).
- [Mail WebDAV](https://help.mail.ru/cloud/desktop/webdav/), [Mail shared folders](https://help.mail.ru/cloud/actions/share/), [Mail free storage](https://help.mail.ru/cloud/files/).
- [Yandex upload](https://yandex.ru/dev/yandex-360/disk/rest/ru/reference/upload), [download](https://yandex.ru/dev/yandex-360/disk/rest/ru/reference/content), [shared folders](https://www.yandex.com/support/yandex-360/customers/disk/web/en/share/shared-folders).

Mail desktop client’s published 10-files-per-day free limit is for other clouds, not Mail itself ([tariff explanation](https://help.mail.ru/cloud/desktop/rates/)); direct DAV quotas still require live confirmation. No live authenticated access or availability without VPN has been confirmed for any candidate. Do not label a candidate supported until its service passes a conformance probe: complete listing, two parallel create-only writes at the same name, exact read-back, interrupted upload/retry, missing/removed credentials, shared-folder visibility to both accounts and revocation. The probe must use dedicated disposable test data.


### Candidate adapters (not enabled in the application)

- Common file format: `ph1-<SHA-256(deviceId)>-<counter>.json`. The JSON stores collection, record ID, device ID, counter, schema version and string payload or null tombstone. Verify the file name against the decoded revision and compare read-back to the entire envelope before acknowledging a write. No destructive cloud operations.
- WebDAV adapter: pre-created HTTPS folder, app password via Basic Auth, depth-1 PROPFIND and strictly validated multistatus; PUT with `If-None-Match: *`; a 412 triggers exact read-back, never overwrite. This code is shared by Nextcloud and Mail.
- Yandex adapter: pre-created disk folder, paginated metadata listing, upload link requested with `overwrite=false`, read-back even after HTTP 202 or conflict. OAuth is not sent to the upload link; download links must be HTTPS and on allowed Yandex domain suffixes. No automatic redirects or cleartext fallback.
- HTTP client has a bounded timeout and response size, sanitizes I/O errors, and does not log tokens or payloads. The adapters currently receive credentials only in memory; secure credential storage and account binding are prerequisites for production.
- GitHub CI tests cover simulated HTTP responses, pagination, incomplete inventories, serialization, retry, conflicting content and unsafe signed links. Provider endpoints are not tested live; no provider is yet shown as supported in UI.

### Planned connection UX

- Provider tiles: Yandex Disk, Mail Cloud, Nextcloud, custom WebDAV. Only one active sync space per database until a migration protocol is implemented.
- Yandex: browser OAuth consent with PKCE where supported; requires a registered public OAuth client and safe redirect flow. Never embed a client secret in the APK. A manual test token is not the intended user-facing login.
- Mail: prefill the official WebDAV endpoint; prompt for email and an external-application password with a direct link to account settings. Do not ask for the mail account's primary password. User will perform live Mail account acceptance later, not as part of current automated CI.
- Nextcloud: enter server URL, prefer its standard Login Flow to obtain a revocable app password; manual WebDAV configuration is a fallback. Custom WebDAV: HTTPS URL, username and app password.
- On-device Android Keystore-protected credentials; no credentials in backup exports, application logs, crash descriptions or GitHub. Show connection state, last successful sync and actionable sanitized errors. Disconnect must not erase local reminders or discard unsent changes. A different remote identity must not silently reuse acknowledged history.

References: [Yandex OAuth code and PKCE](https://yandex.ru/dev/id/doc/ru/codes/screen-code), [Nextcloud Login Flow](https://docs.nextcloud.com/server/stable/developer_manual/client_apis/LoginFlow/index.html).

## Beta.3 compatible series deletion policy (candidate)

For the `reminders` collection only, a null payload wins over any live payload
with the same record ID, regardless of counter or delivery order; among two
tombstones or two live values use the existing logical revision order. The
occurrence collection retains revision order. Exact-revision consistency and
immutable history validation are unchanged. Old clients still use revision-only
ordering and must be upgraded before relying on this policy; do not delete old
cloud objects. Existing local Windows occurrence conflicts remain protected.

### Независимые ревизии полей напоминания (beta.3)

Название, полное расписание и явное включение/выключение имеют три логические ревизии. Разные поля объединяются; при изменении одного поля побеждает большая пара (counter, deviceId). Удаление серии окончательное. Неизменяемые старые записи читаются без миграции: три поля наследуют ревизию исходного конверта. Новое необязательное текстовое поле `fieldRevisions` содержит три пары counter:base64(deviceId) через точку с запятой. Клиенты beta.2 строго отклоняют это расширение: перед включением обмена следует обновить все устройства до beta.3, старые облачные файлы не удаляются и не переписываются.

### Диагностика Android (подготовка beta.4)

На подтверждённом подключении сохраняются сетевые задания JobScheduler, после обновления и перезагрузки запрашивается обмен. После сворачивания — одна дополнительная проверка не ранее пяти минут, не постоянный сервис. Android может отложить все задания. В настройках можно оставить только ручной обмен; уже начатая операция может завершиться. Диагностика хранится локально, в панели — пять последних ошибок без адресов и ответов сервера.
Совпавшие автоматические запросы одного подключения используют общий результат, только если они пришли до начала чтения списка изменений, предыдущий проход полностью успешен и нет новых исходящих изменений. Более поздний сигнал, смена подключения, ошибка, прерывание, конфликт или остаток очереди требуют отдельного прохода. Ручной обмен и решения конфликтов не объединяются. Отмена ожидающего задания не останавливает чужую операцию.

Для анализа локального журнала:

- `SYNC_JOB_START` — Android вызвал задание, не обязательно при закрытом приложении. `SYNC_JOB_WAIT` — ожидание общей блокировки; `SYNC_JOB_JOINED` — использован результат совпавшего обмена, без второго чтения. `SYNC_JOB_REAL` или `SYNC_FOREGROUND_REAL` → `SYNC_START` → `SYNC_COMMIT` → `RECONCILE_REQUEST source=cloud-sync` → `ALARM_SET` или `DELIVERY_CALL` → `SYNC_OK`.
- `SYNC_JOB_STOP` — запрошена остановка, записаны код и состояние устройства в этот момент. `reason=4` означает общее состояние устройства, а не доказанный Doze. `SYNC_FAILURE` — ошибка обмена.
- `SYNC_JOB_PENDING` — снимок причин ожидания при старте задания и возврате в приложение: Android 16+ сообщает текущие причины и до пяти последних записей истории (время Unix в мс), Android 14–15 — одну текущую причину. История ограничена системой, после перезагрузки может отсутствовать; `unavailable` — API недоступен. Нет отдельного опроса или отправки диагностики. Не публиковать личный журнал.

### PH-005 background

**Проверять две цепочки отдельно.** Будильник не знает об изменениях в облаке. Если локальное уведомление сработало, а до открытия приложения нет ни одного SYNC_JOB_START, проблема обнаруживается до постановки нового локального будильника. Это не доказывает конкретную причину запрета прошивки.

- После BOOT_COMPLETED (обычно после первой разблокировки) и MY_PACKAGE_REPLACED для сохранённого профиля восстанавливаются постоянное сетевое задание 8410 и разовое 8411. Привязка и доступ к ключу проверяются при исполнении. Отказ доступа не сбрасывает профиль; задание может повториться.
- Пока процесс доступен, выход из глубокого или лёгкого простоя (второй сигнал с API 33), включение экрана и первичное сообщение о сети дают дополнительную возможность поставить 8411. Только при включённом автообмене, если нет текущего обмена и за последние 15 минут не было успеха или такого запроса. Повторные события не заменяют отложенное задание и не сбрасывают backoff. При запуске повторно проверяются свежесть и очередь. Смена сети, обычный обмен и новая исходящая запись не зависят от этой оптимизации.
- Интервал периодического задания остаётся 15 минут, проверка после сворачивания — не ранее 5 минут. Сигнал не будит остановленный процесс. Нет отдельного будильника для сети, постоянной службы, изменения разрешений или настроек батареи. Отключение автосинхронизации убирает задания и слушателей.
- Независимые файлы читаются не более чем по три одновременно. Проверяются все исходные объекты и полная история, включая удаления. При остановке отменяются запросы; уже начатый локальный участок применения и перевыставления будильника завершается, если процесс жив. Неподтверждённая отправка остаётся в очереди. Уничтожение процесса не равнозначно отмене корутины.
- SYNC_WINDOW_REQUEST — запрос, не факт исполнения. SYNC_JOB_WINDOW_FRESH — другой обмен уже завершён, исходящая очередь пуста. SYNC_JOB_START с window=true — дополнительное задание. Проверять также ACTIVITY_RESUME / ACTIVITY_STOP, источник SYNC_OK и время SYNC_COMMIT. Успех при видимой Activity нельзя считать автономной доставкой.
- [Doze и окна обслуживания](https://developer.android.com/training/monitoring-device-state/doze-standby), [ограничения Android 16](https://developer.android.com/about/versions/16/behavior-changes-all#job-scheduler), [STOP_REASON_DEVICE_STATE](https://developer.android.com/reference/android/app/job/JobParameters#STOP_REASON_DEVICE_STATE): срок доставки не гарантирован. Освобождение от оптимизации батареи не доказывает доступность фоновой сети. Наличие приложения в списке недавних не означает, что его процесс работает.

**Граница проверки CI.** На одноразовом AVD после перезагрузки проверяются реальный BOOT_COMPLETED, восстановление локального будильника и вызов JobService с недоступным ключом (вызов принудительный). При погашенном экране и принудительном idle тот же обработчик проверяется с хранилищем в памяти: создание, перенос и удаление меняют ближайший будильник. Это не проверяет доступ к реальному облаку, длительную заморозку процесса, фоновый запуск по решению конкретной прошивки или расход батареи.

**Ручная приёмка без смены настроек.**

1. На телефоне проверить время последнего обмена, затем свернуть приложение. Оставить контрольное локальное напоминание. На ПК отправить новое будущее напоминание и убедиться, что обмен завершён.
2. Не открывая приложение, проверить доставку при погашенном экране и после длительного простоя. Для двух других записей заранее изменить время одной и удалить другую на ПК. Проверить обновлённое время и отсутствие старых уведомлений.
3. Повторить после перезагрузки и первой разблокировки без запуска приложения. Только после контрольного срока открыть диагностику и сопоставить время до ACTIVITY_RESUME с SYNC_JOB_REAL → SYNC_COMMIT → ALARM_SET → RECEIVER_ENTER → NOTIFY_RETURNED. Если данных не было до открытия, это неуспех фонового получения. Сохранить лишь необходимую краткую обезличенную сводку локально.

### beta.4: расширение полей и смена пространства

У серии без избранного остаются три ревизии. После установки звезды передаётся четвертая ревизия (favorite) и логическое favorite=true. При снятии звезды сохраняется четвёртая ревизия, отсутствие значения означает false. Старые записи без четвёртой ревизии не участвуют в выборе избранного. Обновить оба клиента прежде, чем ставить звезду. Room 8 → 9 добавляет favorite=0; резервная копия без поля тоже читается как false.

Состояние completed хранит фактический слот дня в effectiveLocal и запрещает повторную доставку. Не меняет расписание. Начиная с beta.5 оба приложения переносят коллекцию срабатываний друг другу. Счётчик — выполненные и ещё доступные срабатывания за текущую дату, не история всех событий.

Отключение требует явного согласия, прежнего spaceId и отсутствия неотправленных изменений. В транзакции сбрасываются только привязка, журнал и часы старого пространства, удаляются локальные данные входа. На сервере ничего не изменяется. Следующая привязка требует нового предварительного просмотра, одинаковые ID с разным содержимым блокируют первое слияние. Перенос прежних tombstone в другое облако не выполняется.

## beta.5: individual actions with Windows

Identify one slot by the series ID and its original scheduled local minute, never by title, alert time or completion time. A move, snooze or undo uses the deliverable state and effective time. Completed and skipped slots are terminal until an explicit restore. Delivery is not a user edit. The private pre-exchange backup excludes cloud credentials. The last foreign revision retained under `local_occurrence_base` is not exported or uploaded; it remains as legacy metadata.

### Причинная связь действий

Каждое действие несёт необязательные поля `baseCounter` и `baseDevice` — ревизию, из которой оно создано, и `changedLocal` — местное время автора только для отображения. Решение о конфликте принимается по цепочке происхождения в полном неизменяемом инвентаре, а не по времени устройства и не только по счётчикам:

- входящая ревизия применяется, если текущая локальная ревизия является её предком (ответ на наше действие);
- локальное действие отправляется, если входящая ревизия — его предок (мы редактировали поверх известного состояния);
- две ветви от одной базы, равные счётчики от разных устройств и любые несравнимые ревизии считаются конфликтом, даже если один счётчик больше;
- действия beta.4 без базы: применяются, только если автор совпадает с текущей ревизией или локального действия нет; иначе конфликт. Время устройства никогда не разрешает конфликт.

Конфликт действия хранится локально в `local_conflict`: точная местная ревизия и точная чужая ревизия. Пока он не разрешён, это действие не отправляется и не применяется, остальные записи синхронизируются. В интерфейсе — тихий счётчик и карточка: название, исходный слот, оба действия с результатом, авторское и облачное время изменения, устройство и время обнаружения. «Оставить мой вариант» создаёт новую ревизию с базой на облачную; «Принять облачный вариант» удаляет только местное действие и применяет облачное. Перед записью сверяются местная ревизия, живое действие в документе и точный облачный объект.

### Конфликты серии

Удалённое изменение расписания, которое сделало бы недействительными незавершённые срабатывания, и удалённое удаление при наличии срабатываний или неотправленных изменений не применяются. Вместо этого сохраняется `local_series_conflict` с видом (расписание/удаление), местным и облачным состоянием и ревизиями. «Оставить местное» для расписания создаёт новую ревизию поля расписания на основе облачной; для удаления — оставляет серию только на этом устройстве (`syncLocalOnly`), записывает tombstone в журнал и больше её не синхронизирует: её действия, удаление и восстановление резервной копии не попадают в очередь. «Принять облачное» применяет объединённое расписание: закрытая история сохраняется, незавершённые срабатывания вне нового расписания отменяются; при удалении серия и её срабатывания удаляются. Решение проверяется по актуальному инвентарю и местной ревизии.

Совместимость: старые пятипольные действия читаются; новые поля не понимает beta.4 — Android beta.4 отклоняет такие записи с ошибкой обмена, Windows beta.4 пропускает их с предупреждением. Поэтому перед использованием обновите все устройства до beta.5. Формат серий не менялся, миграция Room 9 → 10 добавляет только необязательные локальные колонки.
