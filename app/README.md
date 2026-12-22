# Mesh Messenger

Android messaging app for Meshtastic through Home Assistant.

Privacy, chat rules, admin access, and honest limits: [POLICY.md](POLICY.md) — same words in the app and on the setup web page.

## The integration

Meshtastic Locked Groups integration: https://github.com/krisrice1990-alt/meshtastic-locked-groups

The integration goes with this app. They talk over Meshtastic only, no internet.

## How it connects

- **Home Assistant TCP proxy, automatic.** Open the app on the same Wi-Fi as Home Assistant and it finds Home Assistant by itself (saved address, mDNS, `homeassistant.local`, then a subnet scan for the Home Assistant web port) and connects to the Meshtastic TCP proxy on port 4403. No button tap needed.
- Direct Wi-Fi/Bluetooth device connection is manual only, when you pick a device yourself.
- Once connected it latches and stays connected until a real drop, then it looks again.

Enable the proxy once in Home Assistant: **Settings → Devices & services → Meshtastic gateway → Configure → Meshtastic TCP Proxy → Enable TCP Proxy, port 4403 → Submit.**

> Security: the TCP proxy has no authentication. Anyone who can reach it can use the gateway. Keep it on a trusted local network and never port-forward port 4403 to the internet.

## Features

- Separate chats like the integration's Mesh Chat: a conversation list with **Channels** and **Direct messages** sections, search, last-message previews, and unread markers. Tap a row to open that chat.
- Node map: nodes that report a position are plotted on OpenStreetMap tiles, with a list fallback for nodes without GPS. Tap a node for last heard, hops, battery, and signal details, or jump straight to its separate chat.
- **Username stamp.** Type a username once; it is stamped on your outgoing plain messages so people know who is messaging. The username is display only and is stored on the phone.
- **Emergency block.** Plain `EMERGENCY: ` messages on the public channel file in their own Emergency block (prefix removed, not duplicated in the public chat). A warning shows **Verified** only when it carries a valid server signature (checked against the server public key from your bundle); anything else is **Unverified** — anyone can type the prefix. Sending from the Emergency block goes plain on the public channel and is unverified.
- **Locked groups.** Offline, Meshtastic only: **no login, no
  internet, no history fetch.** Locked messages travel the mesh
  only — sending is mesh uplink, receiving is the server-signed
  mesh downlink, and the app and the integration connect to each
  other over Meshtastic, never the internet. Messages are locked
  in the app (MLG2) with keys from a provisioning bundle the
  admin/head gives you offline; paste the bundle in the app
  (Settings → Locked groups). That bundle is your whole
  credential. Whole messages cap at 608 bytes and split into
  parts automatically on the group's channel — the bundle carries
  the channel slot (your body's channel, assigned by the top
  admin), the app shows it as "Channel N" and sends on that slot.
  Your node must have that channel name/key in that slot; if your
  body moves channel, ask for a fresh bundle and load the new
  channel on your node. A relay that is not signed by the server is dropped
  and never shown. Internet/Starlink is backup backhaul only for
  a node segment that drops off the mesh — the app never uses it.
- **Private chat.** An admin/head creates it and gives both
  people their bundles offline; paste yours in like any locked
  group. No lookup, no request, no account. It is a locked group
  of two; location attach works there too.
- **Roles.** Heads and deputies run their own group on the local
  server setup page (Home Assistant login, admin/head only).
  Workers need no login at all — bundle plus mesh is everything.
- **Quick emoji + shortcodes.** A row of common emojis sits above every message box (public, private, locked); one tap inserts its short form (:smile:) at the cursor, big tap targets, byte counter/cap (200 plain, 608 locked/private) honoured. Typed emoji convert to shortcodes on send; received :smile: :laugh: :heart: :thumbsup: :fire: :snow: (and the rest of the set, same map in the integration) show as emoji. Unknown codes stay text; \:smile: is a literal :smile:.
- **Location attach.** Tap 📍 in a chat or locked group, choose exact, approximate (about 1 km), or area only (about 11 km), and that rounded location attaches to that message. It only happens on that tap, counts toward the byte limit, and sends only when you tap Send. No permission or no fix attaches and sends nothing.
- **Delete my account.** Public Access sign-in has Delete my account (confirm first): proof-gated over the mesh, account/keys/chats deleted on the network, local sign-in wiped.
- Message queue with honest delivery states, notifications, and text-to-speech read-aloud.
- Connection step log on the Chat screen showing exactly what it tried and why it failed.

## Version 1.33

Two sign-ins, mesh only. **Public Access:** make your own account
(username + password), log in over the mesh, add people by
username (accept/decline/block), private 1-1 chats, group chats
you start and invite usernames to, plus Public and Emergency
channels under that sign-in. Recovery code shown at signup sets
a new password; login on a new phone works with username +
password. Delete my account is in the Public Access sign-in. Locked section (small label: **Private
organizations**) is the existing bundle groups, separate sign-in
state. Locked/private messages cap at 608 bytes in up to 16
parts both directions. Source only — no APK, original signing
key is not on the build machine. Not live-proven yet.

## Version 1.32

Plain channel routing: plain text from any Meshtastic app is
filed in the channel it was sent on — sent on slot 7, shown in
"Channel 8 (slot 7)"; public shows in Everyone/public. The
integration relays plain text back on the same slot (public is
not relayed back, the mesh already broadcast it). Plain text on
a locked channel is plain channel chat, never a locked group
message. Channel labels now show both numbers.

## Version 1.31

Channel assignment: each locked group carries its body's channel
slot from its bundle, shown as "Channel N"; several groups can
share one channel, another set uses another. Old bundles without
a channel default to slot 1.

MLG2 signed relay: the app verifies the server's Ed25519 signature
on every relayed locked message and drops forged/unsigned relays
with a plain notice. Long locked messages up to 608 bytes split
into parts automatically, both ways. Server-signed emergency
warnings show Verified on the mesh. Offline scope applied in
full: presence check-in, server login, history fetch, contact/
email-verify, private-chat request/lookup, and recovery are
removed. Locked sending is mesh uplink only, receiving is the
signed mesh downlink, bundle paste is the only provisioning. **Ask the
admin for a fresh bundle after upgrading** — old bundles no longer
work. Source only — no APK, original signing key is not on the
build machine. Not live-proven yet.

## Build

No Gradle and no external dependencies. `build.sh` uses the Android SDK build tools directly (aapt2, javac, d8, zipalign, apksigner) and generates a local signing keystore on first build. Never commit the keystore or `signing.properties`.

Requirements: JDK 17 and Android SDK platform 34 / build-tools 34.0.0, with `ANDROID_HOME` set (the script sources `~/Android/env.sh` if present in the author's setup; adjust for your machine).

## Notes

- History in the app is what the phone itself has seen through the proxy; there is no backfill from Home Assistant.
- Map tiles need internet once to cache; markers still plot offline.

## Support

If Mesh Messenger is useful to you, you can support development via PayPal: [paypal.me/ricearoni420](https://paypal.me/ricearoni420)

## License

MIT — see [LICENSE](LICENSE).
