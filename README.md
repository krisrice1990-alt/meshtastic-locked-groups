# Meshtastic Locked Groups

Private Home Assistant integration. A locked department/group messaging
layer on top of the upstream
[meshtastic/home-assistant](https://github.com/meshtastic/home-assistant)
integration. Not a fork: upstream owns the radio, this owns the locking.

## The design

- **The public channel is the standard public channel:** gateway slot 0
  stays on the default LongFast name and key, no custom name, no custom
  key. A stock Meshtastic device or the regular Meshtastic app is
  already on it with zero setup, so a member of the public who never
  got our app or our devices is picked up straight into Public chat.
- **Public fallback:** every spare gateway slot (2-7) is a fallback
  channel set to a common public channel name on the default key
  (`public`, `Public`, `Meshtastic`, `general`, and local names), so a
  member of the public on the wrong channel by mistake is still caught. The integration files their message into Public
  chat and rebroadcasts it onto the real public channel — except an
  unverified emergency-labelled message, which is rebroadcast only
  as an "UNVERIFIED emergency claim" on the public channel, never as
  a trusted `EMERGENCY:` warning. A locked
  message sent on the wrong channel is also still picked up, because
  its own keys prove it. What no integration can catch: a different
  modem preset or frequency, or a channel key the gateway does not
  hold — the radio cannot hear or read those.
- The public sees one plain channel carrying both **public chat** and
  **emergency warnings**, sorted into separate blocks by an
  `EMERGENCY:` prefix. Nothing else.
- Each department/group (Public Works, Rescue, snowmobile club, ...)
  has its own locked chat. The public cannot read it or join it.
- Public chat needs no login and no app of ours. Locked groups are
  reached through our app, which logs into the node-network Home
  Assistant server with a username and password before it can connect
  to this integration. Home Assistant is the brain in the middle: the gateway radio
  holds the keys, Home Assistant sorts each incoming message into that
  group's locked chat block, stores each group's history locked apart,
  and sends back out locked to that group only.
- The app locks a message before it leaves the phone, with a per-member
  key held ahead of time by the app and Home Assistant. The key never
  travels in the message. A small group tag identifies the chat block.
  Nobody else on the mesh can read it in transit. Home Assistant unlocks
  it into the right block and relays it back out locked with the group
  key, which is the copy group members read — unless every other
  member has checked in from the app recently (presence, below), in
  which case they read it off Home Assistant and the second mesh
  crossing is skipped.
- One private **transport channel** on the gateway carries every locked
  group, so the number of groups is not limited by the radio's 8
  channel slots. Gateway slots used: public/emergency + transport = 2,
  freeing the other slots.

## How it hooks upstream

- Listens to the upstream `meshtastic_api_text_message` event
  (sender node, channel index, gateway, packet id, text).
- Sends through the upstream `meshtastic.send_text` action, addressed
  to the configured gateway node and channel slot.
- Creates no entities, so group names and messages never appear in
  entity states. The only Home Assistant surface is admin-only services
  and websocket commands. The `meshtastic_locked_groups_message` event
  carries ids only, never message text.

## Roles, setup page, applications, recovery, private chat (v0.3.3)

- **Roles:** Home Assistant admins are over everything. Each body
  (club/department) has heads who run only their own body: create
  rooms, add/remove members, rotate locks, rename, hand out a
  member's provisioning bundle, confirm MFA resets, start a worker
  password reset. A bundle is shown **once**; showing it again needs
  an explicit head/admin reissue and is audit-logged as a reissue.
  Members from before shown-once tracking get one first show after
  upgrading, then the same rule. Deputies help run the body but are
  least-privilege: rename, add members, remove **workers only**
  (never a head or another deputy), rotate, view the body audit.
  A deputy never sees another member's bundle (their own once, like
  any member), cannot appoint roles, create/delete rooms, confirm
  MFA resets, or reset worker passwords. Heads and deputies see
  every room in their body in setup listings, with member names,
  member ids, user ids, and roles — that listing is not message
  history; history still needs membership (or admin). Workers only
  chat. Every action is re-checked server-side; the page/app hold
  no authority.
