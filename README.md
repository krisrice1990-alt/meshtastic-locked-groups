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
  chat and rebroadcasts it onto the real public channel. A locked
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
  key, which is the copy group members read.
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
- Group messages reach other members through Home Assistant. If Home
  Assistant or the gateway is down, locked group messages wait. Public
  and emergency plain channels still work radio to radio.
- Emergency is listen-only for the public only as far as Home Assistant
  controls it: Home Assistant sends warnings only through the admin
  service and marks incoming emergency messages verified only from
  authorized department node numbers. A plain Meshtastic channel cannot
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
- Not government-certified. This is strong everyday locking
  (ChaCha20-Poly1305, per-member credentials, replay rejection), not a
  certified system.

## Status

v0.2.0. Offline protocol tests pass. Not yet proven on a live Home
Assistant or live radios. The app side (locking on the phone,
provisioning import, group chat blocks) is a separate build that must
implement docs/PROTOCOL.md exactly.

## Install (private, manual)

1. Install the upstream Meshtastic integration from the Marketplace and
   set up the gateway radio. Give the gateway two channels: one public
   channel for public chat and emergency warnings, and a private
   transport channel with its own key.
2. Copy `custom_components/meshtastic_locked_groups` into the Home
   Assistant `custom_components` folder and restart.
3. Settings > Devices & services > Add integration >
   Meshtastic Locked Groups. Enter the gateway node number and the
   channel slots (public and emergency can share one).
