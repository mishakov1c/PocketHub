# PocketHub synchronization — draft

Priority: 10/10. Separate beta after 0.12.0-beta.2.
Goal: free for developer and users, offline-first, no mandatory developer-operated backend.

## Proposed architecture
- SQLite remains the local source of truth. Never upload or overwrite the live database.
- Transport interface independent of provider; evaluate WebDAV, Yandex Disk and Google Drive before choosing.
- First scope: reminders and their completion/deletion state. Timer presets are a subsequent candidate; running timers and device settings remain local.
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
