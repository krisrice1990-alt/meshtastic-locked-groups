"""Group and member state.  Pure Python: no Home Assistant imports."""

from __future__ import annotations

import base64
import time
from dataclasses import dataclass, field
from typing import Any

from . import protocol

# How many recent uplink counters are remembered per member for replay
# rejection.  Mesh delivery can reorder and duplicate packets, so a plain
# "counter must increase" rule would drop real messages.
REPLAY_WINDOW = 512


def _b64(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def _unb64(text: str) -> bytes:
    return base64.b64decode(text.encode("ascii"))


@dataclass
class Member:
    member_id: int
    name: str
    secret: bytes
    node_id: int | None = None
    # Home Assistant user id this member logs in as from the app, if any.
    # A logged-in user may open only groups where they are a member.
    user_id: str | None = None
    # Role inside this chat/body: "head" runs the body, "deputy" helps
    # run it, "worker" only chats.  Home Assistant admins are above all.
    role: str = "worker"
    revoked: bool = False
    seen_counters: list[int] = field(default_factory=list)
    # Provisioning bundle disclosure: shown once, then only an explicit
    # audited head/admin reissue shows it again.  0 = never shown
    # (members from before this field get one first show on upgrade).
    bundle_shown_at: int = 0
    bundle_shown_by: str = ""
    # Join floor for catch-up history: a member only ever receives
    # history at epoch >= joined_epoch with ts >= joined_at (the
    # same second they joined counts, e.g. the admin-joined notice).
    # 0 = legacy member saved before these fields; Group.from_dict
    # migrates those conservatively to (now, current epoch).
    joined_at: int = 0
    joined_epoch: int = 0

    def check_and_record_counter(self, counter: int) -> bool:
        """Return False for a replayed or ancient counter."""
        if counter in self.seen_counters:
            return False
        if self.seen_counters and counter < max(self.seen_counters) - REPLAY_WINDOW:
            return False
        self.seen_counters.append(counter)
        if len(self.seen_counters) > REPLAY_WINDOW * 2:
            floor = max(self.seen_counters) - REPLAY_WINDOW
            self.seen_counters = [c for c in self.seen_counters if c >= floor]
        return True

    def to_dict(self) -> dict[str, Any]:
        return {
            "member_id": self.member_id,
            "name": self.name,
            "secret": _b64(self.secret),
            "node_id": self.node_id,
            "user_id": self.user_id,
            "role": self.role,
            "revoked": self.revoked,
            "seen_counters": self.seen_counters,
            "bundle_shown_at": self.bundle_shown_at,
            "bundle_shown_by": self.bundle_shown_by,
            "joined_at": self.joined_at,
            "joined_epoch": self.joined_epoch,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> Member:
        return cls(
            member_id=int(data["member_id"]),
            name=str(data["name"]),
            secret=_unb64(data["secret"]),
            node_id=data.get("node_id"),
            user_id=data.get("user_id"),
            role=str(data.get("role", "worker")),
            revoked=bool(data.get("revoked", False)),
            seen_counters=[int(c) for c in data.get("seen_counters", [])],
            bundle_shown_at=int(data.get("bundle_shown_at", 0)),
            bundle_shown_by=str(data.get("bundle_shown_by", "")),
            joined_at=int(data.get("joined_at", 0) or 0),
            joined_epoch=int(data.get("joined_epoch", 0) or 0),
        )


@dataclass
class Group:
    tag: bytes
    name: str
    epoch: int
    group_key: bytes
    # Every epoch key ever used, kept sealed in HA storage so
    # history stays readable across any number of rotations.
    # Old epoch keys are never used for new messages and are never
    # sent to members; a revoked member gets no new epoch key.
    epoch_keys: dict[int, bytes] = field(default_factory=dict)
    # Previous epoch (last rotation), kept in the saved form for
    # downgrade compatibility; epoch_keys is the real store.
    previous_epoch: int | None = None
    previous_group_key: bytes | None = None
    members: dict[int, Member] = field(default_factory=dict)
    # A body can hold several rooms; every room is its
    # own locked Group with its own key, sharing one body_id.  Heads of
    # the body manage every room in it.  kind "private" is a locked
    # one-to-one chat between two public users (a group of two).
    body_id: str = ""
    body_name: str = ""
    kind: str = "group"
    # Assigned private transport slot.  None = the integration's
    # default transport slot (existing groups migrate to that).
    # Several groups may share one slot; another set can be put on another slot.
    channel_slot: int | None = None
    # Approval gate: a body a head sets up starts "pending" — chats
    # and members can be set up, but nothing is live (no relay, no
    # stored locked messages, no bundles) until the top admin
    # approves it and chooses its channel.  "active" = live.
    # "suspended" = admin paused a live body.  Groups saved before
    # this field existed migrate to "active" (already live).
    approval_status: str = "active"
    ended: bool = False
    downlink_counter: int = 0
    created_at: int = field(default_factory=lambda: int(time.time()))

    @property
    def tag_hex(self) -> str:
        return self.tag.hex()

    def next_downlink_counter(self) -> int:
        self.downlink_counter += 1
        return self.downlink_counter

    def key_for_epoch(self, epoch: int) -> bytes | None:
        if epoch == self.epoch:
            return self.group_key
        return self.epoch_keys.get(epoch)

    def add_member(
        self, name: str, node_id: int | None = None, user_id: str | None = None,
        role: str = "worker",
    ) -> Member:
        # Every add path (creator, public accept/invite, restricted
        # add, break-glass, private chat) funnels through here, so
        # the join floor is stamped here, at the group's current
        # epoch.  Callers that rotate before adding (restricted /
        # invite / break-glass) therefore floor at the new epoch.
        member_id = max(self.members, default=0) + 1
        member = Member(member_id=member_id, name=name,
                        secret=protocol.new_key(), node_id=node_id,
                        user_id=user_id, role=role,
                        joined_at=int(time.time()),
                        joined_epoch=self.epoch)
        self.members[member_id] = member
        return member

    def rotate_key(self) -> list[str]:
        """Rotate the group key; return one key-update envelope per member.

        Revoked members get nothing, which is what removes them: after the
        rotation their app holds a dead group key and their member secret
        no longer opens uplinks because the epoch and salt changed.
        """
        self.epoch_keys[self.epoch] = self.group_key
        self.previous_epoch = self.epoch
        self.previous_group_key = self.group_key
        self.epoch += 1
        self.group_key = protocol.new_key()
        self.epoch_keys[self.epoch] = self.group_key
        envelopes = []
        for member in self.members.values():
            if member.revoked:
                continue
            envelopes.append(
                protocol.seal_key_update(
                    member_secret=member.secret, group_tag=self.tag,
                    member_id=member.member_id, epoch=self.epoch,
                    counter=self.next_downlink_counter(),
                    new_group_key=self.group_key,
                )
            )
        return envelopes

    def claim_bundle(self, member: Member, actor: str,
                     reissue: bool = False,
                     server_public_key: bytes | None = None,
                     channel_slot: int = 1,
                     ) -> dict[str, Any] | None:
        """Shown-once bundle disclosure.  First show marks the member;
        a repeat returns None unless reissue=True (callers restrict
        reissue to head/admin and audit it)."""
        if member.bundle_shown_at and not reissue:
            return None
        member.bundle_shown_at = int(time.time())
        member.bundle_shown_by = actor
        return self.provisioning_bundle(
            member, server_public_key=server_public_key,
            channel_slot=channel_slot)

    def provisioning_bundle(
        self, member: Member,
        server_public_key: bytes | None = None,
        channel_slot: int = 1,
    ) -> dict[str, Any]:
        """Everything one member app needs.  Contains secrets: hand it to
        that member only, over a channel you trust (in person / QR).
        The server PUBLIC key is not a secret: the app uses it to
        verify HA signed every relay.  The private key never leaves
        HA storage and is never in a bundle."""
        return {
            "format": "mlg2-provisioning",
            "server_public_key": (
                _b64(server_public_key) if server_public_key else None),
            "group_tag": self.tag_hex,
            "group_name": self.name,
            "epoch": self.epoch,
            "group_key": _b64(self.group_key),
            "member_id": member.member_id,
            "member_name": member.name,
            "member_secret": _b64(member.secret),
            # Slot the app sends this group's uplinks on.  The
            # member's node must have this group's private channel
            # name/key set up in this slot (manual radio setup).
            "channel_slot": int(channel_slot),
        }

    def public_dict(self) -> dict[str, Any]:
        """Group summary with no secrets, safe for admin UI listings."""
        return {
            "group_tag": self.tag_hex,
            "name": self.name,
            "epoch": self.epoch,
            "body_id": self.body_id or self.tag_hex,
            "body_name": self.body_name or self.name,
            "kind": self.kind,
            "channel_slot": self.channel_slot,
            "approval_status": self.approval_status,
            "ended": self.ended,
            "created_at": self.created_at,
            "members": [
                {
                    "member_id": m.member_id,
                    "name": m.name,
                    "node_id": m.node_id,
                    "user_id": m.user_id,
                    "role": m.role,
                    "revoked": m.revoked,
                    "joined_at": m.joined_at,
                    "joined_epoch": m.joined_epoch,
                }
                for m in sorted(self.members.values(), key=lambda m: m.member_id)
            ],
        }

    def to_dict(self) -> dict[str, Any]:
        return {
            "tag": self.tag_hex,
            "name": self.name,
            "epoch": self.epoch,
            "group_key": _b64(self.group_key),
            "epoch_keys": {
                str(epoch): _b64(key)
                for epoch, key in sorted(self.epoch_keys.items())
            },
            "previous_epoch": self.previous_epoch,
            "previous_group_key": (
                _b64(self.previous_group_key) if self.previous_group_key else None
            ),
            "body_id": self.body_id,
            "body_name": self.body_name,
            "kind": self.kind,
            "channel_slot": self.channel_slot,
            "approval_status": self.approval_status,
            "ended": self.ended,
            "downlink_counter": self.downlink_counter,
            "created_at": self.created_at,
            "members": [m.to_dict() for m in self.members.values()],
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> Group:
        group = cls(
            tag=bytes.fromhex(data["tag"]),
            name=str(data["name"]),
            epoch=int(data["epoch"]),
            group_key=_unb64(data["group_key"]),
            previous_epoch=data.get("previous_epoch"),
            previous_group_key=(
                _unb64(data["previous_group_key"])
                if data.get("previous_group_key") else None
            ),
            body_id=str(data.get("body_id", "")),
            body_name=str(data.get("body_name", "")),
            kind=str(data.get("kind", "group")),
            channel_slot=(int(data["channel_slot"])
                          if data.get("channel_slot") is not None
                          else None),
            approval_status=str(data.get("approval_status", "active")),
            ended=bool(data.get("ended", False)),
            downlink_counter=int(data.get("downlink_counter", 0)),
            created_at=int(data.get("created_at", 0)),
        )
        # Epoch keys: new store wins; an old save with only the
        # previous epoch migrates to {previous, current}.
        epoch_keys: dict[int, bytes] = {}
        for epoch_text, key_text in (data.get("epoch_keys") or {}).items():
            try:
                epoch_keys[int(epoch_text)] = _unb64(key_text)
            except (ValueError, TypeError):
                continue
        if group.previous_epoch is not None and group.previous_group_key:
            epoch_keys.setdefault(group.previous_epoch,
                                  group.previous_group_key)
        epoch_keys[group.epoch] = group.group_key
        group.epoch_keys = epoch_keys
        for member_data in data.get("members", []):
            member = Member.from_dict(member_data)
            if not member.joined_at or not member.joined_epoch:
                # Legacy member from before the join floor existed:
                # conservative migration -- no history from before
                # this load, at the current epoch.  Persisted on
                # the next save, so the floor only moves once.
                member.joined_at = int(time.time())
                member.joined_epoch = group.epoch
            group.members[member.member_id] = member
        return group


EMERGENCY_PREFIX = "EMERGENCY: "


def classify_plain(message: str) -> tuple[str, str]:
    """Sort a plain-channel message into ('emergency'|'public', text).

    Public and emergency can share one Meshtastic channel because both
    are public.  Emergency warnings carry a plain prefix so they stay
    readable in the regular Meshtastic app, and the app/integration
    file them in the emergency block.  The prefix alone proves nothing:
    anyone on the channel can type it, so callers must still check the
    sender against the authorized emergency node list for 'verified'.
    """
    if message.upper().startswith(EMERGENCY_PREFIX):
        return "emergency", message[len(EMERGENCY_PREFIX):]
    return "public", message


def create_group(
    name: str, *, body_id: str = "", body_name: str = "", kind: str = "group",
    channel_slot: int | None = None, approval_status: str = "active",
) -> Group:
    group = Group(tag=protocol.new_group_tag(), name=name, epoch=1,
                  group_key=protocol.new_key(), body_name=body_name or name,
                  kind=kind, channel_slot=channel_slot,
                  approval_status=approval_status)
    group.epoch_keys = {group.epoch: group.group_key}
    group.body_id = body_id or group.tag_hex
    return group


def parse_channel_slots(raw: Any) -> list[int]:
    """Parse a comma-separated fallback channel slot list ('2, 3').

    Raises ValueError on anything that is not a slot number 0-7.
    Duplicates are dropped, order kept.
    """
    if isinstance(raw, (list, tuple)):
        values = [int(v) for v in raw]
    else:
        values = []
        for part in str(raw or "").replace(";", ",").split(","):
            part = part.strip()
            if part:
                values.append(int(part, 0))
    slots: list[int] = []
    for value in values:
        if not 0 <= value <= 7:
            raise ValueError(f"channel slot out of range: {value}")
        if value not in slots:
            slots.append(value)
    return slots


def fallback_rebroadcast(kind: str, text: str, name: str,
                         verified: bool) -> tuple[str, str]:
    """(channel_kind, wire_text) for a fallback-slot message.

    Emergency is verified only from an authorized, signed node.  An
    unverified EMERGENCY:-labelled fallback message must not go back
    out as a trusted emergency warning with a spoofable name: it is
    rebroadcast on the plain public channel, labelled unverified,
    with no EMERGENCY: prefix for apps to sort as a warning.
    """
    clean_name = "".join(c for c in str(name or "") if c.isprintable())[:32]
    clean_name = clean_name or "public"
    if kind == "emergency" and verified:
        return "emergency", f"{EMERGENCY_PREFIX}{clean_name}: {text}"
    if kind == "emergency":
        return "public", f"UNVERIFIED emergency claim from {clean_name}: {text}"
    return "public", f"{clean_name}: {text}"


def plain_channel_wire(kind: str, text: str, name: str,
                       verified: bool) -> str:
    """Wire text for relaying plain channel chat on its SAME slot.

    Sender name prefixed plainly (names are spoofable, never proof).
    An unverified emergency claim stays an unverified claim with no
    EMERGENCY: prefix, so no app sorts it as a trusted warning.
    Verified emergency is handled/signed by the caller.
    """
    clean_name = "".join(c for c in str(name or "") if c.isprintable())[:32]
    clean_name = clean_name or "public"
    if kind == "emergency" and not verified:
        return f"UNVERIFIED emergency claim from {clean_name}: {text}"
    return f"{clean_name}: {text}"


def setup_checks(*, gateway_node_id, gateway_seen: bool,
                 public_channel: int, emergency_channel: int,
                 transport_channel: int, fallback_channels,
                 authorized_emergency_nodes,
                 signing_fingerprint: str, counters: dict,
                 transport_channels=None,
                 groups_per_slot=None,
                 plain_channel_relay: bool = True,
                 plain_per_slot=None) -> list[dict]:
    """Plain pass/warn setup list.  No secrets, and radio-side
    facts the integration cannot see are listed as manual checks,
    never faked as passes."""
    checks = []

    def add(name, status, detail):
        checks.append({"name": name, "status": status,
                       "detail": detail})

    if gateway_node_id is None:
        add("Gateway node", "warn",
            "No gateway node id set. Sends go out whichever "
            "gateway hears them; set it so only your gateway sends.")
    elif gateway_seen:
        add("Gateway node", "pass",
            f"Gateway node {gateway_node_id} set and heard in "
            "upstream events.")
    else:
        add("Gateway node", "warn",
            f"Gateway node {gateway_node_id} set but not heard yet. "
            "Check the gateway radio is on and upstream sees it.")
    transports = sorted(set(transport_channels or [transport_channel]))
    slots = {"public": public_channel, "emergency": emergency_channel,
             "transport": transport_channel}
    clash = sorted(set(transports) & {public_channel, emergency_channel})
    if not all(0 <= v <= 7 for v in list(slots.values()) + transports):
        add("Channel slots", "warn",
            f"Slot out of range 0-7: {slots}, transport {transports}.")
    elif clash:
        add("Channel slots", "warn",
            f"Transport slot(s) {clash} clash with public/emergency. "
            "Locked traffic needs its own private slot(s); groups "
            "assigned there will leak onto a public channel name.")
    elif transport_channel not in transports:
        add("Channel slots", "warn",
            f"Default transport slot {transport_channel} is not in "
            f"the allowed transport slots {transports}. Add it in "
            "the integration options.")
    else:
        shared = ("public and emergency share slot "
                  f"{public_channel}" if public_channel == emergency_channel
                  else f"public slot {public_channel}, emergency "
                       f"slot {emergency_channel}")
        per_slot = ""
        if groups_per_slot:
            per_slot = "; groups per slot " + ", ".join(
                f"slot {slot}: {count}" for slot, count in
                sorted(groups_per_slot.items()))
        add("Channel slots", "pass",
            f"{shared}; locked transport slot(s) {transports} "
            f"(default {transport_channel}){per_slot}. Several "
            "groups can share one slot; another set can use "
            "another slot.")
    overlap = sorted(set(fallback_channels) & (
        {public_channel, emergency_channel} | set(transports)))
    if overlap:
        add("Fallback slots", "warn",
            f"Fallback slots {overlap} overlap a main slot.")
    elif fallback_channels:
        add("Fallback slots", "pass",
            f"Spare slots {sorted(fallback_channels)}: plain text "
            "there is filed to that channel and relayed back on "
            "the same slot (slot 7 = eighth channel).")
    else:
        add("Fallback slots", "warn",
            "No fallback slots listed. Plain text on any gateway "
            "slot is still filed/relayed by channel.")
    if authorized_emergency_nodes:
        add("Authorized emergency nodes", "pass",
            f"{len(authorized_emergency_nodes)} node(s) can send "
            "verified emergency warnings by radio.")
    else:
        add("Authorized emergency nodes", "warn",
            "None set. Only HA-signed warnings verify; radio "
            "EMERGENCY: messages stay unverified.")
    plain_counts = ""
    if plain_per_slot:
        plain_counts = "; plain heard per slot " + ", ".join(
            f"slot {slot}: {count}" for slot, count in
            sorted(plain_per_slot.items()))
    add("Plain channel relay",
        "pass" if plain_channel_relay else "warn",
        ("On: plain text from any Meshtastic app is filed by "
         "channel and relayed back on the same slot (sent on "
         "slot 7, shown/relayed on slot 7; public filed public, "
         "not relayed back, mesh already broadcast it). Plain "
         "text on a locked/body channel stays plain channel "
         "chat, never a locked group message."
         if plain_channel_relay else
         "Off: plain channel text is filed by channel but not "
         "relayed back on its slot.")
        + plain_counts
        + f" Plain relays sent: {counters.get('plain_relays', 0)}.")
    add("Mesh relay", "pass",
        "Every locked message relays back over the mesh. App and "
        "integration connect over Meshtastic only; no app login, "
        "no history over a network connection. Starlink/internet "
        "is backup backhaul only for a dropped node segment.")
    if signing_fingerprint:
        add("Server signing key", "pass",
            f"Present, fingerprint {signing_fingerprint}. Apps "
            "verify every relay against it. If this fingerprint "
            "changes, members must be re-provisioned.")
    else:
        add("Server signing key", "warn",
            "Missing. Relays cannot be signed; restart the "
            "integration so it generates one.")
    add("Envelope counters", "pass",
        "failed {failed_envelopes}, replay drops {replay_drops}, "
        "unknown group {unknown_group}, stale epoch {stale_epoch}, "
        "part sets dropped {part_sets_dropped}, wrong-slot arrivals "
        "{wrong_slot_arrivals}, not-live drops {not_live_drops}, expired "
        "{part_sets_expired}.".format(
            **{k: counters.get(k, 0) for k in (
                "failed_envelopes", "replay_drops", "unknown_group",
                "stale_epoch", "part_sets_dropped", "wrong_slot_arrivals",
                "not_live_drops", "part_sets_expired")}))
    add("Radio setup (manual check)", "manual",
        "Cannot be verified from here. On the gateway radio check "
        "by hand: every transport slot "
        f"{transports} has its private channel name/key, public "
        "slot is standard LongFast, node name is generic, "
        "position precision is none on public/emergency, and "
        "upstream Meshtastic entities are admin-only in HA. The "
        "gateway must have a channel loaded in a slot to hear "
        "plain text on it (slot 7 = eighth channel). Every "
        "member node must have its group's channel name/key in "
        "the slot its bundle says; changing a group's slot means "
        "re-provisioning its members and fixing their radios.")
    return checks