- **Setup page:** served by the integration at
  `/api/meshtastic_locked_groups/setup`, self-contained (no external
  assets). Login is the Home Assistant login. Admins see all
  groups, pending applications, audit, and diagnostics (counts and
  health, never message content). Heads see only their body.
  Workers see their own account/chats and no setup controls.
  Deployment, stated plain: the public forms (apply, recover,
  reset) work through a tunnel that exposes only this integration's
  paths. The management side of the setup page needs a Home
  Assistant login token from the **same origin** the page was opened
  on, so tunnel-only exposure cannot log a head in — Home
  Assistant's own login screens are unreachable through that tunnel
  by design. Heads/admins manage from the LAN, a VPN, or a full
  Home Assistant origin; the public applies/recovers through the
  tunnel. Do not expose the whole Home Assistant just to make the
  setup page log in.
- **Self-service application:** a body applies on the page (org,
  head, contact email, desired username, proof field for an
  official email or letter code). Rate-limited with an offline bot
  check (honeypot + signed time-trap; no external captcha).
  Pending applications are walled off: no group, no members, no
  access. Duplicate desired usernames / head emails and spam caps
  (pending total, per-email rate, single-use form token) are
  refused at submit with the same generic answer. A main admin
  approves or rejects the whole setup; approval creates/links the
  head login **before** the group, so a login failure leaves the
  application pending with no orphan group (the admin can create
  the login in Settings > People and approve again with its user
  id). The head sets their password from a one-time emailed token.
  Answers never confirm whether an account exists.
- **Contacts are verified before they route anything.** A username
  a user sets for themselves must match their actual Home Assistant
  login username; an email they set stays pending until they enter
  the one-time token emailed to that address. Unverified contacts
  are not findable for private chat and are never used for password
  or username recovery. A contact a head/deputy enters when adding
  a member is **not** trusted on their say-so: the username counts
  verified only if it matches that member's actual Home Assistant
  login, and the email stays pending until the member proves it
  with the emailed token — so a head cannot plant an email they
  control on someone else and receive their recovery token. Only
  an admin-set email, or one from a main-admin-approved
  application, counts as verified without the token. Password
  changes always use the credential username Home Assistant holds
  for that exact user, never a registry claim. Display names
  are labels only and route nothing, so a copied display name
  cannot receive anyone's requests or mail. Contacts stored before
  verification existed load unverified and must re-verify before
  lookup/recovery uses them.
- **Recovery:** forgot password emails a single-use, one-hour,
  hashed-at-rest reset token to the verified email; the token is
  consumed only after the password actually changes. Forgot
  username is emailed only to the verified contact, never shown on
  the page. Both answer generically and are rate-limited. MFA
  never resets by email: it needs head confirmation plus admin
  approval by **two different people, neither the requester**, one
  pending request per user, expiring in 7 days, all logged. Email
  goes through a configured Home Assistant notify service
  (`notify_service` option, e.g. `notify.smtp`); no credentials
  are hardcoded. Without one, reset email cannot be sent and an
  approved head's temporary password is shown once to the
  approving admin instead.
- **Public private chat:** two logged-in public users, found by
  exact **verified** username/email (no directory, no existence
  confirmation),
  request/accept/decline/block, request limits and expiry. It is
  a locked group of two on the same MLG1 model and transport
  channel, history sealed apart. Either side can block or end it.
- **Audit:** this integration's administrative and account actions
  are recorded (actor, action, target, body, time, source where
  available) — group/member/role changes, bundle shows and
  reissues, application decisions, contact updates and email
  verification, password/MFA reset steps, private-chat
  request/accept/decline/block/end, and the admin services that
  change state. It does **not** record Home Assistant logins
  themselves, message reads, or message sends; it is not a complete
  record of everything that happens in Home Assistant. Entries
  never carry message content or secrets and are bounded to the
  newest 5000 (oldest dropped). Admins see all; heads/deputies see
  only their body.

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

