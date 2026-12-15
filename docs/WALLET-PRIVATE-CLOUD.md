# PH-010 · Прототип синхронизации / Private cloud experiment

## Русский

**Экспериментальная ветка, не релиз.** Автоматическая отправка и подключение реальных
пользователей не включены. Транспорт проверяется на подставных ответах WebDAV, Nextcloud, Mail и Яндекса.
Нет миграции локального кошелька, изменений резервной копии, напоминаний или ручной
передачи избранных на часы.

В «Кошельке» обмен будет отключён по умолчанию. Только после просмотра локального
и облачного состава и явного подтверждения разрешается запись. На новом телефоне
нужен доступ к тому же личному облаку и той же папке. Не нужен отдельный код
восстановления. **В облаке находятся и зашифрованные данные, и ключи. Провайдер
или любой, кто имеет доступ к обеим папкам, может прочитать карты. Не используйте
общую папку.** Время, размеры и число файлов видны облаку. Потерянный ключ не
заменяется автоматически. Нет удалённого стирания. Отключение не удаляет записи
ни с телефона, ни с облака. Для работы без сети остаётся локальный кошелёк.

## English

**Experimental branch, not a release.** No real account is attached, no automatic
upload is enabled. Tests use an in-memory peer. No migration, reminder changes,
backup changes or automatic watch transfer. Sync starts disabled. A read-only
preview and explicit confirmation are required before any write. The same personal
cloud and folder restore on another device, with no extra recovery code.
**The account holds both the encrypted records and their keys. The provider or
anyone with access to both folders can read the cards. Do not use a shared folder.**
Counts, sizes and upload times are visible. A missing key stops sync. Disabling
does not erase local or remote data. No remote wipe or guaranteed background SLA.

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
- Before any rollout: validate provider adapters, private atomic storage, power loss,
  Keystore loss, offline outbox, preview, conflict choice, module/permission changes
  and screen flow in CI. No real cloud tests without separate permission.
