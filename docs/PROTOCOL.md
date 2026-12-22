# MLG2 wire protocol

The contract between the phone app and this integration. Both sides must
implement this exactly. Test vectors come from `tests/test_protocol.py`,
`tests/test_mlg2.py`, and the app's `LockedChecks.java` (vectors generated
by this integration's `protocol.py`).

MLG2 replaces MLG1 before live use. Old MLG1 envelopes and bundles do not
work: after upgrading, every member must be re-provisioned with a fresh
bundle (it carries the server public key, below).

The phone app is Meshtastic-network only. Locked sending is mesh uplink
only and locked receiving is the signed mesh downlink; internet is never
a message path. (Internet/Starlink is only a fallback backhaul between
node segments and Home Assistant when a mesh link drops — a later step,
not part of this protocol, and never used by the phone app.)

## Envelope

A locked part is one Meshtastic text message, at most 200 bytes:

```
MLG2:<base85(binary envelope)>
```

Base85 is the Python `base64.b85encode` alphabet (RFC 1924 style, no
padding). Binary envelope:

| Bytes | Field |
|---|---|
| 0 | version = 2 |
| 1 | kind: 1 = uplink, 2 = downlink, 3 = key update |
| 2-5 | group tag (4 random bytes, identifies the chat block) |
| 6-7 | member id, big-endian (0 = Home Assistant itself) |
| 8-9 | key epoch, big-endian |
| 10-13 | counter, big-endian |
| 14-25 | nonce (12 random bytes) |
| 26- | ChaCha20-Poly1305 ciphertext + 16-byte tag |
| last 64 | downlinks only: Ed25519 signature by Home Assistant |

The 14 header bytes are the AEAD associated data. The downlink signature
covers `mlg2/downlink` + header + nonce + ciphertext.

Overhead is 42 binary bytes, so one envelope carries at most
**114 bytes of plaintext**.

## Splitting

Whole locked chat messages cap at **608 bytes** (bytes, not characters),
split into at most **16 parts**:

- Uplink part plaintext: message id (4) + part index (1) + part count
  (1) + chunk of up to **108 bytes**.
- Downlink part plaintext: sender member id (2) + unix timestamp (4) +
  message id (4) + part index (1) + part count (1) + chunk of up to
  **38 bytes** (114 − 64 signature − 12 meta). 16 × 38 = 608 is what
  caps the whole message in both directions.

Parts may arrive out of order; identical duplicates are ignored. A
conflicting part, a part-count change, or an over-cap total drops the
whole set — a partial message is never stored or shown. Incomplete sets
expire after **10 minutes** and reassembly memory is bounded (64 sets).

## Keys

Each group has a 32-byte group key and an epoch number. Each member has
a 32-byte member secret. Home Assistant also has an Ed25519 signing
keypair, generated once and kept only in HA storage; the public key
rides in every provisioning bundle — the only place it is handed out. If the HA signing key ever changes, members must be
re-provisioned — diagnostics/setup check show its fingerprint so a
change is visible. The private key is never in bundles, diagnostics,
logs, or the setup page.

Derived keys use HKDF-SHA256, output 32 bytes:

- **Uplink key** (app -> Home Assistant): IKM = member secret,
  salt = group key,
  info = `mlg2/uplink/` + group_tag + member_id(2) + epoch(2).
  Only that member's app and Home Assistant can derive it, so an uplink
  that opens proves the sender holds that member credential.
- **Downlink key** (Home Assistant -> group): IKM = group key, no salt,
  info = `mlg2/downlink/` + group_tag + epoch(2). Every member can open
  downlinks — which is exactly why the signature matters: the group key
  alone would let any member forge a relay naming someone else. Apps
  verify the Ed25519 signature against the bundle's server public key
  first and drop unsigned/forged relays (counter + plain notice).
- **Key-update key**: IKM = member secret, no salt,
  info = `mlg2/key-update/` + group_tag + member_id(2) + new_epoch(2).
  Plaintext is the new 32-byte group key.

## Flow

1. App splits and seals the message as uplink parts on the private
   transport channel, counters increasing per part, persisted across
   app restarts.
2. Home Assistant opens each part, checks the member is not revoked,
   the epoch is current, and the counter is not a replay.
3. When the set completes, Home Assistant stores the whole message once
   in that group's sealed history and **always relays it back over the
   mesh** as signed downlink parts. The double crossing is the design:
   there is no presence check-in and no internet message path.
4. Member apps verify each part's signature, reassemble, and file the
   whole message once. Repeated parts are dropped by counter.
   Old-epoch envelopes are rejected; a member who missed a rotation
   gets a plain notice to ask for a re-send or re-provisioning.

## Signed emergency warnings

HA emergency warnings on the public channel are signed with the same
key: `EMERGENCY: <text> [sig:<80 base85 chars>]`, signature over
`mlg2/emergency\0` + text. The signature costs 87 wire bytes, so
warning text caps at **102 bytes** in one 200-byte text; plain
emergency splitting is not supported. Apps mark a warning **Verified**
only on a valid signature;
anything else is **Unverified**. The authorized-node path is unchanged:
a warning from an authorized node with a valid packet signature also
verifies, and a verified fallback rebroadcast is signed by HA.

## Rotation, removal, history

Rotating generates a new group key, bumps the epoch, and sends one
key-update envelope per remaining member. A revoked member gets no
update and no new epoch key. Home Assistant keeps **every epoch key**
sealed in its storage, so group history stays readable across any
number of rotations (old saves with only the previous epoch migrate).
Nobody reads stored history over a network connection — there is
no history surface; the signed mesh downlink is the only receive
path, new members included. Epoch keys themselves are
never sent to members.

## Provisioning bundle

JSON returned once when a member is provisioned:

