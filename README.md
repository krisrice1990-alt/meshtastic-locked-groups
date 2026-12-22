# Meshtastic Locked Groups + Mesh Messenger

[![Integration](https://img.shields.io/badge/integration-v0.5.0-blue)](custom_components/meshtastic_locked_groups/manifest.json)
[![App](https://img.shields.io/badge/app-v1.33-green)](app/README.md)
[![Support](https://img.shields.io/badge/support-PayPal-00457C?logo=paypal&logoColor=white)](https://paypal.me/ricearoni420)

A Home Assistant integration and Android app for private and public
messaging over a Meshtastic mesh — **with no internet**. The integration
runs in Home Assistant beside a gateway radio; the app runs on the phone
beside a Meshtastic node. They talk to each other over the mesh only.

> **You need both. You cannot use the integration without the app.**

This page covers both parts, in order:

1. [**The integration**](#1-the-integration) — Meshtastic Locked Groups (Home Assistant)
2. [**The app**](#2-the-app) — Mesh Messenger (Android, source in [`app/`](app/))

Then: [Limits](#limits-stated-plain) · [Policy and security](#policy-and-security) · [Support](#support)

---

## 1. The integration

Meshtastic Locked Groups is a locked group messaging layer on top of the
upstream [meshtastic/home-assistant](https://github.com/meshtastic/home-assistant)
integration. It is not a fork: upstream owns the radio, this owns the
locking, the accounts, and the routing.

Home Assistant is the brain in the middle. A locked message crosses the
mesh twice by design: the app locks it, the gateway radio delivers it to
Home Assistant, Home Assistant proves the sender, stores it locked, then
relays it back out locked and signed for the group members to read.

### Two sign-ins

- **Public Access** — everybody makes their own account in the app
  (username + password) and logs in over the mesh. Tell someone your
  username, they add you, you accept, decline, or block, then you have a
  private 1-to-1 chat. Start group chats and invite usernames; the
  creator can add and remove members (removal rotates the lock), and
  members can leave. The public channel and the emergency channel live
  under this sign-in.
- **Private organizations** — locked groups set up through the local
  setup page. A new group is created **pending, not live**: it only goes
  live when the top admin approves it and chooses its channel in the
  same step. Members join by provisioning bundle, not by username.

### Features

- Locked private and group messages, signed relay from Home Assistant —
  forged or tampered relays are dropped by the app.
- Messages up to **608 bytes** in locked/private chats, split and
  reassembled automatically (up to 16 parts). Public chat is 200 bytes;
  signed emergency warnings carry 102 bytes of text.
- Add-by-username with accept / decline / block / report.
- Admin approval gate, per-group channel assignment (admin only), and
  suspend / reject from the setup page.
- Plain channel routing: plain text from the regular Meshtastic app is
  filed by channel and relayed back on the same slot, so it shows in
  that channel's chat. Plain direct messages are never filed to a
  channel and never rebroadcast.
- Emoji picker in the app inserts a short form (for example `:smile:`);
  the receiving app shows the emoji.
- Policy and chat rules in the app (agree at sign-up) and on the setup
  page — see [POLICY.md](POLICY.md).
- Diagnostics and a setup checker that report counts and status only —
  never message content, never passwords, never keys.

### Admin access, stated plain

The admin manages accounts and groups from the setup page but does not
read private chats. The one exception: an admin can join a Public Access
chat only by entering a reason that members see in the chat. The join is
logged, the lock rotates first, and it only ever shows messages sent
after the join — never earlier ones. Leaving is announced and rotates
the lock again.

### Install the integration

You need: Home Assistant, the upstream Meshtastic integration, a
gateway radio connected to Home Assistant, and the app below on each
member's phone beside a Meshtastic node.

1. Install the upstream Meshtastic integration in Home Assistant and
   connect your gateway radio.
2. Copy `custom_components/meshtastic_locked_groups` from this repo into
   your Home Assistant `custom_components` folder.
3. Restart Home Assistant, then add **Meshtastic Locked Groups** from
   Settings → Devices & services and pick the gateway.
4. Open the setup page from the integration to approve groups, assign
   channels, and manage Public Access accounts. Keep the setup page on
   your local network only — never expose it to the internet.

### Channels

| Slot | Use |
| --- | --- |
| 0 | Public + emergency — the standard public channel, default LongFast name and key. Do not rename it or set a custom key; stock devices are already on it. |
| 1 | Private transport (default) — locked groups ride here unless the admin assigns another slot. |
| 2–7 | Other channels your network uses. Plain text heard here is filed to that channel and relayed back on the same slot. |

Channels are not set up for you. The gateway radio and member radios
must have the same channel name and key loaded in the same slot, set by
hand in the Meshtastic app or CLI. The integration cannot program the
radio or verify its keys. After the admin moves a group to another
channel, re-provision its members and load that channel on their nodes.

---

## 2. The app

Mesh Messenger is the Android app that goes with this integration. Its
source is in [`app/`](app/) in this repo; see
[`app/README.md`](app/README.md) for app details.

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
`app/build.sh --unsigned`.

---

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

## Support

If this is useful to you, support development here:
**https://paypal.me/ricearoni420**
