# PH-010 · Прототип синхронизации / Private cloud experiment

## Русский

**Экспериментальная ветка, не релиз.** По умолчанию обмен выключен. Проверка только на
синтетических данных: встроенный тестовый транспорт, подставные ответы WebDAV, Nextcloud,
Mail и Яндекса. На реальном аккаунте не проверено.
Нет миграции локального кошелька, изменений резервной копии, напоминаний или ручной
передачи избранных на часы.

Путь: «Кошелёк» → «Синхронизация». Требуется уже подтверждённое личное облако
из «Настройки» → «Синхронизация». Подтвердите, что обе папки закрыты, и посмотрите
предварительный результат без записи. Только «Включить обмен» разрешает проверку
безопасного создания файлов в обеих папках и синхронизацию. На новом телефоне
нужен доступ к тому же личному облаку и той же папке. Не нужен отдельный код
восстановления. **В облаке находятся и зашифрованные данные, и ключи. Провайдер
или любой, кто имеет доступ к обеим папкам, может прочитать карты. Не используйте
общую папку.** Время, размеры и число файлов видны облаку. Потерянный ключ не
заменяется автоматически. Нет удалённого стирания. Отключение не удаляет записи
ни с телефона, ни с облака. Локальный кошелёк работает без сети. Отложенные
изменения, включая удаления, уйдут после возобновления обмена. При конфликте
выберите версию явно. Если карта одновременно удалена и исправлена, возврат создаёт
новую карту, а не воскрешает удалённую. Смена привязки останавливает отправку.
Проверка и ручное отключение доступны и при недоступном провайдере.

## English

**Experimental branch, not a release.** No real account was used; tests use an
in-memory peer and simulated provider responses. No migration, reminder changes,
backup changes or automatic watch transfer. Wallet → Cloud sync starts disabled.
Select a confirmed private account under Settings → Sync. Only after read-only
preview and explicit confirmation may the client probe conditional creation in
both directories and transfer any keys or encrypted cards. The same personal
cloud and folder restore on another device, with no extra recovery code.
**The account holds both the encrypted records and their keys. The provider or
anyone with access to both folders can read the cards. Do not use a shared folder.**
Counts, sizes and upload times are visible. A missing key stops sync. Disabling
does not erase local or remote data. Edits and explicit deletions queue while
offline or disabled. The queue never follows an account switch. A fresh preview
is required to resume. No remote wipe or guaranteed background SLA.

## Draft invariants, not a committed production format

- Reuse only the already verified private space. Pin a device-local credential epoch
  and profile; neither credential nor pin may appear on the wire. Never infer consent
  from a matching provider, path or a copied space marker. Reject stale previews.
- Separate create-only key and event directories. The name of a random 256-bit key
  record commits to its space and bytes. Two initializers may independently publish
  keys; no shared mutable pointer or overwrite. Read back each key first. An existing
  encrypted inventory with a missing or corrupt key never authorizes new keys.
- Store each operation in an independent AES-256-GCM envelope with a 96-bit random
  nonce, distinct HMAC-derived object key and authenticated scope, filename and key
  identity. Only opaque event and key references leave the envelope. Card IDs, names,
  exact codes, favorites, order, normalized PNG thumbnails and parents stay inside.
  No photo or watch preference. Retain exact ciphertext before PUT until verified.
- Validate complete stable listings and the graph before applying. Unknown files,
  duplicate IDs, gaps, altered known objects, cycles, missing parents, altered keys
  and conflicting immutable content fail closed. Draft caps: 16 roots, 4,096 events,
  160 KiB per envelope, 16 MiB total, 64 parents. Stop without pruning at the limits.
  A new device cannot detect rollback of the entire cloud to a consistent older state
  without a trusted checkpoint from elsewhere.
- Only explicit deletes produce tombstones. History is append-only. An edit that
  races a deletion is retained for explicit recovery under a new card ID; it never
  silently revives the old ID. Concurrent edits are alternatives, never decided
  by timestamps. UI sorting still uses favorites then localized name, with a stable
  position and ID to break ties. No new manual reorder control.
- Separate Keystore-backed local journal and pre-merge copy; compare the document
  digest after an interrupted swap. Never reset an unreadable queue. Jobs 8450
  (six-hour best-effort catch-up) and 8451 (pending edits) require both module
  and separate consent. User edits and manual sync do not require a second login.
  No exact alarms, cloud keys in local settings, background watch transfer or
  coupling to reminder objects.
- A changed profile, local key loss, incomplete inventory or unsupported conditional
  creation stops exchange; no automatic migration or destructive reset. No real
  cloud tests or rollout without separate approval.
