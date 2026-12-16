# Wallet photos: handset-only behavior and a draft for later private sync

The current feature is local only. Picking an image still does not keep it by default.
The explicit “Keep a photo copy on this phone” choice or the separate “Add photo”
action renders a bounded JPEG copy into app-private no-backup storage. Camera
scanning retains at most one detected frame only when requested. No original
file, URI grant, GPS/EXIF, gallery entry or thumbnail index is kept. Display
decodes only the selected photo; replacing/removing it never changes the card
identifier. Photo-only changes create no event in the existing wallet cloud and
send no image to Wear. The existing icon is a separate feature.

## Deferred protocol, not implemented

- Keep a separate opt-in, off even when **Wallet cloud** is already active. The
  preview describes the private account, item count and upload/storage needs.
  Reuse the verified binding and pin; opt-in is not inherited by another
  credential, account or copied space. Disabling keeps local images and queued
  operations; no uploads occur until explicit re-enrolment for that binding.
- Keep photo keys and immutable events in dedicated, independently checked
  namespaces. An immutable encrypted event carries a stable card UUID, an
  explicit keep/replace/remove operation and its causal parents; never add a
  photo reference to current Wallet v1 wire or the Wear message. Old clients
  read and write their own areas unchanged. On first restore, resolve cards
  first; unassociated photo events stay unprojected. A valid later card tombstone
  must not resurrect a card through this auxiliary area.
- Sanitize the original on-device, then encrypt image bytes and all identifying
  metadata using authenticated encryption with fresh nonces and domain binding.
  If the cloud stores the automatically generated photo keys in a separate
  private folder, anyone with access to both sets can decrypt them. No
  claims of protection against that account holder or of compatibility with
  a provider that fails the create-only probe. Never upload raw photos or URLs.
- Persist an outbox before transport, verify every immutable write by reading
  it back, retry lost acknowledgement, and stop on a missing previously
  verified entry/key or an incomplete listing. Do not silently replace a
  missing key, overwrite a conflicting object or reintroduce a removed photo.
  Maintain alternative concurrent copies for explicit selection, including
  replace/remove conflicts. No hard deletion, provider workaround or retention
  policy until separately approved.
- Before turning this on, test older clients, loss of consent, account
  switch, lost keys/acknowledgements, offline replay, card tombstones, size
  limits, and exclusion from Wear. Use synthetic photos and fake transports.
