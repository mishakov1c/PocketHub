# Wallet transfer to Wear OS (beta candidate)

From Wallet select To watch, review the single nearby target and confirm.
Only favorites, up to the snapshot limit, replace the watch list; an empty
snapshot clears that list. Photos and icons are not transferred. There is no
automatic transfer, no background discovery, and no silent truncation.

The Wear OS app must explicitly enable reception, use the same application ID
and compatible release certificate, and acknowledge the exact revision.
Google Play services may route requests over the internet; `isNearby` is
a selection requirement, not a promise of Bluetooth-only transfer.

Synthetic unit tests cover acknowledgment and snapshot rules. Verify the real
phone-to-watch path separately with a synthetic card, then unstar it and send
an empty snapshot. Do not infer a received update from a successful transport
call alone.
