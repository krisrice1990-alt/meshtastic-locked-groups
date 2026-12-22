# Meshtastic Locked Groups

Home Assistant integration. A locked group messaging
layer on top of the upstream
[meshtastic/home-assistant](https://github.com/meshtastic/home-assistant)
integration. Not a fork: upstream owns the radio, this owns the locking.

Privacy, chat rules, admin access, and honest limits: [POLICY.md](POLICY.md) — same words in the app and on the setup web page.

## The app

Mesh Messenger app (Android): https://github.com/krisrice1990-alt/mesh-messenger

The app and this integration talk over Meshtastic only, no internet.

## The design

Two sections, exact labels: **Public Access** and the locked
section (small label: **Private organizations**).

- **Public Access:** everybody makes their own account in the app
  (username + password) and logs in over the mesh. Tell someone
  your username, they add you, you accept/decline/block, then
  private 1-1 chat. Start group chats and invite usernames;
  creator can add/remove (removal rotates the lock), members can
  leave. Public channel and emergency channel live under this
  sign-in. The setup page has a Public Access section beside the
  locked section: admin sees accounts (username/created/status/
  counts, public/emergency channel status) and can disable,
  delete, or reset a login — never passwords, never message
  content.
- **Locked section:** existing bodies, admin approval + channel,
  provisioning bundles, unchanged.


- **The public channel is the standard public channel:** gateway slot 0
  stays on the default LongFast name and key, no custom name, no custom
  key. A stock Meshtastic device or the regular Meshtastic app is
  already on it with zero setup, so a member of the public who never
  got our app or our devices is picked up straight into Public chat.
- **Plain channel routing (regular Meshtastic app too):** plain
  text heard on any gateway slot is filed by channel and relayed
  back on the **same slot**, so our app shows it in that channel
  chat — sent on slot 7, shown/relayed on slot 7 ("Channel 8
  (slot 7)"); sent on public, filed in Public chat for everybody.
  Public is **not** relayed back on public: the mesh already
  broadcast it, relaying would duplicate it. Plain text on a
  locked/body channel stays plain channel chat — never filed
  into a locked group, never marked locked/verified. An
  unverified emergency claim stays an unverified claim on its
  own slot, never a trusted warning. Admin can turn plain relay
  off (setup page / options; default on); filing stays. Gateway
  must have a channel loaded in a slot to hear it. Broadcast
  only: a plain direct message to the gateway or another node
  is never filed to a channel/public chat and never
  rebroadcast. A locked
  message sent on the wrong channel is still picked up, because
  its own keys prove it.
- The public sees one plain channel carrying both **public chat** and
  **emergency warnings**, sorted into separate blocks by an
  `EMERGENCY:` prefix. Nothing else.
- Each locked group has its own locked chat. The public cannot read it or join it.
- Public chat needs no login and no app of ours. Public Access
  and locked groups are reached through our app over the
  Meshtastic mesh only: **no internet, no history reading over a
  network connection.** The app and this integration connect to each other
  over Meshtastic, full stop. Home Assistant is the brain in the
  middle: the gateway radio
  holds the keys, Home Assistant sorts each incoming message into that
  group's locked chat block, stores each group's history locked apart,
  and sends back out locked to that group only.
- The app locks a message before it leaves the phone, with a per-member
  key held ahead of time by the app and Home Assistant. The key never
  travels in the message. A small group tag identifies the chat block.
  Nobody else on the mesh can read it in transit. Home Assistant unlocks
  it into the right block and relays it back out locked with the group
  key and **signed by Home Assistant**, which is the copy group
  members read. Relay always fires over the mesh — the phone app is
  Meshtastic-network only, internet is never a message path, and the
  double crossing is the design. Internet/Starlink is only a
  fallback backhaul for a node segment that loses its mesh link to
  the other line (later step, not built); the app never uses it.
- **Channel assignment is per body.** Each body logs in on the local setup page, set up their own body/chats,
  and are locked out from each other. Only the top administrator
  running the node assigns a body to a channel — heads/deputies
  cannot change channel assignment at all, and see their channel
  read-only. Several bodies/groups can share one private transport
  slot (all three on Channel 2, say), and another set can use
  another slot; the admin can reassign a body anytime, and moving
  a body loses no chats, members, keys or history. Groups are not
  limited by the radio's 8 slots — only distinct channels are.
  **After a body moves channel, re-provision its members** (fresh
  bundle showing the new channel) **and load that channel name/key
  into that slot on their nodes**, or they will not hear it.
- **Approval before live.** When a body signs in and
  submits, it is created but **not live**: the head can
  set up chats and members, but no locked message is stored or
  relayed, no provisioning bundle is issued, and no key update is
  sent. The top admin sees a plain pending queue on the setup
  page (body, head, chats/members counts), then **approves and
  chooses the channel in the same step** — only then is the body
  live and bundles can be shown. The admin can instead reject a
  pending body (deleted) or suspend a live body (relay/bundles
  stop until reactivated by approving again with a channel).
  Heads see "Waiting for admin approval" or "Live on Channel N"
  and cannot approve themselves. An admin-created body is live
  immediately. Duplicate body names are refused.

## How it hooks upstream

- Listens to the upstream `meshtastic_api_text_message` event
  (sender node, channel index, gateway, packet id, text).
- Sends through the upstream `meshtastic.send_text` action, addressed
  to the configured gateway node and channel slot.
- Creates no entities, so group names and messages never appear in
  entity states. The only Home Assistant surfaces are admin-only
  services and the local setup page (HA login, admin/head). There
  is no websocket API and no public endpoint. The
  `meshtastic_locked_groups_message` event
  carries ids only, never message text.

## Roles, setup page, private chat

Offline scope, plain: this is an offline communications system.
The app and the integration connect over Meshtastic only. There
is no application form, no email, and no locked history reading
over any network connection. Public Access accounts (above) are
made in the app and log in over the mesh only; locked-section
members use bundles. Internet/Starlink
is backup backhaul only, for a node segment that drops off the
mesh to reconnect to Home Assistant (later step, not built).

- **Roles:** Home Assistant admins are over everything. Each body
  has heads who run only their own body: create
  rooms, add/remove members, rotate locks, rename, hand out a
  member's provisioning bundle. A bundle is shown **once**;
  showing it again needs an explicit head/admin reissue and is
  audit-logged as a reissue. Deputies help run the body but are
  least-privilege: rename, add members, remove **workers only**
  (never a head or another deputy), rotate, view the body audit.
  A deputy never sees another member's bundle, cannot appoint
  roles, and cannot create/delete rooms. Heads and deputies see
  every room in their body in setup listings, with member names,
  member ids, user ids, and roles — that listing is not message
  history, and there is no history read surface for anyone.
  Workers need no Home Assistant login at all; they only chat in
  the app with their bundle. Every action is re-checked
  server-side; the page holds no authority.
- **Setup page:** served by the integration at
  `/api/meshtastic_locked_groups/setup`, self-contained (no
  external assets), for local management only. Login is the Home
  Assistant login; admins see all groups, audit, and diagnostics
  (counts and health, never message content), heads see only
  their body. Do not expose it through a tunnel — it is not an
  internet service. Accounts/groups are created by the admin/head
  here, offline; there is no self-service application.
- **Provisioning is offline:** admin/head adds a member, the
  bundle is shown once on the setup page, and it is handed to
  that member in person / by QR to paste into the app. That
  bundle is the member's whole credential.
- **Private chat:** an admin/head creates it on the setup page
  naming both people, then shows each of them their bundle once
  (provision action) to paste into the app. It is a locked group
  of two on the same MLG2 model and transport channel, history
  sealed apart in HA. No lookup, no request/accept, no block
  list. Admin/head (or a member, on the local page) can end it;
  ending revokes both members and rotates the key.
- **Audit:** administrative actions are recorded (actor, action,
  target, body, time, source where available) — group/member/
  role changes, bundle shows and reissues, private-chat
  create/end, and the admin services that change state. Entries
  never carry message content or secrets and are bounded to the
  newest 5000 (oldest dropped). Admins see all; heads/deputies
  see only their body.

## Services (admin or automation only)

- `create_group` — make a locked group, returns its group tag.
- `add_member` — add a member, returns their one-time provisioning
  bundle (contains secrets; hand it to that member in person / by QR).
- `revoke_member` — remove a member and rotate the group key.
- `rotate_group_key` — change the group key; the new key goes out
  locked per remaining member.
- `send_group_message` — send locked to one group.
- `send_plain_message` — send on the public or emergency channel.
- `list_groups` — groups and members, no secrets.
- `set_body_channel` — admin assigns a whole body (all its chats)
  to a private transport slot. Admin only.
- `set_group_channel` — admin assigns a private chat / standalone
  group to a slot. Body chats follow their body's channel.
- `approve_body` — top admin approves a pending/suspended body
  and chooses its channel; only then is it live.
- `reject_body` — top admin rejects a pending body (deleted).
- `suspend_body` — top admin pauses a live body.

## Limits, stated plain

- Locked messages cap at **608 bytes** whole, split into up to 8
  parts (signed downlink parts carry 38 bytes each). Over that the
  app/server refuse plainly. Emergency warnings signed by HA cap at
  102 bytes of warning text; plain emergency splitting is not built.
- Only the app with the right keys and Home Assistant can read locked
  messages. The regular Meshtastic app and plain devices see locked
  envelopes they cannot open, on a transport channel they do not have.
- Home Assistant sees plaintext because it holds the keys. Anyone with
  Home Assistant admin access or a Home Assistant backup can read group
  history. History files are sealed per group so a history file alone
  is unreadable, but that does not protect against the Home Assistant
  host itself.
- Sealed group history stays readable across **any number** of key
  rotations: every epoch key is kept sealed in HA storage (old saves
  with only the previous epoch migrate). History size is capped per
  group (history_size). The sealed store is HA's record only:
  nobody reads locked history over a network connection, new
  members included — the signed mesh downlink is the only receive
  path. Epoch keys are never sent to members and a revoked
  member gets no new epoch.
- Group messages reach other members through Home Assistant. If Home
  Assistant or the gateway is down, locked group messages wait. Public
  and emergency plain channels still work radio to radio.
- Emergency is listen-only for the public only as far as Home Assistant
  controls it: Home Assistant sends warnings only through the admin
  service and marks incoming emergency messages verified only from
  an authorized node number **with a valid packet
  signature**, and a verified plain relay is labelled by
  the authorized node number that was checked, not by the claimed
  node name. An unverified emergency-labelled message is relayed
  only as an unverified claim on its own slot, never as a
  trusted warning. A plain Meshtastic channel cannot
  stop someone who holds its key from transmitting on it. HA
  warnings are Ed25519-signed and the app marks Verified only on a
  valid signature (or authorized node + packet signature); unsigned
  warnings show Unverified.
- Node names and positions are radio-level: this integration cannot
  hide what a node broadcasts on the public channel, or what the
  upstream integration shows Home Assistant users. Set position
  precision to none on public/emergency channels, keep node names
  generic, do not select member nodes in the upstream integration,
  and keep upstream Mesh Chat admin-only or off.
- A group member holds the group key, but every relay part is
  Ed25519-signed by Home Assistant and the app drops unsigned/forged
  relays, so a member cannot forge a downlink naming someone else.
  If the HA signing key changes, members must be re-provisioned
  (setup check shows the key fingerprint).
- Heads/deputies who use the setup page need a Home Assistant
  login (created by the admin in Settings > People and linked by
  user id when the member is added). That login is local
  management only; workers never log in; Public Access accounts log in over the mesh only.
  Keep the setup page on the LAN/VPN, never tunnel-exposed.
- Not certified. This is strong everyday locking
  (ChaCha20-Poly1305, per-member credentials, replay rejection), not a
  certified system.

## Status

v0.4.0: MLG2 signed relay (HA Ed25519 signature on every downlink
part; member-forged relays dropped), long-message splitting (608
bytes, up to 16 parts, both directions), sealed history across any
number of rotations, signed HA emergency warnings, and a plain
setup checker in diagnostics/setup page (radio-side items listed
as manual checks, never faked). Offline scope applied in full:
presence check-in, app login, websocket history/my-groups,
account/contact/email-verify, applications, recovery, and
private-chat request/lookup surfaces are **removed** — locked
relay always fires over the mesh, bundle paste is the only
provisioning, and the signed mesh downlink is the only receive
path. **Re-provision every member after upgrading** — old MLG1
envelopes/bundles do not work, fresh bundles carry the server
public key. v0.4.1: per-body channel assignment, admin only.
v0.4.2: approval gate — a head-submitted body is created but
not live until the top admin approves it and chooses its
channel; reject/suspend included. v0.4.3: plain channel
routing — plain text filed/relayed by same slot, public filed
public not relayed back. Offline tests pass (58).
Not live-proven yet on Home
Assistant or radios; that live test is the verdict.

## Install (private, manual)

1. Install the upstream Meshtastic integration from the Marketplace and
   set up the gateway radio. This integration does not program the
   radio; set the gateway's channel slots by hand (Meshtastic app /
   radio settings) to match what you enter in step 3:
   - Public/emergency slot (default 0): the standard public channel,
     default LongFast name and default key. Do not rename it or set
     a custom key, or stock devices will not be on it.
   - Transport slots (default slot 1 only): private channels with
     their own keys, shared only by the gateway and member nodes.
     Bodies/groups are assigned to these slots by the admin; add a
     slot in the integration options only after setting that
     channel up on the gateway and member radios.
   - Other slots (2-7): load whatever channels your network uses.
     Plain text heard there is filed to that channel and relayed
     back on the same slot. A slot with no channel loaded hears
     nothing.
   Note the gateway's node number, and the node numbers of any
   member nodes allowed to send verified emergency warnings.
2. Copy `custom_components/meshtastic_locked_groups` into the Home
   Assistant `custom_components` folder and restart.
3. Settings > Devices & services > Add integration >
   Meshtastic Locked Groups. Enter the gateway node number (locks
   the integration to that one gateway), the channel slots from
   step 1 (public and emergency can share one; transport must be
   its own slot; fallback slots must not overlap the others), the
   authorized emergency node numbers. There are no email, public
   URL, or proxy options: nothing here is an internet service.
4. Create the first group/body as admin (setup page on the LAN or
   the `create_group` service), add the head member, and hand them
   their provisioning bundle in person / by QR. It is shown once;
   a head/admin reissue is the only way to show it again.

v0.5.0: two sign-ins. Public Access (own account in the app over
the mesh, add by username with accept/decline/block/report,
private 1-1 and group chats on the MLG2 relay, public + emergency
under that sign-in, admin account list/disable/delete/reset-login
on the setup page with no passwords or content) beside the locked
section (small label: Private organizations), unchanged.
Locked/private whole-message cap raised to 608 bytes in up to 16
parts both directions; public 200 and emergency 102 unchanged.
Account security, plainly: password never travels or is stored —
a PBKDF2 verifier travels sealed to HA's X25519 key and HA stores
that verifier plus the app-generated account secret; login on a
new phone works with username + password, recovery code shown at
signup sets a new password, no email/internet reset. First hello
pins HA's signing key (trust on first use); a changed key is
refused. Chat keys are delivered sealed under each account's
secret; HA holds group keys and sealed history as with locked
groups, but no admin surface shows Public Access message content.
Not live-proven on HA/radios/phone.

Emoji shortcodes: wire and history carry the short form (:smile: :laugh: :heart: :thumbsup: :fire: :snow: and the rest of the set, same map as the app in `emoji_shortcodes.py`); screens expand them, unknown codes stay text, \:smile: is literal. Self-delete: a Public Access account holder can delete their own account from the app (proof-gated `delete_account` op; chats revoke+rotate, requests/invites/contacts cleaned). Admin break-glass: silent generic management of Public Access chats is refused. An admin may join one only through the dedicated logged action/service with a reason members see; the key rotates before joining (future messages only), a system notice is relayed to the chat, and leaving rotates again.

Support: https://paypal.me/ricearoni420
