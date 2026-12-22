# Architecture and gap list

Our own integration sitting on top of upstream
meshtastic/home-assistant, not a fork. Upstream does the radio work
(hear channels, record, send). This integration listens to upstream
message events, unlocks, sorts into locked chat blocks, stores apart,
and sends replies through the upstream send action. This scope is not
proposed upstream.

## Upstream hooks used (verified against upstream main, 2026-12-20)

- Event `meshtastic_api_text_message`: envelope
  `{config_entry_id, node, message_id, data: {from, from_id, to:
  {node, channel}, gateway, message, hops_away, via_mqtt,
  xeddsa_signed, reply_id, is_reaction}}`. Channel index is the
  gateway's own slot. Channel broadcast: `to.node` is null;
direct message: `to.node` is the destination node number.
- Action `meshtastic.send_text`: fields `text`, `from` (gateway node
  number/id), `to`, `channel` (slot number as string or channel
  entity), `ack`, `sent_by`, `reply_id`, `is_reaction`.
- Upstream Mesh Chat history is per channel/node and visible to
  whoever may use the chat; locked groups must not live there. This
  integration keeps its own sealed per-group history and creates
  only the two web-setup switch entities (no group/message data).

## Gap list status

1. **Unlock app-locked messages in HA, right chat block** — built.
   Uplink envelopes open only with the member credential; sorted by
   group tag into that group's history; relayed locked to the group.
2. **Lock each group inside HA** — built for the HA
   surface: only web-setup switch entities, admin-only services +
   local setup page, event carries
   ids only, history sealed per group. Home Assistant admin/backup
   access still reads everything; that is inherent to HA holding keys.
3. **Emergency listen-only for the public** — partial, by physics.
   HA warnings are now Ed25519-signed (v0.4.0) and the app marks
   Verified only on a valid signature or an authorized node with a
   valid packet signature. A plain channel key still lets its
   holder transmit unsigned warnings; no integration can stop that
   radio-side, they just show Unverified.
4. **Hide locked channels from the public in HA** — built here (no
   entities/panel for non-admins). Upstream's own entities and Mesh
   Chat must be kept admin-only or off, and member nodes not
   selected upstream; that is gateway setup, documented in README.
5. **Prove who sent a locked message** — built. Per-member uplink key;
   impersonation needs that member's secret. Shared/lost device proves
   the credential, not the person, until revoked. Relay proof is the
   HA Ed25519 signature on every downlink part (v0.4.0): the group key
   alone would let any member forge a relay naming someone else, so
   apps drop unsigned/forged relays.
6. **Key handling in HA** — built: create group, add member
   (provisioning bundle), revoke member, rotate key with per-member
   key updates. Offline members miss rotation updates and need a
   re-send or re-provision; app must surface that.
7. **Store each group's history locked apart** — built. One sealed
   store per group tag; public and emergency histories separate.
   Records sealed under the group key/epoch; every epoch key kept
   sealed in HA storage so history survives any number of rotations.
8. **More than 6 locked groups on one gateway** — built. Locked
   groups ride private transport slots assigned per body by the
   top admin only: several bodies/groups share one slot (all on Channel 2), another set uses another
   slot, bodies move between slots without losing chats/members/
   keys/history. Public chat + emergency warnings share one public
   channel (sorted by EMERGENCY: prefix). Distinct channels are
   capped by the 8 slots; groups are not. After a move, members
   need a fresh bundle and that channel loaded on their nodes.
   The real limit becomes mesh airtime: every group message crosses
   the mesh twice (uplink + signed relay downlink). That double
   crossing is the design: the phone app is Meshtastic-network only
   and internet is never a message path.
9. **Hide node names and positions from the public** — setup, not
   code. Position precision none on public/emergency, generic node
   names, member nodes unselected upstream. A node broadcasting
   position/name on the public channel is visible to anyone in range;
   no HA integration can undo that.

## Decisions and tradeoffs

