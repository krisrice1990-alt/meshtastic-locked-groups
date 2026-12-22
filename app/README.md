<div align="center">

# Mesh Messenger

**The Android app for Meshtastic Locked Groups — private and public
messaging over a Meshtastic mesh, with no internet.**

[![App](https://img.shields.io/badge/app-v1.36-green)](#install-from-source)
[![Integration](https://img.shields.io/badge/integration-v0.6.1-blue)](https://github.com/krisrice1990-alt/meshtastic-locked-groups)
[![Support](https://img.shields.io/badge/support-PayPal-00457C?logo=paypal&logoColor=white)](https://paypal.me/ricearoni420)

[Quick start](#quick-start) ·
[Two sign-ins](#two-sign-ins) ·
[Features](#features) ·
[How it connects](#how-it-connects) ·
[Install](#install-from-source) ·
[FAQ](#faq) ·
[Limits](#limits-stated-plain) ·
[Support](#support)

</div>

---

Mesh Messenger is the phone half of **Meshtastic Locked Groups**, a Home
Assistant integration for private and public messaging over a Meshtastic
mesh. The app connects to a Meshtastic node; the integration runs in
Home Assistant beside a gateway radio. They talk to each other over the
mesh only.

> **You need both. You cannot use the integration without the app.**

- **Integration (install it first):**
  https://github.com/krisrice1990-alt/meshtastic-locked-groups — this
  page is the app half.
- **Policy:** [POLICY.md](POLICY.md) — privacy, chat rules, admin
  access, and honest limits. Same words in the app and on the setup page.

> **Status, stated plain:** offline checks pass, but this is **not
> live-proven yet** end-to-end on a live Home Assistant, gateway radio,
> member nodes, and phone. That live test is the verdict. There
> is **no APK download** right now — source only, sign your own
> build. **Uninstall any old Mesh Messenger first** if it was
> signed with a different key.

## Quick start

1. Install the **integration** in Home Assistant and connect a gateway
   radio (see the integration page).
2. Build and install this app from source (below).
3. Connect the app to your Meshtastic node, with the right channels
   loaded on the node.
4. Sign in: create a **Public Access** account, or add a locked group
   from its provisioning bundle under **Private organizations**.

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
  integration's local setup page (local and optional) or in the
  app over the mesh, and approved by the top admin.
- **Admin/head setup over mesh** — claim a one-time code from the
  admin/head in the app and the role is bound server-side to your
  Public Access account (an account alone grants no role). Admin
  does all setup over the mesh; head/deputy only their own body.
  No internet, no Home Assistant password over the mesh.
  Members join by provisioning bundle, not by username: paste the
  bundle in the app (**Add locked group from bundle**). That bundle is
  your whole credential for the group, and it carries the group's
  channel slot, shown in the app as "Channel N (slot N)".

Agreeing to the policy is required at Public Access sign-up; the full
policy is readable in the app before you agree.

## Features

| Feature | What it does |
| --- | --- |
| **Private, group, public, emergency chats** | Conversation list with search, last-message previews, and unread markers |
| **Add by username** | Accept / decline / block / report, proof-gated over the mesh |
| **Longer locked messages** | Up to **608 bytes**, split and reassembled automatically (up to 16 parts). Public chat is 200 bytes; signed emergency warnings carry 102 bytes of text |
| **Signed relay check** | The app verifies Home Assistant's signature on every relayed locked message; forged, unsigned, or tampered relays are dropped and never shown |
| **Verified emergency warnings** | A warning shows **Verified** only with a valid server signature; anything else is **Unverified**. The emergency channel is not 911 |
| **Plain channel routing** | Plain text from the regular Meshtastic app is filed in the channel it was sent on; plain text on a locked channel is plain channel chat, never a locked group message |
| **Emoji picker** | One tap inserts the short form (for example `:smile:`); the receiving app shows the emoji. Typed emoji convert to short forms on send |
| **Location attach** | Only when you tap it: exact, approximate (about 1 km), or area only (about 11 km). Nothing is attached or sent without your tap |
| **Delete my account** | In Public Access sign-in: asks twice, second confirm says permanent; account, keys, and chats deleted on the network, local sign-in wiped. Locked groups untouched. Removing a locked group from the phone also asks twice |
| **Node map and queue** | Nodes with a position plotted, list fallback for nodes without GPS, message queue with honest delivery states, notifications, text-to-speech read-aloud |
| **Dark theme** | Big tap targets throughout |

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

There is no APK download right now. Build it from source and
sign it with your own key. **Uninstall any old Mesh Messenger
first** if it was signed with a different key — Android will not
update over an install signed with another key:

- **Requirements:** JDK 17 and Android SDK platform 35
  (`platforms/android-35`) / build-tools 35.0.0, with `ANDROID_HOME`
  set, plus the R8 jar (set `R8_JAR` to its path). No Gradle and no external dependencies;
  `build.sh` uses the Android SDK build tools directly (aapt2,
  javac, R8, zipalign, apksigner) with R8 shrinking and obfuscation.
- `./build.sh` builds a signed APK with **your own** signing key,
  which must live outside the repo tree; passwords are passed by
  environment variable, never stored in the tree.
- `./build.sh --unsigned` runs an unsigned compile-check build.

Never commit a keystore, `signing.properties`, or passwords.

## FAQ

**Do I need the integration too?**
Yes. **You need both. You cannot use the integration without the app** —
and the app's accounts and locked groups need the integration in Home
Assistant beside a gateway radio.

**Does the app use the internet?**
Not for this system. Messages travel over the mesh only. Map tiles need
internet once to cache; markers still plot offline.

**I joined a locked group but see no messages. Why?**
Check the group's channel name/key is loaded on your node in the slot
the bundle names, and that the group is live (approved by the admin,
not still pending). After a channel move or a long time offline, ask
for a fresh provisioning bundle.

**Can the admin read my private chats?**
No, except the one stated exception: an admin can join a Public Access
chat only with a reason members see, logged, lock rotated first, future
messages only. See [POLICY.md](POLICY.md).

**What if I lose my phone?**
Public Access: log in on the new phone with username + password, or
use the recovery code from sign-up to set a new password. Locked
groups: ask for a fresh provisioning bundle.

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

## Contributing

Issues and test reports are welcome — a live test report (phone, node
type, Home Assistant version, what worked and what did not) is the most
useful thing right now. Please never post passwords, provisioning
bundles, keys, or private message content in an issue.

## Support

If this is useful to you, support development here:
**https://paypal.me/ricearoni420**

## License

MIT — see [LICENSE](LICENSE).
