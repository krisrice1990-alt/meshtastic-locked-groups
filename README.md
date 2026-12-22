<div align="center">

# Meshtastic Locked Groups + Mesh Messenger

**Private and public messaging over a Meshtastic mesh — with no internet.**

[![Integration](https://img.shields.io/badge/integration-v0.5.0-blue)](custom_components/meshtastic_locked_groups/manifest.json)
[![App](https://img.shields.io/badge/app-v1.33-green)](app/README.md)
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
> member nodes, and phone. That live test is the verdict. There is
> **no APK download** for the app right now — source only.

## Quick start

1. **Install the integration** in Home Assistant (steps below) and
   connect a gateway radio through the upstream Meshtastic integration.
2. **Build and install the app** from source in [`app/`](app/) on each
   phone, beside a Meshtastic node with the right channels loaded.
3. **Sign in** — create a **Public Access** account in the app, or add a
   locked group from its provisioning bundle under
   **Private organizations**.
4. **Approve groups** on the integration's local setup page: a new
   locked group is pending, not live, until the top admin approves it
   and chooses its channel.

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

Day-to-day configuration happens on the local setup page, signed in:

- **Approve / reject / suspend** locked groups; approval and channel
  choice happen in the same step, admin only.
- **Assign channels** per group, admin only. Moving a group loses
  nothing, but members must be re-provisioned and the new channel
  loaded on their nodes.
- **Manage Public Access accounts** — see accounts and status, disable,
  delete, or reset a login. Never passwords, never message content.
- **Setup checker** — pass / warn / manual checks for gateway, slots,
  and signing key, with no secrets shown.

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

There is **no APK download** for the app right now — no signed build is
published. To build it yourself, use the source in [`app/`](app/):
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
| Group created but nothing relays | It is probably still **pending** — the top admin must approve it and choose its channel on the setup page |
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
