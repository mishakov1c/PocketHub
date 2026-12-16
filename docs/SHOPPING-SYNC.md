# Private shopping list sync (contract v2)

The built-in module and its cloud exchange are independent, off by default.
Nothing is sent until the user opens the Shopping cloud screen, confirms that
the already-connected cloud is private, sees a preview, and explicitly enables
exchange. Unlike Wallet, shopping objects are not encrypted by PocketHub at
rest: they are ordinary list data inside the selected private provider. HTTPS
and the provider's permissions still apply. Do not use a shared folder in this
version. The module does not carry Wallet, reminders, workouts or Wear data.

## Immutable events

- The marker `ph-space-v1.json` of the current personal sync space must match.
  An independent `shopping-v1/` folder stores `phs2-<eventId>.json` files.
  Existing v1 prototypes did not ship and are not opened as v2.
- Exact JSON envelope: `schemaVersion` (2), `spaceId`, `eventId`, `listId`,
  `itemId` (null for a list event), sorted/distinct `parents` (same entity,
  at most 64), and `patch`. IDs are lowercase canonical nonzero UUIDs.
- A patch can change title, item quantity, item purchased state, explicit
  deletion/restoration, and/or place. Missing does not mean deletion. Place
  carries nullable/distinct sibling identifiers `left` and `right`; both null
  append. Optional sorted `after` (max 64) identifies witnessed sibling
  placement revisions. List deletion/restoration needs a sorted `observed`
  array (max 1,024) of witnessed child revisions.
- Replay causal order, breaking ties with ordinal event UUID. Remove the moved
  item before reinsertion. Two known anchors in order mean insert before right;
  reversed means insert after left; one anchor means insert next to that anchor;
  none means append. Hidden anchors are absent. Missing causal events stop
  projection rather than silently discarding parts of history. Concurrent
  independent edits merge; incompatible field/deletion choices are kept for
  explicit resolution.
- Never overwrite an event. Two incompatible payloads with the same UUID
  fail closed. Maximum 64 KiB per event, 4,096 unique events / 16 MiB per
  inventory, and at most 100 visible lists / 2,048 items per visible list
  before upload. An excess is an error, never a truncated list.

## Transport and device behavior

A harmless conditional-create test uses `shopping-create-check-v2.dat`. The
first marker is `shopping-conditional-create-v2`; the attempted replacement
is `shopping-overwrite-must-fail-v2`. The test must reject a replacement
and read back the original before any event. If a server overwrites the probe,
no events are sent, the probe is not silently removed/repaired, and that
namespace remains blocked pending service remediation. Each event write is
read back; loss of acknowledgement keeps the durable outbox. Existing
confirmed events going missing or the account changing stop sync without
moving or deleting the local history. Real provider support is only established
after a successful probe, not by a fake transport or ordinary reminder sync.

Local edits continue offline. Contact occurs from the open Shopping screen
when already opted in and after changes; there is no background polling or
notification promise. Tests use matching synthetic fixtures on Android and
Windows and an account-less fake provider. They do not access real lists.