```json
{
  "format": "mlg2-provisioning",
  "server_public_key": "base64, 32 bytes (public, not a secret)",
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


## Channel assignment

Channel is assigned per body by the top admin only. The bundle
carries `channel_slot`; the app sends that group's uplinks on
that slot and shows "Channel N". The integration accepts a valid
envelope on any slot (authenticated by its keys), counts
wrong-slot arrivals, and relays back on the group's assigned
slot. Rotation key updates go on the assigned slot. Old bundles
without `channel_slot` default to slot 1. After a body moves
channel, members must be re-provisioned and load that channel
name/key into that slot on their nodes.

## Approval gate

A head-created body starts pending: created, chats/members can be
set up, but not live. The integration drops locked envelopes for
a pending/suspended group before storing or relaying (counted as
not-live drops), issues no provisioning bundle, and sends no key
updates. The top admin approves the body and chooses its channel
in one signed-in step; only then do bundles and relay work.
Reject deletes a pending body. Admin-created bodies are live
immediately; bodies from before the gate migrate live.

## Plain channel routing (v0.4.3)

Plain (non-locked-envelope) text from any Meshtastic app, heard
on any gateway slot 0-7, is filed by channel (history key
`channel_<slot>`; public/emergency sorting unchanged on the
public slot) and relayed back on the SAME slot with the sender
name prefixed plainly. Example: sent on slot 7 -> filed/relayed
slot 7, shown "Channel 8 (slot 7)"; sent on public -> Public
chat, not relayed back (mesh already broadcast it; relay would
duplicate/loop). Plain text on a transport/body slot is plain
channel chat only, never a locked group message. Loop safety:
gateway's own sends dropped, sender+slot+text dedupe window,
relayed-wire dedupe, per-node rate limit. Broadcast only:
upstream channel broadcast has `to.node` null; a plain direct
message (`to.node` set, gateway or other node, slot present or
not) is never filed to channel/public history and never
rebroadcast (`plain_dm_drops` counter). Identical repeat text
from the same sender on the same slot inside the 60s dedupe
window is filed/relayed once only. Unverified emergency
stays an unverified claim on its slot. Admin toggle
`plain_channel_relay`, default on. Gateway must have the
channel loaded in a slot to hear it.

## Public Access (v0.5.0)

Two sections, exact labels: **Public Access** and the locked
section (small label: **Private organizations**). Public Access
accounts are made by people themselves in the app and log in over
the mesh: MPA1 control frames on the transport slot, payloads
sealed to HA's X25519 key with an ephemeral phone keypair, replies
sealed back and Ed25519-signed (signing key pinned on first
hello). Password never travels/stored; PBKDF2 verifier + account
secret are stored by HA. Add-by-username requests
(accept/decline/block/report), private 1-1 chats and group chats
(creator invites/removes with key rotation, members leave) are
locked Groups (kind public_private/public_group) on the MLG2
relay; chat keys are delivered sealed under each account secret.
Public + emergency channels live under the Public Access sign-in
in the app. Setup page Public Access section is admin-only for
account disable/delete/reset-login; no passwords, no content.
Caps: accounts, pending requests/invites, groups created, group
members, signup rate per node, login lockout. Locked/private
whole-message cap 608 bytes / 16 parts; public 200, emergency
102 unchanged.

Admin break-glass: silent generic management of Public Access chats is refused. An admin may join one only through the dedicated logged action/service with a reason members see; the key rotates before joining (future messages only), a system notice is relayed to the chat, and leaving rotates again.

## Admin/head setup over mesh (v0.6.1 / app v1.36)

`admin_*` ops ride the same sealed MPA1 control channel as Public
Access, proof-gated by the account secret with a single-use nonce
(replay refused), replies Ed25519-signed and sealed, capped to the
existing 24-frame / 72-byte control budget; lists page 6 at a time
with an offset cursor and shrink further to fit the cap. Proof
alone grants nothing: a server-side binding (admin all, head own
body, deputy reduced) created by claiming a one-time 15-minute code
(hash only stored; issued by top admin on the local setup page, or
admin/head for their own body) is checked on every op. Bindings
expire in 90 days, are revocable, are tied to the account secret by
hash, and die with the account. Claim lockout 5/15 min; admin rate
limit 30/min/account. Ops: claim/whoami/unbind, issue/revoke code,
revoke binding, paged lists (pending bodies, bodies, chats,
members, accounts username/status/counts only, pending deletes,
backups, bindings, claim-code metadata), counts-only diagnostics,
approve/reject/suspend body, set body channel, transport/plain
relay toggles, pending-delete approve/reject/cancel, backup
restore/purge, account disable/enable/delete/reset-login/restore,
create body/room/private chat, rename, delete room/body request
(admin deletes, head requests), end private, add/remove member,
set role, rotate, provision bundle. No reply carries message
content, passwords, verifiers, account secrets, or group keys,
except a provisioning bundle / fresh claim code shown once to a
proof-gated admin/head (cap-checked before the shown-once claim, so
an oversized bundle is refused, not burned). Web setup page stays
local and optional. No internet path; no HA password over mesh.
Labels exact: **Public Access** / **Private organizations**. You
need both: you cannot use the integration without the app.

Web setup settings: `web_setup_enabled` (default on) and
`web_remote_access` (default off) are enforced in http_views on
every setup page/action request from the actual peer address
(request.remote; forwarded-for headers never read). Off refuses
all web endpoints, mesh setup unaffected; remote off is
loopback/private/link-local only; remote on still requires HA
admin/head auth. Admin-only changes via setup page, app mesh op
`admin_set_web_setup`, options flow, `set_web_setup` HA service
(admin/automation, enabled/remote fields), and two switch
entities (the only entities; state reflects the persisted setting).
Persisted in entry options, audited, diagnostics flags only.