## Limits, stated plain

- Locked messages are short: 114 bytes up (app to Home Assistant),
  108 bytes down (Home Assistant to group), inside one 200-byte
  Meshtastic text. Locking eats the rest. Longer text needs splitting
  in the app, not built yet.
- Only the app with the right keys and Home Assistant can read locked
  messages. The regular Meshtastic app and plain devices see locked
  envelopes they cannot open, on a transport channel they do not have.
- Home Assistant sees plaintext because it holds the keys. Anyone with
  Home Assistant admin access or a Home Assistant backup can read group
  history. History files are sealed per group so a history file alone
  is unreadable, but that does not protect against the Home Assistant
  host itself.
- Sealed group history stays readable through **one** key rotation:
  the current and previous epoch keys are kept. After a second
  rotation, records sealed under older keys are unreadable and are
  skipped. History size is also capped per group (history_size).
- Group messages reach other members through Home Assistant. If Home
  Assistant or the gateway is down, locked group messages wait. Public
  and emergency plain channels still work radio to radio.
- Emergency is listen-only for the public only as far as Home Assistant
  controls it: Home Assistant sends warnings only through the admin
  service and marks incoming emergency messages verified only from
  an authorized department node number **with a valid packet
  signature**, and a verified fallback rebroadcast is labelled by
  the authorized node number that was checked, not by the claimed
  node name. An unverified emergency-labelled message heard on a
  fallback slot is rebroadcast only as an unverified claim on the
  public channel, never as a trusted warning. A plain Meshtastic channel cannot
  stop someone who holds its key from transmitting on it. Making the
  public app itself reject unsigned warnings is a later step
  (see docs/ARCHITECTURE.md).
- Node names and positions are radio-level: this integration cannot
  hide what a node broadcasts on the public channel, or what the
  upstream integration shows Home Assistant users. Set position
  precision to none on public/emergency channels, keep node names
  generic, do not select department nodes in the upstream integration,
  and keep upstream Mesh Chat admin-only or off.
- A group member holds the group key, so a member could forge a
  downlink that looks like it came from Home Assistant. Uplinks cannot
  be forged that way: each member's uplink key is their own. Treat
  downlink sender names as Home Assistant's statement under normal
  operation, not proof against a malicious member.
- Home Assistant has no public API for creating a username/password
  login or resetting a password; this integration uses the built-in
  auth provider when present and reports the exact limit when it is
  not, instead of faking success. If that API is unavailable, an
  admin creates/resets the login in Settings > People and links it.
  A Home Assistant login can also open Home Assistant's own web
  page. Heads/workers are non-admins and this integration creates
  no entities, but the clean setup is a dedicated node-network box
  with nothing personal on it, and only the setup paths exposed
  through the tunnel (public forms only — see the setup-page
  deployment note above; management login needs the LAN/VPN/full
  Home Assistant origin).
- `X-Forwarded-For` is ignored unless the `trust_proxy` option is
  on. Turn it on only when a trusted proxy/tunnel is the sole path
  in and sets that header; anyone who can reach Home Assistant
  directly can spoof it, which would poison rate limits and audit
  source addresses.
- Not government-certified. This is strong everyday locking
  (ChaCha20-Poly1305, per-member credentials, replay rejection), not a
  certified system.

## Status

v0.3.3: presence check-in so locked chat only relays over the mesh
when needed. The app checks in ("I'm here" only — no location, no
content) on login/resume and every 2 minutes while logged in; a
check-in counts fresh for 5 minutes on the server clock. Locked
group/private chat relays back over the mesh only if a member other
than the sender has not checked in fresh (stale, absent, radio-only
with no HA login, or app closed all count as needing it). Presence
is memory-only: an HA restart means unknown, so it relays until apps
check back in. Nobody sees anyone else's presence; diagnostics show
a count only. Public/emergency, key rotation, and provisioning
always send. Config option `always_relay` forces the old
always-relay behaviour. Repeated downlinks are dropped by counter
in the app; server history and the mesh chat block stay separate
views.

