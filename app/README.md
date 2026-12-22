# Mesh Messenger

[![App](https://img.shields.io/badge/app-v1.33-green)](#install-from-source)
[![Integration](https://img.shields.io/badge/integration-v0.5.0-blue)](https://github.com/krisrice1990-alt/meshtastic-locked-groups)
[![Support](https://img.shields.io/badge/support-PayPal-00457C?logo=paypal&logoColor=white)](https://paypal.me/ricearoni420)

Mesh Messenger is the Android app for **Meshtastic Locked Groups**, a
Home Assistant integration for private and public messaging over a
Meshtastic mesh — **with no internet**. The app connects to a Meshtastic
node; the integration runs in Home Assistant beside a gateway radio.
They talk to each other over the mesh only.

> **You need both. You cannot use the integration without the app.**

- **Integration:** https://github.com/krisrice1990-alt/meshtastic-locked-groups
  — install it first; this page is the app half.
- **Policy:** [POLICY.md](POLICY.md) — privacy, chat rules, admin
  access, and honest limits. Same words in the app and on the setup page.

---

## Two sign-ins

The first screen has two sections:

- **Public Access** — make your own account (username + password) and
  log in over the mesh. Tell someone your username, they add you, you
  accept, decline, or block, then you have a private 1-to-1 chat.
  Start group chats and invite usernames; the creator can add and
  remove members, and members can leave. The public channel and the
  emergency channel live under this sign-in. A recovery code shown at
  sign-up sets a new password, and log-in on a new phone works with
  username + password.
- **Private organizations** — locked groups set up through the
  integration's local setup page and approved by the top admin.
  Members join by provisioning bundle, not by username: paste the
  bundle in the app (**Add locked group from bundle**). That bundle is
  your whole credential for the group, and it carries the group's
  channel slot, shown in the app as "Channel N (slot N)".

Agreeing to the policy is required at Public Access sign-up; the full
policy is readable in the app before you agree.

## Features

- Private, group, public, and emergency chats, with a conversation
  list, search, last-message previews, and unread markers.
- Add by username with accept / decline / block / report.
- Locked messages up to **608 bytes**, split and reassembled
  automatically (up to 16 parts). Public chat is 200 bytes; signed
  emergency warnings carry 102 bytes of text.
- Signed relay: the app verifies Home Assistant's signature on every
  relayed locked message. A forged, unsigned, or tampered relay is
  dropped and never shown.
- Emergency chat: a warning shows **Verified** only when it carries a
  valid server signature; anything else is **Unverified** — anyone can
  type the prefix. The emergency channel is not 911.
- Plain channel routing: plain text from the regular Meshtastic app is
  filed in the channel it was sent on and shown in that channel's
  chat. Plain text on a locked channel is plain channel chat, never a
  locked group message.
- Emoji picker: one tap inserts the short form (for example
  `:smile:`); the receiving app shows the emoji. Typed emoji convert
  to short forms on send.
- Location attach, only when you tap it: exact, approximate (about
  1 km), or area only (about 11 km). Nothing is attached or sent
  without your tap.
- Delete my account in Public Access sign-in: the account, keys, and
  chats are deleted on the network and the local sign-in is wiped.
  Locked groups are untouched.
- Node map with a list fallback for nodes without GPS, message queue
  with honest delivery states, notifications, and text-to-speech
  read-aloud.
- Dark theme, big tap targets.

## How it connects

For this system the app never uses the internet. It connects to a
Meshtastic node — direct Wi-Fi/Bluetooth when you pick a device
yourself, or at home through the Home Assistant Meshtastic TCP proxy —
and every Public Access and locked message travels over the mesh to
the gateway radio and the integration. A locked message crosses the
mesh twice by design: app → mesh → gateway → Home Assistant (proves
the sender, stores it locked) → signed relay → mesh → member phones.

Enable the at-home proxy once in Home Assistant: **Settings → Devices
& services → Meshtastic gateway → Configure → Meshtastic TCP Proxy →
Enable TCP Proxy, port 4403 → Submit.**

> **Security:** the TCP proxy has no authentication. Anyone who can
> reach it can use the gateway. Keep it on a trusted local network and
> never port-forward port 4403 to the internet.

Your node must have each locked group's channel name and key loaded in
the slot its bundle names, set by hand in the Meshtastic app or CLI.
If a group moves channel, ask for a fresh bundle and load the new
channel on your node.

## Install (from source)

There is **no APK download** for the app right now — no signed build
is published, and the original signing key is not on the build
machine. To build it yourself:

- Requirements: JDK 17 and Android SDK platform 34 / build-tools
  34.0.0, with `ANDROID_HOME` set. No Gradle and no external
  dependencies; `build.sh` uses the Android SDK build tools directly
  (aapt2, javac, d8, zipalign, apksigner) with R8 shrinking and
  obfuscation.
- `./build.sh` builds a signed APK with **your own** signing key,
  which must live outside the repo tree; passwords are passed by
  environment variable, never stored in the tree.
- `./build.sh --unsigned` runs an unsigned compile-check build.

Never commit a keystore, `signing.properties`, or passwords.

## Limits, stated plain

- **Not live-proven yet.** Offline checks pass, but this has not been
  proven end-to-end on a live Home Assistant, gateway radio, member
  nodes, and phone. That live test is the verdict.
- Caps: 608 bytes locked/private, 200 bytes public, 102 bytes signed
  emergency text. Longer plain public/emergency splitting is not
  built.
- Delivery is not guaranteed — it is a radio mesh. The emergency
  channel is not 911 and does not reach emergency services.
- Metadata is visible on the mesh: that a locked message passed, its
  size, and its group tag. The content is locked; the traffic is not
  hidden.
- History in the app is what the phone itself has seen; there is no
  history fetch. Members who are offline can miss lock updates and
  may need a fresh provisioning bundle.
- Map tiles need internet once to cache; markers still plot offline.

## Policy and security

- [POLICY.md](POLICY.md) — privacy, chat rules, admin access
  (including the logged, members-see-it break-glass join), and honest
  limits.
- [SECURITY.md](SECURITY.md) — app security notes: storage,
  permissions, and what obfuscation does and does not do.

## Support

If this is useful to you, support development here:
**https://paypal.me/ricearoni420**

## License

MIT — see [LICENSE](LICENSE).
