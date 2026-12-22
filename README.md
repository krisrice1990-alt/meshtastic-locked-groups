<div align="center">

# Meshtastic Locked Groups + Mesh Messenger

**Private and public messaging over a Meshtastic mesh — with no internet.**

[![Integration](https://img.shields.io/badge/integration-v0.6.1-blue)](custom_components/meshtastic_locked_groups/manifest.json)
[![App](https://img.shields.io/badge/app-v1.36-green)](app/README.md)
[![Downloads](https://img.shields.io/github/downloads/krisrice1990-alt/meshtastic-locked-groups/total)](https://github.com/krisrice1990-alt/meshtastic-locked-groups/releases)
[![Support](https://img.shields.io/badge/support-PayPal-00457C?logo=paypal&logoColor=white)](https://paypal.me/ricearoni420)

A Home Assistant integration and an Android app that work as one system.
The integration runs in Home Assistant beside a gateway radio; the app
runs on the phone beside a Meshtastic node. They talk to each other over
the mesh only.

> **You need both. You cannot use the integration without the app.**

[Quick start](#quick-start) ·
[1. The integration](#1-the-integration) ·
[2. The app](#2-the-app) ·
[Channels](#channels) ·
[FAQ](#faq) ·
[Limits](#limits-stated-plain) ·
[Support](#support)

</div>

---

## Why this exists

Stock Meshtastic gives you channels and direct messages, with identity
tied to a device. This system adds the missing layer on top of stock
firmware and the upstream Home Assistant integration:

- **Accounts** — people sign in with a username, add each other by
  username, and chat privately, instead of identity being only a node.
- **Locked groups** — group chats that stay locked on the mesh, with an
  admin who approves each group and picks its channel before it goes live.
- **No internet** — every message in this system travels over the mesh.
  If the internet is down, the system still works.

> **Status, stated plain:** offline tests pass, but this is **not
> live-proven yet** end-to-end on a live Home Assistant, gateway radio,
> member nodes, and phone. That live test is the verdict. There
> is **no APK download** right now — source only, sign your own
> build. **Uninstall any old Mesh Messenger first** if it was
> signed with a different key.

## Quick start

1. **Install the integration** in Home Assistant (steps below) and
   connect a gateway radio through the upstream Meshtastic integration.
2. **Build and install the app** from source in [`app/`](app/) on each
   phone, beside a Meshtastic node with the right channels loaded.
3. **Sign in** — create a **Public Access** account in the app, or add a
   locked group from its provisioning bundle under
   **Private organizations**.
4. **Approve groups** in the app over the mesh (admin/head setup,
   claimed with a one-time code from the local setup page) or on
   that local page: a new locked group is pending, not live, until
   the top admin approves it and chooses its channel.

## Features at a glance

| Feature | What it does |
| --- | --- |
| **Public Access accounts** | Make your own account in the app (username + password), log in over the mesh, add people by username with accept / decline / block / report |
| **Private and group chats** | 1-to-1 and group chats under Public Access; creator adds/removes members, removal rotates the lock, members can leave |
| **Private organizations** | Locked groups set up on the local setup page; pending until the top admin approves and chooses the channel; members join by provisioning bundle |
| **Public + emergency channels** | Live under the Public Access sign-in, on the standard public channel stock devices already use |
| **Signed relay** | Home Assistant signs every relayed locked message; the app drops forged, unsigned, or tampered relays |
| **Longer locked messages** | Up to **608 bytes** in locked/private chats, split and reassembled automatically (up to 16 parts). Public chat is 200 bytes; signed emergency warnings carry 102 bytes of text |
| **Plain channel routing** | Plain text from the regular Meshtastic app is filed by channel and relayed back on the same slot; plain direct messages are never filed to a channel and never rebroadcast |
| **Emoji picker** | One tap inserts a short form (for example `:smile:`); the receiving app shows the emoji |
| **Policy and chat rules** | In the app (agree at sign-up) and on the setup page — see [POLICY.md](POLICY.md) |
| **Diagnostics** | Setup checker and counters report status only — never message content, never passwords, never keys |
| **Admin/head setup over mesh** | Signed-in admin/head does setup in the app over the mesh with a one-time claim code binding the role server-side; web setup page stays local and optional; no internet, no HA password over mesh |

---

## 1. The integration

**Meshtastic Locked Groups** is a locked group messaging layer on top of
the upstream
[meshtastic/home-assistant](https://github.com/meshtastic/home-assistant)
integration. It is not a fork: upstream owns the radio; this owns the
locking, the accounts, and the routing.

Home Assistant is the brain in the middle. A locked message crosses the
mesh twice by design: the app locks it, the gateway radio delivers it to
Home Assistant, Home Assistant proves the sender and stores it locked,
then relays it back out locked and signed for the group members to read.

### Two sign-ins

- **Public Access** — everybody makes their own account in the app
  (username + password) and logs in over the mesh. Tell someone your
  username, they add you, you accept, decline, or block, then you have a
  private 1-to-1 chat. Start group chats and invite usernames. The
  public channel and the emergency channel live under this sign-in.
- **Private organizations** — locked groups set up through the local
  setup page. A new group is created **pending, not live**: it only goes
  live when the top admin approves it and chooses its channel in the
  same step. Members join by provisioning bundle, not by username.


### Admin/head setup in the app, over the mesh

The web setup page is **local and optional**. A signed-in admin or
head can do the setup actions in the app **over the mesh** — no
internet path, and no Home Assistant password ever travels over the
mesh:

1. The top admin issues a **one-time claim code** on the local setup
   page (a head can issue head/deputy codes for their own body, on
   the page or in the app). Codes expire in 15 minutes, work once,
   and wrong guesses lock claiming for 15 minutes.
2. The person claims the code in the app while signed in to
   **Public Access**. A Public Access account alone grants no role:
   the server binds the role to that exact account, the binding
   expires after 90 days, and it can be revoked on the setup page
   or in the app. Deleting the account deletes the binding; a new
   account reusing the username gets no role.
3. The admin/head screen then appears in the app. **Admin** can
   approve a body and choose its channel, reject/suspend bodies,
   assign channels, decide pending deletes, restore/purge deleted
   backups, manage Public Access accounts (username/status/counts
   only: disable/enable/delete/reset-login/restore), manage
   bodies/chats/members (create/rename/delete-request, add/remove
   member, set role, rotate, provision bundle shown once), see
   counts-only diagnostics, and toggle transport channels / plain
   channel relay. **Head** gets the same for their own body only
   (deletes are requests the admin decides; channels and accounts
   stay admin-only). **Deputy** is reduced: own-body lists, rename,
   add member (never sees another member's bundle), remove workers,
   rotate.
4. Every action is proof-gated (single-use nonce), checked
   server-side against the binding and its scope, rate-limited,
   audited, and answered with a signed reply in small capped pages.
   No list or diagnostics reply carries message content, passwords,
   verifiers, account secrets, or group keys. The one explicit
   exception is a provisioning bundle (or a freshly issued claim
   code) shown once to the proof-gated admin/head who asked; if a
   bundle cannot fit one capped mesh reply it is not shown and the
   app says to use the local setup page.

The local setup page still does everything it did before, and is
where the first admin claim code comes from.

**Web page settings (admin):** the web setup page can be turned
**off** (default **on**) and remote/internet access to it allowed
(default **off** = local network only: loopback/private/link-local
addresses, forwarded-for headers never trusted). Off refuses every
web setup endpoint while admin/head setup in the app over the mesh
keeps working; remote on still requires the HA admin/head login.
Change them on the setup page, in the app admin screen over mesh,
in the integration options, with the admin/automation
`meshtastic_locked_groups.set_web_setup` service (`enabled` /
`remote` fields, so automations can toggle the page), or with the
two switch entities (**Web setup page**, **Web setup remote
access** — the only entities this integration creates; no group
names or messages in entity states). Settings persist in the entry
options (settings backup carries them) and every change is audited.


### Admin access, stated plain

The admin manages accounts and groups from the setup page but does not
read private chats. The one exception: an admin can join a Public Access
chat only by entering a reason that members see in the chat. The join is
logged, the lock rotates first, and it only ever shows messages sent
after the join — never earlier ones. Leaving is announced and rotates
the lock again.

### Requirements

- Home Assistant with the upstream Meshtastic integration installed
- A gateway radio connected to Home Assistant
- The Mesh Messenger app (below) on each member's phone, beside a
  Meshtastic node
- Channel names and keys loaded by hand on the gateway and member
  radios (see [Channels](#channels))

### Install the integration

1. Install the upstream Meshtastic integration in Home Assistant and
   connect your gateway radio.
2. Copy `custom_components/meshtastic_locked_groups` from this repo into
   your Home Assistant `custom_components` folder.
3. Restart Home Assistant, then add **Meshtastic Locked Groups** from
   **Settings → Devices & services** and pick the gateway.
4. Open the setup page from the integration to approve groups, assign
   channels, and manage Public Access accounts.

> **Keep the setup page on your local network only.** Never expose it
> to the internet.

### Configuration

Day-to-day configuration happens in the app over the mesh
(admin/head, above) or on the local setup page, signed in:

- **Approve / reject / suspend** locked groups; approval and channel
  choice happen in the same step, admin only.
- **Assign channels** per group, admin only. Moving a group loses
  nothing, but members must be re-provisioned and the new channel
  loaded on their nodes.
- **Manage Public Access accounts** — see accounts and status, disable,
  delete, or reset a login. Never passwords, never message content.
- **Setup checker** — pass / warn / manual checks for gateway, slots,
  and signing key, with no secrets shown.

### Removing and re-adding: settings backup

If you delete the Meshtastic Locked Groups entry and add it again,
your settings come back. The integration keeps a settings backup in
Home Assistant's local `.storage` folder
(`meshtastic_locked_groups.settings_backup`) and offers
**Restore saved settings** when you add it again. You can also set
up new, or delete the backup right there in that same screen.

- The backup holds only the entry settings: channel slots, gateway
  node number, authorized emergency node numbers, history size, and
  the plain-channel relay switch. It holds **no group keys, no
  member keys, no passwords, and no messages**. Bodies, chats,
  members, Public Access accounts, keys, and history live in
  separate local stores that deleting the entry does not delete,
  so restoring the settings on re-add brings the whole setup
  back. Clearing the backup deletes only the saved settings,
  never those stores.
- Treat the backup as sensitive anyway: it names your gateway and
  which nodes may send emergency warnings. It stays on this Home
  Assistant machine, in `.storage` — the same place and protection
  as Home Assistant's own config-entry storage. Nothing is sent
  anywhere; this integration is offline, Meshtastic only.
- **To remove the settings for good: delete the entry, then clear
  the backup.** Either call the
  `meshtastic_locked_groups.clear_settings_backup` service (admin
  only; it stays available after the entry is deleted until Home
  Assistant restarts), or add the integration again and pick
  **Delete the saved settings backup**. While an entry is set up,
  its settings are saved again, so clearing first does not stick.
- Deleting a chat, or removing or deleting a person, asks for
  confirmation **twice** — on the setup page and in the app
  (delete account, leave/remove in a Public Access group, remove a locked group). The second
  confirmation says plainly that it is permanent. Cancelling at
  either step deletes nothing.
- A head or user deleting their body/setup or a chat on the
  setup page does not delete anything by itself: it asks twice,
  then the request waits for the top admin, who is notified
  (setup-page banner, Home Assistant notification, and an event
  with ids only — no message content). Only admin approval
  deletes; rejecting leaves the body/chat exactly as it was,
  and the requester can cancel their own request. The queue is
  saved with the rest of the setup, so it survives a restart.
- Every approved or direct admin body/chat delete first backs
  the body/chat up (kept 30 days, local storage only, then auto-purged with keys and sealed history). Public Access
  account deletes (admin or the person's own — self-delete is
  immediate, no approval) and a public chat ending are backed
  up the same way. The admin can restore an accidental delete
  from the setup page, or purge the backup for good, sealed
  history included — until then it holds the old keys, so purge
  it when you are sure.

### More mesh tools

- **Catch-up:** missed messages sync back over the mesh,
  proof-gated, in small capped pages (at most 20 messages,
  sealed reply at most 4096 bytes and 24 mesh frames,
  rate-limited to 6 pages a minute per chat). You only get messages from after you joined
  that chat. Restricted locked groups can catch up too.
- **Receipts + retry:** Home Assistant sends a signed receipt
  that marks only the exact message it names; failed relays
  queue in a retry outbox with backoff, retried on a timer.
- **Reactions + quote replies** ride inside normal messages.
- **Mute** a sender on your phone only; the admin can
  **relay-block** a node so its plain/locked traffic is dropped.
- **QR bundle/invite:** show your invite QR in the app, scan
  with the camera (permission only when you tap Scan; a scanner
  app does the reading, paste text always works instead).
  A full bundle can be too large for one QR code; then the app
  says so plainly and shows the text to copy instead.
- **Last-seen roster + opt-in location share:** location is
  stored only when a person explicitly shares it, expires
  after 1 hour, and the roster only shows you, your contacts
  and people in chats you share.
- **HA commands over mesh:** admin-listed accounts only,
  allowlisted services only — never shell, locks or alarms.
- **SOS + safety check-in:** SOS goes plain on the emergency
  channel with your location when you allow it, not 911.
  Repeat SOS from one sender is coalesced for 60 seconds.
  Safety timer is checked every minute and notifies the
  admin if overdue.
- **Offline maps:** download the map area at home (at most
  900 tiles / about 15 MB estimated, OpenStreetMap source,
  progress and completion shown, 64 MB cache cap), use offline.
- **Repeat rule:** the same unchanged message cannot send again
  for 30 seconds. Only emergencies may repeat.
- **Marketplace packaging:** `hacs.json` and a
  hassfest/Marketplace validation workflow. (Brand icon not in
  the repo yet.)


**Airtime, stated plain:** LoRa is slow and shared. A locked
message crosses the mesh twice (phone to Home Assistant, then
back locked), long messages split into parts, and catch-up,
receipts, reactions and retries each spend airtime too. That is
why catch-up pages, SOS repeats and identical-message repeats
are capped/rate-limited, and why there is no typing indicator.
On a busy or long-hop mesh, delivery can take minutes and is
never guaranteed.

### Channels

| Slot | Use |
| --- | --- |
| 0 | Public + emergency — the standard public channel, default LongFast name and key. Do not rename it or set a custom key; stock devices are already on it. |
| 1 | Private transport (default) — locked groups ride here unless the admin assigns another slot. |
| 2–7 | Other channels your network uses. Plain text heard here is filed to that channel and relayed back on the same slot. |

Channels are not set up for you. The gateway radio and member radios
must have the same channel name and key loaded in the same slot, set by
hand in the Meshtastic app or CLI. The integration cannot program the
radio or verify its keys.

---

## 2. The app

**Mesh Messenger** is the Android app that goes with this integration.
Its source is in [`app/`](app/) in this repo; see
[`app/README.md`](app/README.md) for full app details.

- First screen: **Public Access** (create account / log in) and the
  locked section, labelled **Private organizations** (add a locked
  group from its bundle).
- Private, group, public, and emergency chats; add people by username.
- Emoji picker, location attach with exact / approximate / area-only
  choice, dark theme, big tap targets.
- The app never uses the internet for this system. It connects to a
  Meshtastic node and everything travels over the mesh.

### Install the app (from source)

There is no APK download right now — build the app from the
source in [`app/`](app/) and sign it with your own key.
**Uninstall any old Mesh Messenger first**: a build signed with a
different key will not update over an old install. To build it:
`app/build.sh` builds with R8 shrinking and obfuscation and expects
your own signing key outside the repo tree, with passwords passed by
environment variable. An unsigned compile-check build is available with
`app/build.sh --unsigned`. Details in [`app/README.md`](app/README.md).

---

## FAQ

**Do I need both parts?**
Yes. **You need both. You cannot use the integration without the app.**
The integration is the brain in Home Assistant; the app is how people
sign in and chat.

**Does it need the internet?**
No. Integration and app talk over Meshtastic only. (Map tiles in the app
need internet once to cache; markers still plot offline.)

**Does it need custom firmware?**
No. Stock Meshtastic firmware, plus the upstream Home Assistant
integration for the gateway radio.

**Why does a locked message cross the mesh twice?**
That is the design. The app locks it, Home Assistant proves the sender
and stores it locked, then relays it back out locked and signed. That
is what makes accounts, approval, and locked groups work with no
internet in the field.

**Can the admin read private chats?**
No, except the one stated exception: an admin can join a Public Access
chat only with a reason members see, logged, lock rotated first, future
messages only. See [POLICY.md](POLICY.md).

**What happens to plain messages from the regular Meshtastic app?**
They are filed by the channel they were sent on and relayed back on the
same slot, so they show in that channel's chat. Plain direct messages
are never filed to a channel and never rebroadcast. Plain text is
never shown as a locked or verified message.

**A group was moved to another channel and messages stopped. Why?**
Members need a fresh provisioning bundle and the new channel name/key
loaded on their nodes in the new slot. Same after being offline through
a lock update.

**Is the emergency channel a replacement for 911?**
No. It does not reach emergency services, and delivery on a radio mesh
is never guaranteed.

## Troubleshooting

| Symptom | Check first |
| --- | --- |
| Group created but nothing relays | It is probably still **pending** — the top admin must approve it and choose its channel, in the app over the mesh or on the local setup page |
| Locked messages never arrive | Channel name/key and slot must match on gateway and member radios, loaded by hand; re-provision after any channel move |
| Public chat works, locked chat does not | Slot 0 is the public channel; locked groups ride their assigned transport slot (default slot 1) — check that slot is loaded on every node |
| Relayed message dropped by the app | Forged, unsigned, or tampered relays are dropped on purpose; check the gateway/integration pairing |
| Member missed messages while offline | They may have missed a lock update — send a fresh provisioning bundle |

## Limits, stated plain

- **Not live-proven yet.** Offline tests pass (integration and app), but
  this has not been proven end-to-end on a live Home Assistant, gateway
  radio, member nodes, and phone. That live test is the verdict.
- Locked/private cap is 608 bytes per message; public is 200 bytes;
  signed emergency text is 102 bytes. Longer plain public/emergency
  splitting is not built.
- Delivery is not guaranteed — it is a radio mesh. The emergency
  channel is not 911 and does not reach emergency services.
- Metadata is visible on the mesh: that a locked message passed, its
  size, and its group tag. The content is locked; the traffic is not
  hidden.
- Members who are offline can miss lock updates and may need a fresh
  provisioning bundle.
- One gateway. Multi-gateway setups are not built.

## Policy and security

- [POLICY.md](POLICY.md) — privacy, chat rules, admin access, and
  honest limits. Same words in the app and on the setup page.
- [SECURITY.md](SECURITY.md) — integration security notes.
- [`app/SECURITY.md`](app/SECURITY.md) — app security notes.
- [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) and
  [docs/PROTOCOL.md](docs/PROTOCOL.md) — how it works under the hood.

## Contributing

Issues and test reports are welcome — a live test report (Home
Assistant version, gateway radio, node types, what worked and what did
not) is the most useful thing right now. Please never post passwords,
provisioning bundles, keys, or private message content in an issue.

## Support

If this is useful to you, support development here:
**https://paypal.me/ricearoni420**