v0.3.2 (private repo, on top of the v0.3.1 private_requests fix).
Completeness audit of v0.3.0 found and
fixed: the config flow crashed building its form (stray arguments in
the history-size field), private chat requests carried no direction or
display name for the app, a relayed mesh message was stored in history
twice, anyone could claim another account's username/email for
private-chat lookup and recovery, the head's worker-password-reset
permission had no handler, pending MFA resets and applications could
not be acted on from the setup page (no list/decide controls), heads
could not see rooms in their body they were not a member of, blocking
did not end an existing private chat, and group/member names were not
escaped on the setup page. A second independent audit then failed
that build; round 2 fixed: deputies could provision any member's
bundle and remove heads (now own-bundle/worker-removal only, bundles
shown once with audited head/admin reissue), unverified fallback
emergency messages were rebroadcast as trusted warnings (now
unverified claims on public), and self-set contacts routed private
chat/recovery with no proof (now username must match the HA login
and email must be token-verified). Also: X-Forwarded-For trusted
only with `trust_proxy`, application duplicate/spam caps, approval
no longer creates an orphan group, MFA two-person rule enforced,
reset tokens consumed only after success, deputy setup-page buttons
narrowed to what the server allows, private-request rows carry
`direction`, `display_name`, and `username` for the other party
(app 1.27 shape, never email). A third audit then failed round 2;
round 3 fixed: a head could plant a verified contact on a victim
and take over recovery/password reset (head/deputy contacts now
verify only on HA-login match / emailed token / admin-set, and
password-set uses only the credential username), shown-once
bundles were not saved after claiming on three paths (restart
re-showed them; now claim-then-save everywhere), and a deputy
could add themselves to a room in their body and read its history
(now refused; head/admin self-add still allowed). Also: form
tokens carry a random nonce, verified emergency rebroadcasts are
labelled by authorized node number not claimed name, and contact
registration is serialized against concurrent double-registration.
Offline tests pass (54: protocol,
access control, wiring regressions). Not yet proven on a live Home
Assistant or live radios. The app side (locking on the phone,
provisioning import, group chat blocks) is a separate build that must
implement docs/PROTOCOL.md exactly.

## Install (private, manual)

1. Install the upstream Meshtastic integration from the Marketplace and
   set up the gateway radio. This integration does not program the
   radio; set the gateway's channel slots by hand (Meshtastic app /
   radio settings) to match what you enter in step 3:
   - Public/emergency slot (default 0): the standard public channel,
     default LongFast name and default key. Do not rename it or set
     a custom key, or stock devices will not be on it.
   - Transport slot (default 1): a private channel with its own key,
     shared only by the gateway and member apps. Every locked group
     travels on this one slot.
   - Fallback slots (default 2-7): spare slots set to common public
     channel names on the default key (`public`, `Public`,
     `Meshtastic`, `general`, local names), so a stock device on the
     wrong channel by mistake is still heard. A slot left unset or
     set to something else simply catches nothing.
   Note the gateway's node number, and the node numbers of any
   department nodes allowed to send verified emergency warnings.
2. Copy `custom_components/meshtastic_locked_groups` into the Home
   Assistant `custom_components` folder and restart.
3. Settings > Devices & services > Add integration >
   Meshtastic Locked Groups. Enter the gateway node number (locks
   the integration to that one gateway), the channel slots from
   step 1 (public and emergency can share one; transport must be
   its own slot; fallback slots must not overlap the others), the
   authorized emergency node numbers, and optionally the email
   notify service, public base URL, and `trust_proxy` (only behind
   a trusted proxy/tunnel — see Limits).
4. Create the first group/body as admin (setup page on the LAN or
   the `create_group` service), add the head member, and hand them
   their provisioning bundle in person / by QR. It is shown once;
   a head/admin reissue is the only way to show it again.
