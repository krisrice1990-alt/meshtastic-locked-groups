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
  gateway's own slot.
- Action `meshtastic.send_text`: fields `text`, `from` (gateway node
  number/id), `to`, `channel` (slot number as string or channel
  entity), `ack`, `sent_by`, `reply_id`, `is_reaction`.
- Upstream Mesh Chat history is per channel/node and visible to
  whoever may use the chat; locked groups must not live there. This
  integration keeps its own sealed per-group history and creates no
  entities.

## Gap list status

1. **Unlock app-locked messages in HA, right chat block** — built.
   Uplink envelopes open only with the member credential; sorted by
   group tag into that group's history; relayed locked to the group.
2. **Lock each department's group inside HA** — built for the HA
   surface: no entities, admin-only services/websocket, event carries
   ids only, history sealed per group. Home Assistant admin/backup
   access still reads everything; that is inherent to HA holding keys.
3. **Emergency listen-only for the public** — partial, by physics.
   HA sends warnings only via the admin service and marks incoming
   emergency traffic verified only from authorized node numbers. A
   plain channel key lets its holder transmit; no integration can stop
   that radio-side. Full enforcement needs signed warnings the public
   app verifies (Ed25519; signature eats ~64 of 200 bytes) — later
   step, app + HA together.
4. **Hide locked channels from the public in HA** — built here (no
   entities/panel for non-admins). Upstream's own entities and Mesh
   Chat must be kept admin-only or off, and department nodes not
   selected upstream; that is gateway setup, documented in README.
5. **Prove who sent a locked message** — built. Per-member uplink key;
   impersonation needs that member's secret. Shared/lost device proves
   the credential, not the person, until revoked.
6. **Key handling in HA** — built: create group, add member
   (provisioning bundle), revoke member, rotate key with per-member
   key updates. Offline members miss rotation updates and need a
   re-send or re-provision; app must surface that.
7. **Store each group's history locked apart** — built. One sealed
   store per group tag; public and emergency histories separate.
   Records sealed under the group key/epoch; previous epoch key kept
   so history survives one rotation.
8. **More than 6 locked groups on one gateway** — built. One private
   transport channel carries all groups, and public chat + emergency
   warnings share one public channel (sorted by EMERGENCY: prefix),
   so the gateway uses 2 of 8 slots and the rest stay free.
   The real limit becomes mesh airtime: every group message crosses
   the mesh twice (uplink + relay downlink) — unless presence
   check-ins say every other member is online (see Relay model).
9. **Hide node names and positions from the public** — setup, not
   code. Position precision none on public/emergency, generic node
   names, department nodes unselected upstream. A node broadcasting
   position/name on the public channel is visible to anyone in range;
   no HA integration can undo that.

## Decisions and tradeoffs

- **Relay model**: members read the Home Assistant downlink, not each
  other's uplinks. That is what makes sender proof strong and keeps
  one history of record, at the cost of double airtime and Home
  Assistant/gateway being required for group delivery. Public and
  emergency plain channels keep working without HA.
- **Presence check-in (v0.3.3)**: the app says "I'm here" (no
  location/content) on login/resume and every 2 min while logged
  in; fresh = 5 min on the server clock, memory-only. Locked
  group/private chat relays over the mesh only if a member other
  than the sender is not fresh (stale/absent/radio-only/app-closed
  all relay). All fresh = they read off HA, second crossing
  skipped, history still stored. HA restart = nobody present =
  relay. Presence is private (counts in diagnostics only, never
  in member payloads). Key rotation/provisioning/public/emergency
  always send. `always_relay` config forces relay every time.
- **Text envelopes, not a custom portnum**: upstream send is text-only,
  so locked traffic rides as text on the transport channel. Base85
  keeps the size cost down (114/108 byte messages).
- **Single gateway config**: one entry, one gateway node number,
  public/emergency slot (shared by default) plus transport slot. Multi-gateway (same groups heard/sent through
  several gateways, per-gateway channel maps) is a later step; packet
  dedupe by (sender, packet id) is already in.

## Roles and access (v0.3.0, built, not live-proven)

- Model: a body (club/department) holds rooms; every room is its own
  locked Group with its own key/tag sharing one `body_id`. Head
  authority is scoped to the body, deputy is a reduced head, worker
  is chats only, HA admin is over everything. Role checks run
  server-side in one dispatcher shared by the setup page HTTP action
  endpoint and the websocket `action` command.
- Setup page: integration-served, self-contained HTML, HA login
  token same-origin, no secrets in the page. Public endpoints
  (apply/recover/reset) are rate-limited, bot-checked offline
  (honeypot + HMAC time-trap), and answer generically.
- Applications pending = walled off. Approval creates group + head
  member + HA login linkage; head sets password via one-time token.
- Recovery tokens hashed, single-use, one-hour. Username recovery
  emailed to contact on file only. MFA reset = head confirm +
  admin approve, then HA MFA disable; never by email.
- Private chat = locked group of two (`kind="private"`), exact
  username/email lookup from the account registry, accept/block,
  anti-spam limits, sealed history apart, end = revoke + rotate.
- Audit log persisted with access state, bounded 5000, no message
  content/secrets; admin all, head/deputy own body.
- Diagnostics: counts, epochs, pending queues, failed/replay/
  unknown/stale envelope counters. No message content. Node/radio
  health belongs to the upstream Meshtastic integration, not here.
- Limits: HA username/password creation and reset use the built-in
  auth provider's internal API when present, with the exact limit
  reported otherwise. Email needs a configured notify service.
  Nothing here is live-proven on HA or radios yet.
