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
