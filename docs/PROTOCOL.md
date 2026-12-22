# MLG1 wire protocol

The contract between the phone app and this integration. Both sides must
implement this exactly. Test vectors come from `tests/test_protocol.py`.

## Envelope

A locked message is one Meshtastic text message, at most 200 bytes:

```
MLG1:<base85(binary envelope)>
```

Base85 is the Python `base64.b85encode` alphabet (RFC 1924 style, no
padding). Binary envelope:

| Bytes | Field |
|---|---|
| 0 | version = 1 |
| 1 | kind: 1 = uplink, 2 = downlink, 3 = key update |
| 2-5 | group tag (4 random bytes, identifies the chat block) |
| 6-7 | member id, big-endian (0 = Home Assistant itself) |
| 8-9 | key epoch, big-endian |
| 10-13 | counter, big-endian |
| 14-25 | nonce (12 random bytes) |
| 26- | ChaCha20-Poly1305 ciphertext + 16-byte tag |

The 14 header bytes are the AEAD associated data, so the tag, member,
epoch, and counter cannot be altered without failing authentication.

Overhead is 42 binary bytes, so one envelope carries at most
**114 bytes of plaintext**. Downlink plaintext spends 6 of those on
sender member id (2 bytes) + unix timestamp (4 bytes), leaving
**108 bytes of message text**. Counts are bytes, not characters.

## Keys

Each group has a 32-byte group key and an epoch number. Each member has
a 32-byte member secret. Both are generated in Home Assistant and handed
to the member app in the provisioning bundle, in person / by QR. Keys
never travel in a message, except a rotated group key inside a
key-update envelope locked to one member (below).

Derived keys use HKDF-SHA256, output 32 bytes:

- **Uplink key** (app -> Home Assistant): IKM = member secret,
  salt = group key,
  info = `mlg1/uplink/` + group_tag + member_id(2) + epoch(2).
  Only that member's app and Home Assistant can derive it. A message
  that opens proves the sender holds that member credential. Other
  group members cannot open uplinks, so nobody can impersonate another
  member to Home Assistant or read their uplink copy.
- **Downlink key** (Home Assistant -> group): IKM = group key, no salt,
  info = `mlg1/downlink/` + group_tag + epoch(2).
  Every member app can open downlinks. The sender member id inside is
  Home Assistant's verified statement from the uplink it relayed.
- **Key-update key**: IKM = member secret, no salt,
  info = `mlg1/key-update/` + group_tag + member_id(2) + new_epoch(2).
  Plaintext is the new 32-byte group key.

## Flow

1. App seals the message as an uplink on the private transport channel,
   counter increasing per message, persisted across app restarts.
2. Home Assistant opens it, checks the member is not revoked, the epoch
   is current, and the counter is not a replay (duplicates and ancient
   counters rejected; out-of-order within a window accepted, because
   mesh delivery reorders).
3. Home Assistant stores it in that group's sealed history and relays
   it as a downlink on the transport channel — unless every member
   other than the sender has checked in fresh from the app
   (`check_in` action, "I'm here" only, every 2 min, fresh 5 min,
   server clock), in which case they read it off Home Assistant and
   no downlink is sent. Unknown/stale/radio-only members always get
   the relay. Key updates are never presence-gated.
4. Member apps open the downlink and file it in that group's chat
   block. Repeated downlinks are dropped by counter; server history
   is a separate view. Apps ignore uplinks and other groups' envelopes. Apps must
   track downlink and key-update counters per group and reject repeats
   and old-epoch envelopes, the same replay rule Home Assistant applies
   to uplinks, and persist those counters across restarts.

## Rotation and removal

Rotating generates a new group key, bumps the epoch, and sends one
key-update envelope per remaining member. A revoked member gets no
update: their group key is dead, and their member secret no longer
opens uplinks because the epoch and HKDF salt changed. A lost device is
handled the same way: revoke that member, rotate, re-provision the
person as a new member on the new device.

Old-epoch envelopes are rejected. A member who was offline during a
rotation misses the key update and needs re-provisioning or a re-sent
update; the app should say so plainly instead of failing silent.

## Provisioning bundle

JSON returned once by the `add_member` service to the admin:

```json
{
  "format": "mlg1-provisioning",
  "group_tag": "hex, 8 chars",
  "group_name": "...",
  "epoch": 1,
  "group_key": "base64, 32 bytes",
  "member_id": 1,
  "member_name": "...",
  "member_secret": "base64, 32 bytes"
}
```

It contains secrets. In person / QR only, never over the mesh, never in
a public post or repo.