- **Relay model**: members read the Home Assistant downlink, not each
  other's uplinks. That is what makes sender proof strong and keeps
  one history of record, at the cost of double airtime and Home
  Assistant/gateway being required for group delivery. Public and
  emergency plain channels keep working without HA.
- **Approval gate (v0.4.2)**: a head-created body is pending —
  setup allowed, but no relay, no stored locked messages, no
  bundles, no key updates sent — until the top admin approves
  it and chooses its channel in the same signed-in step.
  Reject deletes a pending body; suspend pauses a live one
  (reactivate = approve again with a channel). Admin-created
  bodies are active immediately; pre-gate bodies migrate active.
  Duplicate body names refused; max 3 pending per head.
- **No presence, relay always (v0.4.0)**: the v0.3.3 presence
  check-in was removed on Kris's order. Locked relay always fires
  over the mesh; there is no check-in, no relay gating, and no
  send-through-server path anywhere. No websocket API at all.
- **Internet = fallback backhaul only (later step, not built)**:
  internet/Starlink is only for when a node or segment drops and
  loses its mesh connection to the other line — then that segment
  reconnects back through Starlink to Home Assistant. The phone app
  never uses internet. No MQTT/backhaul code in this build.
- **Splitting (v0.4.0)**: whole locked messages cap at 608 bytes in
  up to 16 parts (signed downlink chunk 38 bytes is the tight side).
  Out-of-order/duplicate parts handled; conflicting parts drop the
  whole set; incomplete sets expire in 10 minutes, bounded memory.
- **Setup checker (v0.4.0)**: diagnostics + setup page show a plain
  pass/warn/manual list (gateway, slots, authorized nodes, notify,
  signing fingerprint, counters). Radio-side name/position/slot keys
  cannot be verified from the integration and are listed as manual
  checks, never faked as passes.
- **Text envelopes, not a custom portnum**: upstream send is text-only,
  so locked traffic rides as text on the transport channel. Base85
  keeps the size cost down (608-byte whole messages, split).
- **Single gateway config**: one entry, one gateway node number,
  public/emergency slot (shared by default) plus transport slot. Multi-gateway (same groups heard/sent through
  several gateways, per-gateway channel maps) is a later step; packet
  dedupe by (sender, packet id) is already in.

## Roles and access (offline scope)

- Model: a body holds rooms; every room is its
  own locked Group with its own key/tag sharing one `body_id`.
  Head authority is scoped to the body, deputy is a reduced head,
  worker is chats only, HA admin is over everything. Role checks
  run server-side in one dispatcher behind the local setup page
  HTTP action endpoint (HA login required). There is no
  websocket API and no public endpoint. Public Access accounts
  log in over the mesh only (see Public Access below).
- Setup page: integration-served, self-contained HTML, HA login
  token same-origin, no secrets in the page, local management
  only — never tunnel-exposed. Locked groups are created by
  admin/head here, offline; Public Access accounts are made by
  people in the app over the mesh and only listed/managed here.
  No applications, no email.
- Provisioning: bundle shown once on the setup page, handed over
  in person / by QR, pasted into the app. That is the member's
  whole credential; workers need no HA login.
- Private chat = locked group of two (`kind="private"`), created
  by admin/head naming both people; each is provisioned by
  bundle. No lookup/request/block. End = revoke + rotate.
  Sealed history apart in HA; no history read surface exists —
  the signed mesh downlink is the only receive path.
- Audit log persisted with access state, bounded 5000, no message
  content/secrets; admin all, head/deputy own body.
- Diagnostics: counts, epochs, failed/replay/unknown/stale
  envelope counters, setup checks. No message content. Node/
  radio health belongs to the upstream Meshtastic integration.
- Internet/Starlink: backup backhaul only for a dropped node
  segment to reconnect to HA (later step, not built). The app
  and this integration connect over Meshtastic only.
- Nothing here is live-proven on HA or radios yet.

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
