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
        )


@dataclass
class Group:
    tag: bytes
    name: str
    epoch: int
    group_key: bytes
    # Previous epoch key, kept only so history sealed under it stays
    # readable after a rotation.  Never used for new messages.
    previous_epoch: int | None = None
    previous_group_key: bytes | None = None
    members: dict[int, Member] = field(default_factory=dict)
    # A body (club/department) can hold several rooms; every room is its
    # own locked Group with its own key, sharing one body_id.  Heads of
    # the body manage every room in it.  kind "private" is a locked
    # one-to-one chat between two public users (a group of two).
    body_id: str = ""
    body_name: str = ""
    kind: str = "group"
    ended: bool = False
    downlink_counter: int = 0
    created_at: int = field(default_factory=lambda: int(time.time()))

    @property
    def tag_hex(self) -> str:
        return self.tag.hex()

    def next_downlink_counter(self) -> int:
        self.downlink_counter += 1
        return self.downlink_counter

    def add_member(
        self, name: str, node_id: int | None = None, user_id: str | None = None,
        role: str = "worker",
    ) -> Member:
        member_id = max(self.members, default=0) + 1
        member = Member(member_id=member_id, name=name,
                        secret=protocol.new_key(), node_id=node_id,
                        user_id=user_id, role=role)
        self.members[member_id] = member
        return member

    def rotate_key(self) -> list[str]:
        """Rotate the group key; return one key-update envelope per member.

        Revoked members get nothing, which is what removes them: after the
        rotation their app holds a dead group key and their member secret
        no longer opens uplinks because the epoch and salt changed.
        """
        self.previous_epoch = self.epoch
        self.previous_group_key = self.group_key
        self.epoch += 1
        self.group_key = protocol.new_key()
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
                     reissue: bool = False) -> dict[str, Any] | None:
        """Shown-once bundle disclosure.  First show marks the member;
        a repeat returns None unless reissue=True (callers restrict
        reissue to head/admin and audit it)."""
        if member.bundle_shown_at and not reissue:
            return None
        member.bundle_shown_at = int(time.time())
        member.bundle_shown_by = actor
        return self.provisioning_bundle(member)

    def provisioning_bundle(self, member: Member) -> dict[str, Any]:
        """Everything one member app needs.  Contains secrets: hand it to
        that member only, over a channel you trust (in person / QR)."""
        return {
            "format": "mlg1-provisioning",
            "group_tag": self.tag_hex,
            "group_name": self.name,
            "epoch": self.epoch,
            "group_key": _b64(self.group_key),
            "member_id": member.member_id,
            "member_name": member.name,
            "member_secret": _b64(member.secret),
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
            "previous_epoch": self.previous_epoch,
            "previous_group_key": (
                _b64(self.previous_group_key) if self.previous_group_key else None
            ),
            "body_id": self.body_id,
            "body_name": self.body_name,
            "kind": self.kind,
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
            ended=bool(data.get("ended", False)),
            downlink_counter=int(data.get("downlink_counter", 0)),
            created_at=int(data.get("created_at", 0)),
        )
        for member_data in data.get("members", []):
            member = Member.from_dict(member_data)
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
    name: str, *, body_id: str = "", body_name: str = "", kind: str = "group"
) -> Group:
    group = Group(tag=protocol.new_group_tag(), name=name, epoch=1,
                  group_key=protocol.new_key(), body_name=body_name or name,
                  kind=kind)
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
