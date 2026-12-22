"""Meshtastic Locked Groups.

A locked group messaging layer on top of the upstream
meshtastic/home-assistant integration.  Upstream owns the radio: it hears
channels, fires ``meshtastic_api_text_message`` events, and sends through
``meshtastic.send_text``.  This integration owns the locking: it opens
app-locked uplinks, sorts each message into its group's locked history,
and relays it back out locked to that group only.

Offline, Meshtastic only: the phone app and this integration connect
to each other over the mesh, never over the internet.  Two
sections: Public Access (everybody makes their own account in the
app and logs in over the mesh) and the locked section (small
label: Private organizations), provisioned offline by bundle.
There is no history reading over a network connection and no
public form.  Members are provisioned offline with a bundle shown
once on the local setup page (Home Assistant login, admin/head) and
pasted into the app.  The sealed history store in HA is the record;
the signed mesh downlink is the only way a member receives a locked
message.  Internet/Starlink is backup backhaul only, for a node
segment that drops off the mesh to reconnect to HA.  No entities are
created, so group names and messages never appear in entity states
that every Home Assistant user can see.
"""

from __future__ import annotations

import asyncio
import base64
import hashlib
import hmac
import json
import logging
import os
import time
from typing import Any

import voluptuous as vol
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import Event, HomeAssistant, ServiceCall, SupportsResponse
from homeassistant.exceptions import HomeAssistantError, Unauthorized
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.storage import Store

from . import access as access_mod
from . import emoji_shortcodes as emoji_mod
from . import protocol
from . import public_access as public_mod
from .const import (
    CONF_AUTHORIZED_EMERGENCY_NODES,
    CONF_EMERGENCY_CHANNEL,
    CONF_FALLBACK_CHANNELS,
    CONF_GATEWAY_NODE_ID,
    CONF_HISTORY_SIZE,
    CONF_PLAIN_CHANNEL_RELAY,
    CONF_PUBLIC_CHANNEL,
    CONF_TRANSPORT_CHANNEL,
    CONF_TRANSPORT_CHANNELS,
    DEFAULT_EMERGENCY_CHANNEL,
    DEFAULT_FALLBACK_CHANNELS,
    DEFAULT_HISTORY_SIZE,
    DEFAULT_PLAIN_CHANNEL_RELAY,
    DEFAULT_PUBLIC_CHANNEL,
    DEFAULT_TRANSPORT_CHANNEL,
    DEFAULT_TRANSPORT_CHANNELS,
    DOMAIN,
    EVENT_MESSAGE,
    STORAGE_VERSION,
    UPSTREAM_SEND_SERVICE,
    UPSTREAM_TEXT_EVENT,
)
from .models import (
    EMERGENCY_PREFIX,
    Group,
    classify_plain,
    create_group,
    parse_channel_slots,
    plain_channel_wire,
    setup_checks,
)

_LOGGER = logging.getLogger(__name__)


# Meshtastic broadcast destination forms. Upstream HA event:
# channel broadcast -> to.node is None; direct message -> to.node
# is the destination node number. Raw broadcast node number/id
# forms are accepted too; anything else set is a DM (fail closed).
_BROADCAST_TO = {4294967295, "^all", "!ffffffff", "4294967295"}


def _is_broadcast_to(to_node: Any) -> bool:
    if to_node is None:
        return True
    if isinstance(to_node, bool) or not isinstance(to_node, (int, str)):
        return False
    return to_node in _BROADCAST_TO


class LockedGroupsManager:
    """Holds groups, keys, and per-group sealed history."""

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry) -> None:
        self.hass = hass
        self.entry = entry
        config = {**entry.data, **entry.options}
        self.gateway_node_id: int | None = config.get(CONF_GATEWAY_NODE_ID)
        self.transport_channel = int(
            config.get(CONF_TRANSPORT_CHANNEL, DEFAULT_TRANSPORT_CHANNEL)
        )
        # Allowed private transport slots groups/bodies may be
        # assigned to.  Default: only the default slot, until the
        # admin adds more in options (and sets those channels up
        # on the gateway/member radios by hand).
        try:
            self.transport_channels = parse_channel_slots(
                config.get(CONF_TRANSPORT_CHANNELS,
                           DEFAULT_TRANSPORT_CHANNELS))
        except ValueError:
            self.transport_channels = [self.transport_channel]
        if self.transport_channel not in self.transport_channels:
            self.transport_channels = sorted(
                {*self.transport_channels, self.transport_channel})
        self.public_channel = int(config.get(CONF_PUBLIC_CHANNEL, DEFAULT_PUBLIC_CHANNEL))
        self.emergency_channel = int(
            config.get(CONF_EMERGENCY_CHANNEL, DEFAULT_EMERGENCY_CHANNEL)
        )
        try:
            self.fallback_channels = set(
                parse_channel_slots(
                    config.get(CONF_FALLBACK_CHANNELS, DEFAULT_FALLBACK_CHANNELS)
                )
            )
        except ValueError:
            self.fallback_channels = set()
        self.authorized_emergency_nodes = {
            int(n) for n in config.get(CONF_AUTHORIZED_EMERGENCY_NODES, [])
        }
        self.history_size = int(config.get(CONF_HISTORY_SIZE, DEFAULT_HISTORY_SIZE))
        # Plain channel relay (default ON): plain text from any
        # Meshtastic app, heard on any gateway slot, is filed to
        # that channel and relayed back on the SAME slot.
        self.plain_channel_relay = bool(config.get(
            CONF_PLAIN_CHANNEL_RELAY, DEFAULT_PLAIN_CHANNEL_RELAY))
        self.groups: dict[bytes, Group] = {}
        self._state_store: Store = Store(hass, STORAGE_VERSION, f"{DOMAIN}.state")
        self._history_stores: dict[str, Store] = {}
        self._history: dict[str, list[dict[str, Any]]] = {}
        self.access = access_mod.AccessState()
        self.public = public_mod.PublicState()
        self._control_parts: dict[str, dict] = {}
        self.counters = {"failed_envelopes": 0, "replay_drops": 0,
                         "unknown_group": 0, "stale_epoch": 0,
                         "plain_fallback_relays": 0, "locked_accepted": 0,
                         "relay_sent": 0, "part_sets_dropped": 0,
                         "part_sets_expired": 0,
                         "signed_emergency_verified": 0, "wrong_slot_arrivals": 0,
                         "not_live_drops": 0, "plain_relays": 0,
                         "plain_dedupe_drops": 0,
                         "plain_rate_drops": 0,
                         "plain_own_drops": 0, "plain_dm_drops": 0,
                         "public_control_drops": 0,
                         "public_blocked_drops": 0}
        # HA signing key: private seed only in HA storage, never in
        # bundles/diagnostics/logs/setup page.  Public key goes in
        # bundles + me payload so apps verify every relay.
        self._signing_private_key: bytes | None = None
        self._signing_public_key: bytes | None = None
        self._x_private_key: bytes | None = None
        self._x_public_key: bytes | None = None
        self._uplink_parts = protocol.PartAssembler()
        self._gateway_seen = False
        self._seen_packet_ids: set[tuple[int, int]] = set()
        self._add_member_lock = asyncio.Lock()
        self._fallback_rebroadcast_at: dict[Any, float] = {}
        self._plain_relay_at: dict[Any, float] = {}
        self._plain_seen: dict[tuple, float] = {}
        self._plain_relayed_wire: dict[tuple, float] = {}

    # -- persistence -----------------------------------------------------

    async def async_load(self) -> None:
        state = await self._state_store.async_load() or {}
        for group_data in state.get("groups", []):
            group = Group.from_dict(group_data)
            self.groups[group.tag] = group
        self.access = access_mod.AccessState.from_dict(state.get("access", {}))
        self.public = public_mod.PublicState.from_dict(state.get("public_access"))
        saved_x = state.get("x25519_private_key")
        if saved_x:
            try:
                self._x_private_key = base64.b64decode(saved_x)
                self._x_public_key = protocol.x25519_public_key(
                    self._x_private_key)
            except Exception:
                self._x_private_key = None
                self._x_public_key = None
        if self._x_private_key is None:
            (self._x_private_key,
             self._x_public_key) = protocol.new_x25519_keypair()
        self.counters.update(state.get("counters", {}))
        self.counters.pop("fallback_rebroadcasts", None)  # renamed plain_fallback_relays
        saved_key = state.get("signing_private_key")
        if saved_key:
            try:
                self._signing_private_key = base64.b64decode(saved_key)
                self._signing_public_key = protocol.signing_public_key(
                    self._signing_private_key)
            except Exception:
                self._signing_private_key = None
                self._signing_public_key = None
        if self._signing_private_key is None:
            # First run / upgrade: generate once, persist, and every
            # member must be (re-)provisioned with the public key.
            self._ensure_signing_key()
            await self.async_save_state()
        for group in self.groups.values():
            await self._async_load_history(group.tag_hex)
        await self._async_load_history("public")
        await self._async_load_history("emergency")
        for slot in range(8):
            await self._async_load_history(f"channel_{slot}")

    async def async_save_state(self) -> None:
        await self._state_store.async_save({
            "groups": [g.to_dict() for g in self.groups.values()],
            "access": self.access.to_dict(),
            "public_access": self.public.to_dict(),
            "x25519_private_key": (
                base64.b64encode(self._x_private_key).decode("ascii")
                if self._x_private_key else None),
            "counters": self.counters,
            "signing_private_key": (
                base64.b64encode(self._signing_private_key).decode("ascii")
                if self._signing_private_key else None),
        })

    def _ensure_signing_key(self) -> bytes:
        if self._signing_private_key is None:
            (self._signing_private_key,
             self._signing_public_key) = protocol.new_signing_keypair()
        return self._signing_private_key

    @property
    def signing_public_key(self) -> bytes:
        self._ensure_signing_key()
        assert self._signing_public_key is not None
        return self._signing_public_key

    def _history_store(self, key: str) -> Store:
        if key not in self._history_stores:
            self._history_stores[key] = Store(
                self.hass, STORAGE_VERSION, f"{DOMAIN}.history.{key}"
            )
        return self._history_stores[key]

    async def _async_load_history(self, key: str) -> None:
        data = await self._history_store(key).async_load() or {}
        self._history[key] = list(data.get("records", []))

    async def _async_append_history(self, key: str, record: dict[str, Any]) -> None:
        records = self._history.setdefault(key, [])
        records.append(record)
        del records[:-self.history_size]
        await self._history_store(key).async_save({"records": records})

    # -- group administration ---------------------------------------------

    def effective_channel_slot(self, group: Group) -> int:
        """Slot this group's locked traffic rides.  Channel is
        assigned per body by the admin; every chat in the body
        carries the body's slot.  None = default transport slot
        (existing groups migrate to that)."""
        return (group.channel_slot if group.channel_slot is not None
                else self.transport_channel)

    # -- approval gate ----------------------------------------------------
    # A body a head sets up is created but NOT live: chats/members
    # can be set up while pending, but no locked message is stored
    # or relayed, no bundle is issued, and no key update is sent
    # until the top admin approves the body and chooses its
    # channel in the same step.  Admin-created bodies are active
    # immediately (the admin is the approver).  Existing bodies
    # from before this gate migrate active.

    def body_groups(self, body_id: str) -> list[Group]:
        return [g for g in self.groups.values()
                if (g.body_id or g.tag_hex) == body_id]

    def is_live(self, group: Group) -> bool:
        return group.approval_status == "active" and not group.ended

    def _require_live(self, group: Group) -> None:
        if group.approval_status == "pending":
            raise HomeAssistantError(
                "waiting for admin approval: this body is not live "
                "yet, so no bundles or messages until the admin "
                "approves it and chooses its channel")
        if group.approval_status == "suspended":
            raise HomeAssistantError(
                "this body is suspended by the admin and is not "
                "live; no bundles or messages until the admin "
                "reactivates it")
        if not self.is_live(group):
            raise HomeAssistantError("this group is not live")

    def pending_bodies(self) -> list[dict]:
        """Admin approval queue: plain facts, no secrets/content."""
        queue = []
        seen = set()
        for group in self.groups.values():
            if group.kind.startswith("public_"):
                continue
            body_id = group.body_id or group.tag_hex
            if body_id in seen or group.approval_status != "pending":
                continue
            seen.add(body_id)
            rooms = self.body_groups(body_id)
            heads = sorted({m.name for g in rooms
                            for m in g.members.values()
                            if m.role == "head" and not m.revoked})
            queue.append({
                "body_id": body_id,
                "body_name": group.body_name or group.name,
                "heads": heads,
                "chats": sum(1 for g in rooms if g.kind == "group"),
                "private_chats": sum(1 for g in rooms
                                     if g.kind == "private"),
                "members": sum(1 for g in rooms
                               for m in g.members.values()
                               if not m.revoked),
                "created_at": min(g.created_at for g in rooms),
                "status": "pending",
                "status_text": "Waiting for admin approval",
            })
        return sorted(queue, key=lambda b: b["created_at"])

    async def async_approve_body(self, actor: str, is_admin: bool,
                                 body_id: str, slot: Any) -> dict:
        """Top admin approves a pending/suspended body AND chooses
        its channel in the same step; only then is it live."""
        if not is_admin:
            raise Unauthorized
        self._require_restricted_body(body_id)
        if slot is None:
            raise HomeAssistantError(
                "choose a channel to approve this body")
        slot = self._validate_channel_slot(slot)
        rooms = self.body_groups(body_id)
        if not rooms:
            raise HomeAssistantError("unknown body")
        if all(g.approval_status == "active" for g in rooms):
            raise HomeAssistantError(
                "this body is already live; use channel assignment "
                "to move it")
        for room in rooms:
            room.approval_status = "active"
            room.channel_slot = slot
        self.audit(actor, "approve_body", target=body_id,
                   body_id=body_id, detail=f"channel {slot}")
        await self.async_save_state()
        return {"body_id": body_id, "status": "active",
                "channel_slot": slot,
                "groups_live": len(rooms),
                "next": "body is live; show each member their "
                        "bundle once and load that channel in "
                        "that slot on their node"}

    async def async_reject_body(self, actor: str, is_admin: bool,
                                body_id: str) -> dict:
        """Top admin rejects a pending body: it and its chats/
        members are deleted.  Audit entry stays, no content."""
        if not is_admin:
            raise Unauthorized
        self._require_restricted_body(body_id)
        rooms = self.body_groups(body_id)
        if not rooms:
            raise HomeAssistantError("unknown body")
        if not any(g.approval_status == "pending" for g in rooms):
            raise HomeAssistantError(
                "only a pending body can be rejected; suspend a "
                "live body instead")
        name = rooms[0].body_name or rooms[0].name
        for room in rooms:
            self.groups.pop(room.tag, None)
            self._history.pop(room.tag_hex, None)
        self.audit(actor, "reject_body", target=body_id,
                   body_id=body_id, detail=name)
        await self.async_save_state()
        return {"body_id": body_id, "rejected": True,
                "groups_deleted": len(rooms)}

    async def async_suspend_body(self, actor: str, is_admin: bool,
                                 body_id: str) -> dict:
        """Top admin pauses a live body: relay, bundles, and key
        updates stop until the admin reactivates it with
        approve_body (choosing its channel again)."""
        if not is_admin:
            raise Unauthorized
        self._require_restricted_body(body_id)
        rooms = self.body_groups(body_id)
        if not rooms:
            raise HomeAssistantError("unknown body")
        if not any(g.approval_status == "active" for g in rooms):
            raise HomeAssistantError("this body is not live")
        for room in rooms:
            room.approval_status = "suspended"
        self.audit(actor, "suspend_body", target=body_id,
                   body_id=body_id)
        await self.async_save_state()
        return {"body_id": body_id, "status": "suspended"}

    def _validate_channel_slot(self, slot: Any) -> int:
        try:
            slot = int(slot)
        except (TypeError, ValueError):
            raise HomeAssistantError("channel slot must be a number 0-7")
        if slot not in self.transport_channels:
            raise HomeAssistantError(
                f"channel slot {slot} is not an allowed transport "
                f"slot {self.transport_channels}; add it in the "
                "integration options and set that channel up on "
                "the gateway/member radios first")
        if slot in (self.public_channel, self.emergency_channel):
            raise HomeAssistantError(
                "channel slot clashes with public/emergency")
        if slot in self.fallback_channels:
            raise HomeAssistantError(
                "channel slot is a public fallback slot; remove it "
                "from fallback channels in the integration options")
        return slot

    async def async_set_transport_channels(
            self, actor: str, is_admin: bool, slots: Any) -> dict:
        """Admin adds/removes allowed transport slots from the
        signed-in setup page — no config file/YAML step.  Radio
        channels still must be set up by hand on gateway/nodes."""
        if not is_admin:
            raise Unauthorized
        try:
            parsed = parse_channel_slots(slots)
        except ValueError:
            raise HomeAssistantError(
                "transport channels must be slot numbers 0-7, "
                "comma-separated")
        if not parsed:
            raise HomeAssistantError("keep at least one transport slot")
        if self.transport_channel not in parsed:
            raise HomeAssistantError(
                f"default transport slot {self.transport_channel} "
                "must stay in the allowed list")
        clash = sorted(set(parsed) & {self.public_channel,
                                      self.emergency_channel})
        if clash:
            raise HomeAssistantError(
                f"transport slot(s) {clash} clash with "
                "public/emergency")
        overlap = sorted(set(parsed) & self.fallback_channels)
        if overlap:
            raise HomeAssistantError(
                f"transport slot(s) {overlap} are public fallback "
                "slots; remove them from fallback in integration "
                "options first")
        in_use = {self.effective_channel_slot(g)
                  for g in self.groups.values() if not g.ended}
        missing = sorted(in_use - set(parsed))
        if missing:
            raise HomeAssistantError(
                f"slot(s) {missing} still have bodies/groups on "
                "them; move those bodies first")
        self.transport_channels = parsed
        # Persist into entry options so it survives restart.
        try:
            self.hass.config_entries.async_update_entry(
                self.entry,
                options={**self.entry.options,
                         CONF_TRANSPORT_CHANNELS: parsed})
        except Exception:
            pass  # runtime list still applies until restart
        self.audit(actor, "set_transport_channels",
                   detail=f"slots {parsed}")
        await self.async_save_state()
        return {"transport_channels": parsed,
                "next": "set each new channel up by hand on the "
                        "gateway and member radios"}

    async def async_set_plain_channel_relay(
            self, actor: str, is_admin: bool, enabled: Any) -> dict:
        """Admin toggle, signed-in setup page. Default ON."""
        if not is_admin:
            raise Unauthorized
        self.plain_channel_relay = bool(enabled)
        try:
            self.hass.config_entries.async_update_entry(
                self.entry,
                options={**self.entry.options,
                         CONF_PLAIN_CHANNEL_RELAY:
                         self.plain_channel_relay})
        except Exception:
            pass
        self.audit(actor, "set_plain_channel_relay",
                   detail=f"enabled {self.plain_channel_relay}")
        await self.async_save_state()
        return {"plain_channel_relay": self.plain_channel_relay}

    async def async_set_body_channel(self, actor: str, is_admin: bool,
                                     body_id: str, slot: Any) -> dict:
        """Admin assigns a whole body to a channel.  Heads manage
        their own body/chats/members but cannot see or change
        another body, and cannot change any channel assignment."""
        if not is_admin:
            raise Unauthorized
        self._require_restricted_body(body_id)
        slot = self._validate_channel_slot(slot)
        rooms = [g for g in self.groups.values()
                 if (g.body_id or g.tag_hex) == body_id
                 and g.kind == "group"]
        if not rooms:
            raise HomeAssistantError("unknown body")
        if any(g.approval_status != "active" for g in rooms):
            raise HomeAssistantError(
                "this body is not live; approve it and choose its "
                "channel in the approval step")
        for room in rooms:
            room.channel_slot = slot
        self.audit(actor, "set_body_channel", target=body_id,
                   body_id=body_id, detail=f"channel {slot}")
        await self.async_save_state()
        return {"body_id": body_id, "channel_slot": slot,
                "groups_moved": len(rooms),
                "next": "members need a fresh bundle showing the "
                        "new channel, and their node must have "
                        "that channel name/key in that slot"}

    async def async_set_group_channel(self, actor: str, is_admin: bool,
                                      group: Group, slot: Any) -> dict:
        """Admin only.  For private chats / standalone groups;
        body chats follow their body's channel (use
        set_body_channel so a body never splits across slots)."""
        if not is_admin:
            raise Unauthorized
        self._require_restricted_group(group)
        if group.kind == "group" and group.body_id and \
                group.body_id != group.tag_hex:
            raise HomeAssistantError(
                "this chat follows its body's channel; assign the "
                "whole body instead")
        self._require_live(group)
        slot = self._validate_channel_slot(slot)
        group.channel_slot = slot
        self.audit(actor, "set_group_channel", target=group.tag_hex,
                   body_id=group.body_id or group.tag_hex,
                   detail=f"channel {slot}")
        await self.async_save_state()
        return {"group_tag": group.tag_hex, "channel_slot": slot}

    async def async_create_group(self, name: str,
                                 channel_slot: Any = None) -> Group:
        slot = (self._validate_channel_slot(channel_slot)
                if channel_slot is not None else None)
        group = create_group(name, channel_slot=slot)
        while group.tag in self.groups:  # 4-byte tag collision guard
            group = create_group(name, channel_slot=slot)
        self.groups[group.tag] = group
        await self.async_save_state()
        return group

    async def async_create_body(self, actor: str, name: str,
                                member_name: str = "",
                                is_admin: bool = False,
                                channel_slot: Any = None) -> Group:
        """A logged-in head sets up their own body: they become its head, locked out from every
        other body, and can set up chats/members — but the body
        is PENDING, not live, until the top admin approves it
        and chooses its channel.  An admin-created body is
        active immediately (the admin is the approver)."""
        if not actor:
            raise Unauthorized
        clean = name.strip() or "Body"
        # Duplicate body names are refused so a second body with the
        # same name cannot impersonate the real one in the
        # approval queue.
        existing = {(g.body_name or g.name).strip().lower()
                    for g in self.groups.values()
                    if g.kind == "group" and not g.ended}
        if clean.lower() in existing:
            raise HomeAssistantError(
                f"a body named {clean!r} already exists; ask the "
                "admin if that is your body")
        if not is_admin:
            pending_mine = {
                (g.body_id or g.tag_hex) for g in self.groups.values()
                if g.approval_status == "pending"
                and self.role_in_body(g.body_id or g.tag_hex,
                                      actor) == "head"}
            if len(pending_mine) >= 3:
                raise HomeAssistantError(
                    "you already have 3 bodies waiting for admin "
                    "approval")
            if channel_slot is not None:
                raise Unauthorized  # only admin chooses channel
        slot = (self._validate_channel_slot(channel_slot)
                if channel_slot is not None else None)
        status = "active" if is_admin else "pending"
        group = create_group(clean, channel_slot=slot,
                             approval_status=status)
        while group.tag in self.groups:
            group = create_group(clean, channel_slot=slot,
                                 approval_status=status)
        self.groups[group.tag] = group
        group.add_member(member_name.strip() or clean or "Head",
                         user_id=actor, role="head")
        self.audit(actor, "create_body", target=group.tag_hex,
                   body_id=group.body_id, detail=status)
        await self.async_save_state()
        return group

    def group_by_tag_hex(self, tag_hex: str) -> Group:
        try:
            group = self.groups.get(bytes.fromhex(tag_hex))
        except ValueError:
            group = None
        if group is None:
            raise HomeAssistantError(f"unknown group tag {tag_hex!r}")
        return group

    def member_for_user(self, group: Group, user_id: str | None):
        if not user_id:
            return None
        for member in group.members.values():
            if member.user_id == user_id and not member.revoked:
                return member
        return None

    def groups_for_user(self, user_id: str | None) -> list[Group]:
        return [
            g for g in self.groups.values()
            if not g.kind.startswith("public_")
            and self.member_for_user(g, user_id) is not None
        ]

    # -- roles / audit ------------------------------------------------------

    def audit(self, actor: str, action: str, *, target: str = "",
              body_id: str = "", source: str = "", detail: str = "") -> None:
        self.access.audit.record(actor=actor or "system", action=action,
                                 target=target, body_id=body_id,
                                 source=source, detail=detail)

    def role_in_body(self, body_id: str, user_id: str | None) -> str | None:
        """Highest role this login holds in the body, or None."""
        if not user_id:
            return None
        best = None
        for group in self.groups.values():
            if group.kind.startswith("public_"):
                continue
            if (group.body_id or group.tag_hex) != body_id or group.ended:
                continue
            member = self.member_for_user(group, user_id)
            if member is None:
                continue
            if member.role == "head":
                return "head"
            if member.role == "deputy":
                best = "deputy"
            elif best is None:
                best = "worker"
        return best

    def bodies_with_role(self, user_id: str | None,
                         roles: tuple[str, ...]) -> set[str]:
        bodies = {(g.body_id or g.tag_hex) for g in self.groups.values()}
        return {b for b in bodies
                if self.role_in_body(b, user_id) in roles}

    def can(self, user_id: str | None, is_admin: bool, action: str,
            group: Group) -> bool:
        if is_admin:
            return True
        role = self.role_in_body(group.body_id or group.tag_hex, user_id)
        return access_mod.role_can(role, action)

    def _require(self, user_id: str | None, is_admin: bool, action: str,
                 group: Group) -> None:
        if not self.can(user_id, is_admin, action, group):
            raise Unauthorized

    @staticmethod
    def _require_restricted_group(group: Group) -> None:
        """Generic locked management must never touch Public Access
        chats.  Their members/keys are account-controlled only; an
        admin inserting themselves would read future messages."""
        if group.kind.startswith("public_"):
            raise Unauthorized

    def _require_restricted_body(self, body_id: str) -> None:
        if any(g.kind.startswith("public_")
               and (g.body_id or g.tag_hex) == body_id
               for g in self.groups.values()):
            raise Unauthorized

    async def async_add_member(self, group: Group, name: str, *,
                               node_id: int | None = None,
                               user_id: str | None = None,
                               role: str = "worker",
                               actor: str = "", is_admin: bool = False):
        self._require_restricted_group(group)
        async with self._add_member_lock:
            return await self._async_add_member_locked(
                group, name, node_id=node_id, user_id=user_id, role=role,
                actor=actor, is_admin=is_admin)

    async def _async_add_member_locked(self, group: Group, name: str, *,
                                       node_id: int | None = None,
                                       user_id: str | None = None,
                                       role: str = "worker",
                                       actor: str = "",
                                       is_admin: bool = False):
        self._require_restricted_group(group)
        if group.approval_status == "suspended" and not is_admin:
            raise HomeAssistantError(
                "this body is suspended by the admin; members "
                "cannot change until it is reactivated")
        actor_role = self.role_in_body(
            group.body_id or group.tag_hex, actor)
        # A deputy must not add their own user_id to a room in their
        # body: that would hand them the bundle and the room history
        # (incl. the previous epoch) they were never a member of.
        # Head/admin self-add stays allowed.
        if (not is_admin and actor_role == "deputy" and user_id
                and user_id == actor):
            raise Unauthorized
        if any(not m.revoked for m in group.members.values()):
            await self.async_rotate_group(group)  # new key sees no past
        # user_id only links a head/deputy to their local HA login
        # for setup-page roles.  Workers need no HA login at all:
        # the bundle is their credential, the mesh is the path.
        member = group.add_member(name, node_id, user_id, role=role)
        await self.async_save_state()
        return member

    async def async_provision_bundle(self, actor: str, is_admin: bool,
                                     group: Group, member_id: int,
                                     reissue: bool = False,
                                     source: str = "") -> dict:
        """Shown-once bundle disclosure, least privilege.

        Admin/head may show any member's bundle once; a repeat needs
        explicit reissue=True and is audited as a reissue.  A deputy
        (or any member) may claim only their OWN bundle, once, and
        cannot reissue.  Nobody gets another member's secret by
        asking twice.
        """
        self._require_restricted_group(group)  # account-only keys
        member = group.members.get(member_id)
        if member is None or member.revoked:
            raise HomeAssistantError("unknown member_id")
        self._require_live(group)  # no bundles before approval
        own = bool(actor) and member.user_id == actor
        manager_role = is_admin or self.role_in_body(
            group.body_id or group.tag_hex, actor) == "head"
        if not manager_role and not own:
            raise Unauthorized
        if reissue and not manager_role:
            raise Unauthorized
        bundle = group.claim_bundle(
            member, actor, reissue=reissue,
            server_public_key=self.signing_public_key,
            channel_slot=self.effective_channel_slot(group))
        if bundle is None:
            raise HomeAssistantError(
                "bundle already shown; a head or admin must reissue it")
        self.audit(actor, "provisioning_reissued" if reissue
                   else "provisioning_shown",
                   target=str(member.member_id),
                   body_id=group.body_id or group.tag_hex, source=source)
        await self.async_save_state()
        return {"provisioning_bundle": bundle}

    async def async_create_room(self, actor: str, is_admin: bool,
                                base: Group, name: str) -> Group:
        self._require_restricted_group(base)
        self._require(actor, is_admin, "create_room", base)
        room = create_group(name, body_id=base.body_id or base.tag_hex,
                            body_name=base.body_name or base.name,
                            channel_slot=base.channel_slot,
                            approval_status=base.approval_status)
        while room.tag in self.groups:
            room = create_group(name, body_id=base.body_id or base.tag_hex,
                                body_name=base.body_name or base.name,
                                channel_slot=base.channel_slot,
                                approval_status=base.approval_status)
        self.groups[room.tag] = room
        # The head who creates a room is head of it too.
        creator = self.member_for_user(base, actor)
        if creator is not None:
            room.add_member(creator.name, creator.node_id, actor, role="head")
        await self.async_save_state()
        self.audit(actor, "create_room", target=room.tag_hex,
                   body_id=room.body_id)
        await self.async_save_state()
        return room

    async def async_remove_member(self, actor: str, is_admin: bool,
                                  group: Group, member_id: int) -> dict:
        self._require_restricted_group(group)
        self._require(actor, is_admin, "remove_member", group)
        if group.approval_status == "suspended" and not is_admin:
            raise HomeAssistantError(
                "this body is suspended by the admin; members "
                "cannot change until it is reactivated")
        member = group.members.get(member_id)
        if member is None:
            raise HomeAssistantError("unknown member_id")
        if not is_admin:
            actor_role = self.role_in_body(
                group.body_id or group.tag_hex, actor)
            # Deputy removes workers only: never a head, never another
            # deputy.  Head removes anyone but the last head.
            if actor_role == "deputy" and member.role != "worker":
                raise Unauthorized
            if member.role == "head":
                heads = [m for m in group.members.values()
                         if m.role == "head" and not m.revoked]
                if len(heads) <= 1:
                    raise HomeAssistantError("cannot remove the last head")
        member.revoked = True
        await self.async_save_state()
        sent = await self.async_rotate_group(group)
        self.audit(actor, "remove_member", target=str(member_id),
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        return {"revoked": member_id, "epoch": group.epoch,
                "key_updates_sent": sent}

    async def async_set_role(self, actor: str, is_admin: bool, group: Group,
                             member_id: int, role: str) -> dict:
        self._require_restricted_group(group)
        self._require(actor, is_admin, "set_role", group)
        if role not in access_mod.ROLES:
            raise HomeAssistantError("unknown role")
        member = group.members.get(member_id)
        if member is None or member.revoked:
            raise HomeAssistantError("unknown member_id")
        if member.role == "head" and role != "head" and not is_admin:
            heads = [m for m in group.members.values()
                     if m.role == "head" and not m.revoked]
            if len(heads) <= 1:
                raise HomeAssistantError("cannot demote the last head")
        member.role = role
        self.audit(actor, "set_role", target=str(member_id),
                   body_id=group.body_id or group.tag_hex, detail=role)
        await self.async_save_state()
        return {"member_id": member_id, "role": role}

    async def async_rename_group(self, actor: str, is_admin: bool,
                                 group: Group, name: str,
                                 source: str = "") -> dict:
        self._require_restricted_group(group)
        self._require(actor, is_admin, "rename", group)
        group.name = str(name or "").strip()[:120] or group.name
        self.audit(actor, "rename", target=group.tag_hex,
                   body_id=group.body_id or group.tag_hex, source=source)
        await self.async_save_state()
        return {"name": group.name}

    async def async_delete_room(self, actor: str, is_admin: bool,
                                group: Group, source: str = "") -> dict:
        self._require_restricted_group(group)
        self._require(actor, is_admin, "delete_room", group)
        for member in group.members.values():
            member.revoked = True
        group.ended = True
        await self.async_save_state()
        await self.async_rotate_group(group)
        self.audit(actor, "delete_room", target=group.tag_hex,
                   body_id=group.body_id or group.tag_hex, source=source)
        await self.async_save_state()
        return {"ended": True}

    async def async_revoke_member(self, actor: str, is_admin: bool,
                                  group: Group, member_id: int,
                                  rotate: bool = True) -> dict:
        """Generic locked revoke (service path)."""
        self._require_restricted_group(group)
        if not is_admin:
            raise Unauthorized
        member = group.members.get(member_id)
        if member is None:
            raise HomeAssistantError("unknown member_id")
        member.revoked = True
        self.audit(actor, "revoke_member", target=str(member_id),
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        rotated = await self.async_rotate_group(group) if rotate else 0
        return {"revoked": member_id, "epoch": group.epoch,
                "key_updates_sent": rotated}

    async def async_rotate_locked_group(
            self, actor: str, is_admin: bool, group: Group) -> int:
        """Generic locked rotate.  Internal Public Access rotation
        uses async_rotate_group directly and is account-driven."""
        self._require_restricted_group(group)
        self._require(actor, is_admin, "rotate", group)
        return await self.async_rotate_group(group)

    async def async_create_private(self, actor: str, is_admin: bool,
                                   name: str,
                                   members: list[dict],
                                   channel_slot: Any = None) -> dict:
        """Admin/head creates a private chat offline.

        No lookup, no request, no internet: the admin/head names
        both people here on the local setup page, then shows each
        member their provisioning bundle once (provision action)
        for pasting into the app.  Mesh is the only message path.
        """
        if not is_admin and not self.bodies_with_role(actor, ("head",)):
            raise Unauthorized
        if len(members) != 2:
            raise HomeAssistantError("private chat needs exactly two members")
        names = [str(m.get("name", "")).strip() for m in members]
        if not all(names):
            raise HomeAssistantError("both private chat members need a name")
        # A head-created private chat hangs off their body so it
        # stays visible to them for bundle provisioning; they are
        # not a member and cannot read it over any surface (there
        # is no history read surface at all).
        head_bodies = sorted(self.bodies_with_role(actor, ("head",)))
        # Prefer a live body; a private chat under a pending body
        # is pending too (same approval gate, no bundles yet).
        live_bodies = [b for b in head_bodies
                       if any(g.approval_status == "active"
                              for g in self.body_groups(b))]
        body_id = ((live_bodies or head_bodies)[0]
                   if head_bodies and not is_admin else "")
        # Private chat channel: explicit admin slot wins; a head's
        # private chat rides their body's channel; else default.
        slot = None
        status = "active"
        base = None
        if body_id:
            base = next((g for g in self.groups.values()
                         if (g.body_id or g.tag_hex) == body_id), None)
            if base is not None:
                status = base.approval_status
        if channel_slot is not None:
            if not is_admin:
                raise Unauthorized
            slot = self._validate_channel_slot(channel_slot)
        elif base is not None:
            slot = base.channel_slot
        group = create_group(name.strip() or "Private chat",
                             body_id=body_id,
                             body_name="Private chat" if body_id else "",
                             kind="private", channel_slot=slot,
                             approval_status=status)
        while group.tag in self.groups:
            group = create_group(name.strip() or "Private chat",
                                 body_id=body_id,
                                 body_name="Private chat" if body_id else "",
                                 kind="private", channel_slot=slot,
                                 approval_status=status)
        self.groups[group.tag] = group
        created = []
        for spec, member_name in zip(members, names):
            member = group.add_member(
                member_name,
                node_id=spec.get("node_id"),
                user_id=str(spec.get("user_id", "")) or None)
            created.append({"member_id": member.member_id,
                            "name": member_name})
        self.audit(actor, "private_chat_created", target=group.tag_hex,
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        return {"group_tag": group.tag_hex, "name": group.name,
                "members": created,
                "next": "show each member their bundle once with the "
                        "provision action; they paste it into the app"}

    async def async_end_private(self, actor: str, is_admin: bool,
                                group_tag: str) -> dict:
        group = self.group_by_tag_hex(group_tag)
        self._require_restricted_group(group)
        if group.kind != "private":
            raise HomeAssistantError("not a private chat")
        if not is_admin and self.member_for_user(group, actor) is None:
            raise Unauthorized
        for member in group.members.values():
            member.revoked = True
        group.ended = True
        await self.async_save_state()
        await self.async_rotate_group(group)
        self.audit(actor, "private_chat_ended", target=group_tag,
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        return {"ended": True}

    # -- views for page / app ---------------------------------------------------

    def me_payload(self, user_id: str | None, is_admin: bool) -> dict:
        groups = []
        if is_admin:
            visible = [g for g in self.groups.values()
                       if not g.kind.startswith("public_")]
        else:
            # Members see their chats; heads/deputies also see every
            # room in their body so they can run it, member or not.
            managed = self.bodies_with_role(user_id, ("head", "deputy"))
            visible = [g for g in self.groups.values()
                       if not g.kind.startswith("public_")
                       and (self.member_for_user(g, user_id) is not None
                            or (g.body_id or g.tag_hex) in managed)]
        for group in visible:
            member = self.member_for_user(group, user_id)
            body_role = self.role_in_body(
                group.body_id or group.tag_hex, user_id)
            groups.append({
                "group_tag": group.tag_hex, "name": group.name,
                "body_id": group.body_id or group.tag_hex,
                "body_name": group.body_name or group.name,
                "kind": group.kind, "epoch": group.epoch,
                "approval_status": group.approval_status,
                "status_text": (
                    "Waiting for admin approval"
                    if group.approval_status == "pending" else
                    "Suspended by admin"
                    if group.approval_status == "suspended" else
                    f"Live on Channel "
                    f"{self.effective_channel_slot(group)}"),
                "channel_slot": self.effective_channel_slot(group),
                "ended": group.ended,
                "my_role": "admin" if is_admin else
                           (body_role or (member.role if member else None)),
                "member_id": member.member_id if member else None,
                "members": group.public_dict()["members"]
                           if (is_admin or body_role
                               in ("head", "deputy")) else [],
            })
        return {"is_admin": is_admin, "groups": groups,
                "public_access": self.public_access_payload(is_admin),
                "pending_bodies": self.pending_bodies()
                if is_admin else [],
                "transport_channels": list(self.transport_channels),
                "plain_channel_relay": self.plain_channel_relay,
                "default_channel_slot": self.transport_channel,
                "server_public_key": base64.b64encode(
                    self.signing_public_key).decode("ascii"),
                "server_key_fingerprint": protocol.key_fingerprint(
                    self.signing_public_key)}

    def diagnostics(self) -> dict:
        """Counts and health only.  No message content, no group names
        beyond what an admin already sees in listings."""
        bodies = {(g.body_id or g.tag_hex) for g in self.groups.values()
                  if g.kind == "group"}
        groups_per_slot: dict[int, int] = {}
        for g in self.groups.values():
            if not g.ended:
                slot = self.effective_channel_slot(g)
                groups_per_slot[slot] = groups_per_slot.get(slot, 0) + 1
        return {
            "transport_channels": list(self.transport_channels),
            "default_channel_slot": self.transport_channel,
            "groups_per_channel_slot": {
                str(slot): count for slot, count in
                sorted(groups_per_slot.items())},
            "relay_per_channel_slot": {
                key.removeprefix("relay_slot_"): value
                for key, value in sorted(self.counters.items())
                if key.startswith("relay_slot_")},
            "plain_channel_relay": self.plain_channel_relay,
            "plain_per_channel_slot": {
                key.removeprefix("plain_slot_"): value
                for key, value in sorted(self.counters.items())
                if key.startswith("plain_slot_")},
            "plain_relay_per_channel_slot": {
                key.removeprefix("plain_relay_slot_"): value
                for key, value in sorted(self.counters.items())
                if key.startswith("plain_relay_slot_")},
            "groups": sum(1 for g in self.groups.values()
                          if g.kind == "group" and not g.ended),
            "bodies": len(bodies),
            "pending_bodies": len(self.pending_bodies()),
            "suspended_bodies": len({
                (g.body_id or g.tag_hex) for g in self.groups.values()
                if g.approval_status == "suspended"}),
            "private_chats": sum(1 for g in self.groups.values()
                                 if g.kind == "private" and not g.ended),
            "public_accounts": len(self.public.accounts),
            "public_private_chats": sum(
                1 for g in self.groups.values()
                if g.kind == "public_private" and not g.ended),
            "public_group_chats": sum(
                1 for g in self.groups.values()
                if g.kind == "public_group" and not g.ended),
            "members": sum(1 for g in self.groups.values()
                           for m in g.members.values() if not m.revoked),
            "heads": sum(1 for g in self.groups.values()
                         for m in g.members.values()
                         if m.role == "head" and not m.revoked),
            "epochs": {g.tag_hex: g.epoch for g in self.groups.values()},
            "signing_key_fingerprint": protocol.key_fingerprint(
                self.signing_public_key),
            "gateway_seen": self._gateway_seen,
            "setup_checks": setup_checks(
                gateway_node_id=self.gateway_node_id,
                gateway_seen=self._gateway_seen,
                public_channel=self.public_channel,
                emergency_channel=self.emergency_channel,
                transport_channel=self.transport_channel,
                transport_channels=self.transport_channels,
                groups_per_slot=groups_per_slot,
                fallback_channels=self.fallback_channels,
                authorized_emergency_nodes=
                self.authorized_emergency_nodes,
                signing_fingerprint=protocol.key_fingerprint(
                    self.signing_public_key),
                counters=self.counters,
                plain_channel_relay=self.plain_channel_relay,
                plain_per_slot={
                    int(key.removeprefix("plain_slot_")): value
                    for key, value in self.counters.items()
                    if key.startswith("plain_slot_")}),
            "counters": dict(self.counters),
            "audit_entries": len(self.access.audit.entries),
        }


    # -- sending -----------------------------------------------------------

    async def _async_send_mesh_text(self, text: str, channel: int) -> None:
        data: dict[str, Any] = {"text": text, "channel": str(channel), "ack": False}
        if self.gateway_node_id is not None:
            data["from"] = str(self.gateway_node_id)
        await self.hass.services.async_call(
            *UPSTREAM_SEND_SERVICE, data, blocking=True
        )

    async def async_send_group_text(
        self, group: Group, text: str, sender_member_id: int = 0,
        store_history: bool = True, message_id: int | None = None,
    ) -> bool:
        """Store locked chat and relay it back over the mesh.

        Relay ALWAYS fires over the mesh: the phone app is
        Meshtastic-network only and internet is never a message
        path, so the double crossing is the design.  History is
        stored once, whole (unless the caller already stored the
        uplink).  Long text splits into signed relay parts.
        Returns True (it went out over the mesh).
        """
        self._require_live(group)  # pending/suspended: not live
        # Wire/history form is the emoji shortcode (:smile:).
        text = emoji_mod.encode(text)
        if len(text.encode("utf-8")) > protocol.max_message_bytes():
            raise protocol.ProtocolError(
                f"message too long: {len(text.encode('utf-8'))} bytes, "
                f"max {protocol.max_message_bytes()} bytes in one "
                "locked message")
        first_counter = group.downlink_counter + 1
        if message_id is None:
            message_id = first_counter
        envelopes = protocol.seal_downlink_parts(
            group_key=group.group_key, group_tag=group.tag,
            epoch=group.epoch, first_counter=first_counter,
            sender_member_id=sender_member_id,
            timestamp=int(time.time()), message_id=message_id,
            text=text,
            signing_private_key=self._ensure_signing_key(),
        )
        group.downlink_counter += len(envelopes)
        await self.async_save_state()
        slot = self.effective_channel_slot(group)
        for envelope in envelopes:
            await self._async_send_mesh_text(envelope, slot)
        self.counters["relay_sent"] += 1
        key = f"relay_slot_{slot}"
        self.counters[key] = self.counters.get(key, 0) + 1
        if store_history:
            await self._async_store_group_record(
                group, sender_member_id=sender_member_id, text=text,
                direction="out",
            )
        return True

    async def async_send_plain(self, channel_kind: str, text: str) -> None:
        channel = (
            self.emergency_channel if channel_kind == "emergency"
            else self.public_channel
        )
        # Emergency warnings carry a plain prefix so the app and this
        # integration can sort them into the emergency block even when
        # public and emergency share one channel slot.
        text = emoji_mod.encode(text)
        wire_text = text
        if channel_kind == "emergency":
            # HA emergency warnings are signed so the app can mark
            # them verified on the mesh.  The signature costs wire
            # bytes: warning text caps at EMERGENCY_MAX_TEXT_BYTES.
            warning = text
            if warning.upper().startswith(EMERGENCY_PREFIX):
                warning = warning[len(EMERGENCY_PREFIX):]
            try:
                wire_text = protocol.sign_emergency_text(
                    warning, self._ensure_signing_key())
            except protocol.ProtocolError as err:
                raise HomeAssistantError(str(err)) from err
        if len(wire_text.encode("utf-8")) > protocol.MAX_TEXT_BYTES:
            raise HomeAssistantError("message over 200 bytes")
        await self._async_send_mesh_text(wire_text, channel)
        await self._async_append_history(channel_kind, {
            "ts": int(time.time()), "from_node": self.gateway_node_id,
            "text": text, "direction": "out", "verified": True,
        })

    async def async_rotate_group(self, group: Group) -> int:
        envelopes = group.rotate_key()
        await self.async_save_state()
        if not self.is_live(group):
            # Pending/suspended/ended: key turns inside HA only,
            # no key update is sent over the mesh.  Pending
            # members have no bundles yet, so nothing breaks;
            # after a suspension member change, re-provision.
            return 0
        slot = self.effective_channel_slot(group)
        for envelope in envelopes:
            await self._async_send_mesh_text(envelope, slot)
        return len(envelopes)

    # -- receiving ---------------------------------------------------------

    async def _async_store_group_record(
        self, group: Group, *, sender_member_id: int, text: str, direction: str,
        from_node: int | None = None, packet_id: int | None = None,
    ) -> None:
        record = {
            "ts": int(time.time()),
            "sender_member_id": sender_member_id,
            "text": text,
            "direction": direction,
            "from_node": from_node,
            "packet_id": packet_id,
        }
        sealed = protocol.seal_history_record(
            group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
            plaintext=json.dumps(record).encode("utf-8"),
        )
        await self._async_append_history(
            group.tag_hex, {"epoch": group.epoch, "sealed": sealed}
        )

    async def async_handle_upstream_event(self, event: Event) -> None:
        data = event.data.get("data") or {}
        message = data.get("message")
        if not isinstance(message, str):
            return
        to = data.get("to") or {}
        channel = to.get("channel")
        from_node = data.get("from")
        gateway = data.get("gateway")
        if self.gateway_node_id is not None and gateway != self.gateway_node_id:
            return
        if gateway is not None or from_node == self.gateway_node_id:
            self._gateway_seen = True
        packet_id = event.data.get("message_id")
        if isinstance(from_node, int) and isinstance(packet_id, int):
            dedupe_key = (from_node, packet_id)
            if dedupe_key in self._seen_packet_ids:
                return
            self._seen_packet_ids.add(dedupe_key)
            if len(self._seen_packet_ids) > 4096:
                self._seen_packet_ids = set(list(self._seen_packet_ids)[-2048:])

        if message.startswith("MPA1:"):
            if from_node != self.gateway_node_id:
                await self.async_handle_public_control(
                    message, from_node, channel)
            return
        # A locked envelope is authenticated by its own keys, not by the
        # channel it arrived on, so one sent on the wrong channel by
        # mistake is still picked up and sorted into its group.
        try:
            envelope = protocol.parse(message)
        except protocol.ProtocolError:
            envelope = None
        if envelope is not None:
            await self._async_handle_transport(
                message, from_node, packet_id, channel)
            return
        # Plain (non-locked) text from any Meshtastic app: file it
        # by the channel it was sent on and relay it back on the
        # SAME slot, so our app shows it in that channel chat.
        # Sent on slot 7 (eighth channel) -> Channel 8 / slot 7.
        # Plain text on a locked/body transport slot is plain
        # channel chat only: never filed into a locked group,
        # never marked locked/verified.
        if isinstance(channel, int) and not isinstance(channel, bool) \
                and 0 <= channel <= 7:
            # Broadcast only. Upstream: channel broadcast has
            # to.node null (absent in some forms); a direct message
            # sets to.node to the destination (gateway or another
            # node) even when a channel slot is also present. A
            # plain DM is private to its recipient: never file it
            # to channel/public history, never rebroadcast it.
            if not _is_broadcast_to(to.get("node")):
                self.counters["plain_dm_drops"] += 1
                return
            await self._async_handle_plain(message, data, channel,
                                           from_node, packet_id)

    async def _async_handle_plain(self, message, data, channel,
                                  from_node, packet_id) -> None:
        # Never relay/file the gateway's own sends (loop safety).
        if (self.gateway_node_id is not None
                and from_node == self.gateway_node_id):
            self.counters["plain_own_drops"] += 1
            return
        now = time.monotonic()
        # Dedupe: same sender+slot+text inside 60s is treated as a
        # mesh duplicate or our own relay coming back around and
        # dropped whole (not filed again) -- so a person repeating
        # the identical text inside 60s sees it filed/relayed once.
        seen_key = (from_node, channel, message)
        wire_key = (channel, message)
        for store in (self._plain_seen, self._plain_relayed_wire):
            for key in [k for k, at in store.items() if now - at > 120]:
                del store[key]
        if (now - self._plain_seen.get(seen_key, -999) < 60
                or now - self._plain_relayed_wire.get(wire_key, -999) < 60):
            self.counters["plain_dedupe_drops"] += 1
            return
        self._plain_seen[seen_key] = now

        is_public_slot = channel in (
            self.public_channel, self.emergency_channel)
        kind, text = classify_plain(message)
        if is_public_slot and self.public_channel != self.emergency_channel:
            kind = ("emergency" if channel == self.emergency_channel
                    else "public")
        # Emergency trust rules unchanged on every slot: HA
        # signature, or authorized node + packet signature.
        verified = False
        signed = False
        if kind == "emergency":
            warning, _sig = protocol.split_emergency_signature(text)
            signed = protocol.verify_emergency_text(
                text, self.signing_public_key)
            if signed:
                self.counters["signed_emergency_verified"] += 1
                text = warning
            verified = signed or (
                from_node in self.authorized_emergency_nodes
                and data.get("xeddsa_signed") is True)
        # History/relay carry the shortcode form; signature was
        # checked on the original text above.
        text = emoji_mod.encode(text)
        if is_public_slot:
            history_key = kind  # "public" / "emergency" blocks
            event_kind = kind
        else:
            history_key = f"channel_{channel}"
            event_kind = "channel"
        record = {
            "ts": int(time.time()), "from_node": from_node,
            "text": text, "direction": "in",
            "packet_id": packet_id, "source_channel": channel,
            "channel_slot": channel, "plain": True,
            "locked": False,
        }
        if kind == "emergency":
            record["verified"] = verified
            record["emergency_claim"] = not verified
        await self._async_append_history(history_key, record)
        self.counters[f"plain_slot_{channel}"] = \
            self.counters.get(f"plain_slot_{channel}", 0) + 1
        self._fire_message_event(event_kind, None, None, packet_id,
                                 channel=channel)
        # Public rule: public/emergency slot plain is NOT relayed
        # back on public. The mesh already broadcast it to
        # everybody on that channel (our app files it public);
        # relaying would duplicate it and risk a loop. Every
        # other slot relays back on its SAME slot so the far
        # side of the gateway sees it in that channel chat.
        if is_public_slot or not self.plain_channel_relay:
            return
        if signed:
            return  # HA's own signed warning; already sent by HA
        # Rate limit: one plain relay per node+slot per 5s.
        rate_key = (from_node, channel)
        if now - self._plain_relay_at.get(rate_key, -999) < 5.0:
            self.counters["plain_rate_drops"] += 1
            return
        self._plain_relay_at[rate_key] = now
        if verified and isinstance(from_node, int):
            name = f"authorized node {from_node}"
            warning = text
            while len(warning.encode("utf-8")) > (
                    protocol.EMERGENCY_MAX_TEXT_BYTES):
                warning = warning[:-1]
            wire = protocol.sign_emergency_text(
                warning, self._ensure_signing_key())
        else:
            name = str(data.get("from_long_name")
                       or data.get("from_short_name")
                       or data.get("from_id") or "public")
            wire = plain_channel_wire(kind, text, name, verified)
            while len(wire.encode("utf-8")) > protocol.MAX_TEXT_BYTES:
                wire = wire[:-1]
        self._plain_relayed_wire[(channel, wire)] = now
        self.counters["plain_relays"] += 1
        rkey = f"plain_relay_slot_{channel}"
        self.counters[rkey] = self.counters.get(rkey, 0) + 1
        if channel in self.fallback_channels:
            self.counters["plain_fallback_relays"] += 1
        await self._async_send_mesh_text(wire, channel)

    async def _async_handle_transport(
        self, message: str, from_node: Any, packet_id: Any,
        arrival_channel: Any = None
    ) -> None:
        try:
            envelope = protocol.parse(message)
        except protocol.ProtocolError:
            _LOGGER.debug("Dropping malformed locked envelope")
            return
        if envelope is None:
            return  # plain text on the transport channel: not ours, ignore
        if envelope.kind is not protocol.EnvelopeKind.UPLINK:
            return  # downlinks and key updates are ours going out; never relay
        group = self.groups.get(envelope.group_tag)
        if group is None:
            self.counters["unknown_group"] += 1
            _LOGGER.debug("Locked message for unknown group tag; dropped")
            return
        if not self.is_live(group):
            # Pending/suspended body: created but not live.  Drop
            # before storing or relaying anything.
            self.counters["not_live_drops"] += 1
            _LOGGER.debug(
                "Locked message for not-live group %s; dropped",
                group.tag_hex)
            return
        # Valid envelope on the wrong slot is still accepted
        # (authenticated by its keys) and relayed back on the
        # group's ASSIGNED slot, never the arrival slot.
        if (isinstance(arrival_channel, int)
                and arrival_channel
                != self.effective_channel_slot(group)):
            self.counters["wrong_slot_arrivals"] += 1
        member = group.members.get(envelope.member_id)
        if member is None or member.revoked:
            _LOGGER.warning(
                "Locked message from unknown/revoked member %s in group %s; dropped",
                envelope.member_id, group.tag_hex,
            )
            return
        if group.kind.startswith("public_") and not (
                member.user_id or "").startswith("admin:"):
            sender_key = public_mod.username_key(member.name)
            sender_account = self.public.accounts.get(sender_key)
            if sender_account is None or sender_account.status != "active":
                self.counters["public_blocked_drops"] += 1
                return
            if group.kind == "public_private":
                others = [m for m in group.members.values()
                          if m.member_id != member.member_id
                          and not m.revoked]
                if any(sender_key in (
                        self.public.accounts.get(
                            public_mod.username_key(o.name)).blocked
                        if self.public.accounts.get(
                            public_mod.username_key(o.name)) else [])
                       for o in others):
                    self.counters["public_blocked_drops"] += 1
                    return
        if envelope.epoch != group.epoch:
            self.counters["stale_epoch"] += 1
            _LOGGER.warning(
                "Locked message at stale epoch %s (group at %s); dropped",
                envelope.epoch, group.epoch,
            )
            return
        try:
            message_id, part_index, part_count, chunk = \
                protocol.open_uplink_part(
                    envelope, group_key=group.group_key,
                    member_secret=member.secret)
        except protocol.ProtocolError:
            self.counters["failed_envelopes"] += 1
            _LOGGER.warning(
                "Locked message failed authentication for member %s; dropped",
                envelope.member_id,
            )
            return
        if not member.check_and_record_counter(envelope.counter):
            self.counters["replay_drops"] += 1
            _LOGGER.debug("Replayed locked message counter; dropped")
            return
        whole = self._uplink_parts.add(
            (group.tag, member.member_id, message_id),
            part_index=part_index, part_count=part_count, chunk=chunk,
            meta=(from_node, packet_id))
        self.counters["part_sets_dropped"] = \
            self._uplink_parts.dropped_sets
        self.counters["part_sets_expired"] = \
            self._uplink_parts.expired_sets
        await self.async_save_state()
        if whole is None:
            return  # waiting for more parts; nothing stored/shown yet
        try:
            text = whole.decode("utf-8")
        except UnicodeDecodeError:
            self.counters["failed_envelopes"] += 1
            return
        text = emoji_mod.encode(text)
        first_from, first_packet = self._uplink_parts.pop_meta() or (
            from_node, packet_id)
        self.counters["locked_accepted"] += 1
        await self._async_store_group_record(
            group, sender_member_id=member.member_id, text=text,
            direction="in",
            from_node=first_from if isinstance(first_from, int) else None,
            packet_id=first_packet
            if isinstance(first_packet, int) else None,
        )
        self._fire_message_event("group", group.tag_hex, member.member_id, packet_id)
        # Relay back out locked + signed to the group.  This
        # downlink is the copy group members read, with Home
        # Assistant's verified sender id and signature.  History
        # already stored once as the incoming record above.
        await self.async_send_group_text(
            group, text, sender_member_id=member.member_id,
            store_history=False, message_id=message_id)

    # -- Public Access ---------------------------------------------------
    # Everybody makes their own account in the app and logs in over
    # the mesh (MPA1 control frames on the transport slot).  Private
    # 1-1 and group chats are locked Groups relayed by the MLG2
    # path; public + emergency channels live under this sign-in in
    # the app.  No admin surface shows message content or passwords.

    def public_access_payload(self, is_admin: bool) -> dict:
        payload = {
            "label": "Public Access",
            "accounts": len(self.public.accounts),
            "private_chats": sum(
                1 for g in self.groups.values()
                if g.kind == "public_private" and not g.ended),
            "group_chats": sum(
                1 for g in self.groups.values()
                if g.kind == "public_group" and not g.ended),
            "public_channel_slot": self.public_channel,
            "emergency_channel_slot": self.emergency_channel,
            "transport_channel_slot": self.transport_channel,
        }
        if is_admin:
            payload["account_list"] = [
                a.public_dict() for a in sorted(
                    self.public.accounts.values(),
                    key=lambda a: a.key)]
            # Chat names/members only, never content: the admin
            # needs a chat to pick for a logged break-glass join.
            payload["chat_list"] = [{
                "group_tag": g.tag_hex, "name": g.name, "kind": g.kind,
                "members": [m.name for m in g.members.values()
                            if not m.revoked],
                "admin_joined": any(
                    (m.user_id or "").startswith("admin:")
                    and not m.revoked for m in g.members.values()),
            } for g in self.groups.values()
                if g.kind.startswith("public_") and not g.ended]
        return payload

    async def async_admin_break_glass_join(
            self, actor: str, is_admin: bool, group: Group,
            reason: str, source: str = "") -> dict:
        """Dedicated, logged admin join of a Public Access chat.

        The ONLY admin path into a public_ chat: silent generic
        add/provision/remove/rotate/rename/delete stay refused.
        Reason is required, audited with chat + time, relayed to
        the members as a system notice, and the key rotates
        BEFORE the admin is added, so the admin bundle opens
        future messages only, never past ones."""
        if not is_admin or not actor:
            raise Unauthorized
        if not group.kind.startswith("public_") or group.ended:
            raise HomeAssistantError("not a Public Access chat")
        clean_reason = " ".join(str(reason or "").split())[:160]
        if not clean_reason:
            raise HomeAssistantError(
                "a reason is required; members will see it")
        if any((m.user_id or "") == f"admin:{actor}" and not m.revoked
               for m in group.members.values()):
            raise HomeAssistantError("admin already joined this chat")
        await self.async_rotate_group(group)  # future messages only
        member = group.add_member(
            "Admin", user_id=f"admin:{actor}", role="worker")
        bundle = group.claim_bundle(
            member, actor, server_public_key=self.signing_public_key,
            channel_slot=self.effective_channel_slot(group))
        bundle["kind"] = group.kind
        bundle["member_names"] = {
            str(m.member_id): m.name
            for m in group.members.values() if not m.revoked}
        self.audit(actor, "admin_break_glass_join",
                   target=group.tag_hex, body_id="public_access",
                   source=source, detail=f"reason: {clean_reason}")
        await self.async_save_state()
        await self.async_send_group_text(
            group,
            f"Admin joined this chat. Reason: {clean_reason}",
            sender_member_id=member.member_id)
        return {"joined": True, "group_tag": group.tag_hex,
                "member_id": member.member_id, "epoch": group.epoch,
                "reason": clean_reason,
                "provisioning_bundle": bundle}

    async def async_admin_break_glass_leave(
            self, actor: str, is_admin: bool, group: Group,
            source: str = "") -> dict:
        """Admin leaves a break-glass join; key rotates again so
        nothing after the leave opens for the admin bundle."""
        if not is_admin or not actor:
            raise Unauthorized
        if not group.kind.startswith("public_"):
            raise HomeAssistantError("not a Public Access chat")
        member = next(
            (m for m in group.members.values()
             if (m.user_id or "") == f"admin:{actor}"
             and not m.revoked), None)
        if member is None:
            raise HomeAssistantError("admin has not joined this chat")
        await self.async_send_group_text(
            group, "Admin left this chat.",
            sender_member_id=member.member_id)
        member.revoked = True
        await self.async_save_state()
        await self.async_rotate_group(group)
        self.audit(actor, "admin_break_glass_leave",
                   target=group.tag_hex, body_id="public_access",
                   source=source)
        await self.async_save_state()
        return {"left": True, "group_tag": group.tag_hex,
                "epoch": group.epoch}

    async def _async_delete_public_account(self, account) -> None:
        """Delete one Public Access account for good: revoke them
        from every public chat and rotate those chats (future
        messages stop opening for their keys), drop their
        requests/invites, and remove them from other people's
        contacts/blocked lists. Shared by admin delete and the
        person's own proof-gated delete in the app."""
        key = account.key
        for group in list(self.groups.values()):
            if not group.kind.startswith("public_"):
                continue
            member = next(
                (m for m in group.members.values()
                 if public_mod.username_key(m.name) == key
                 and not m.revoked), None)
            if member is not None:
                member.revoked = True
                if not any(not m.revoked
                           for m in group.members.values()):
                    group.ended = True
                await self.async_rotate_group(group)
        self.public.requests = [
            r for r in self.public.requests
            if key not in (r.get("from"), r.get("to"))]
        self.public.invites = [
            r for r in self.public.invites
            if key not in (r.get("from"), r.get("to"))]
        for other in self.public.accounts.values():
            if key in other.contacts:
                other.contacts.remove(key)
            if key in other.blocked:
                other.blocked.remove(key)
        del self.public.accounts[key]

    async def async_public_admin_action(
            self, actor: str, is_admin: bool, action: str,
            username: str) -> dict:
        if not is_admin:
            raise Unauthorized
        key = public_mod.username_key(username)
        account = self.public.accounts.get(key)
        if account is None:
            raise HomeAssistantError("unknown username")
        if action == "public_disable":
            account.status = "disabled"
        elif action == "public_enable":
            account.status = "active"
            account.failed_logins = 0
            account.lock_until = 0
            account.failed_recoveries = 0
            account.recovery_lock_until = 0
        elif action == "public_reset_login":
            # Password login stops; the person sets a new password
            # with their recovery code in the app.  No password is
            # ever shown or set here.
            account.status = "reset"
            account.verifier = b""
            account.salt = b""
        elif action == "public_delete":
            await self._async_delete_public_account(account)
        else:
            raise HomeAssistantError(f"unknown action {action!r}")
        self.audit(actor, action, target=key)
        await self.async_save_state()
        return {"username": account.username,
                "status": account.status if action != "public_delete"
                else "deleted"}

    # MPA1 frame: MPA1:<json {v,id,i,n,e,d}> chunked under 200 bytes.
    # e = ephemeral X25519 public key (b85, first frame carries it,
    # repeats are fine); d = b85 chunk of the sealed payload.
    # Hello frames carry "h":1 and a plain JSON payload.
    def _control_frames(self, payload: bytes, eph_public: bytes,
                        hello: bool = False) -> list[str]:
        msg_id = os.urandom(4).hex()
        chunks = [payload[i:i + 72]
                  for i in range(0, len(payload), 72)] or [b""]
        frames = []
        for i, chunk in enumerate(chunks):
            frame = {"v": 1, "id": msg_id, "i": i, "n": len(chunks),
                     "e": base64.b85encode(eph_public).decode()
                     if eph_public else "",
                     "d": base64.b85encode(chunk).decode()}
            if hello:
                frame["h"] = 1
            frames.append("MPA1:" + json.dumps(frame, separators=(",", ":")))
        return frames

    async def async_handle_public_control(
            self, message: str, from_node: Any, channel: Any) -> None:
        try:
            frame = json.loads(message[len("MPA1:"):])
            msg_id = str(frame["id"])[:16]
            index, count = int(frame["i"]), int(frame["n"])
            if not (0 <= index < count <= 32):
                raise ValueError
            chunk = base64.b85decode(str(frame["d"]).encode())
            eph = (base64.b85decode(str(frame["e"]).encode())
                   if frame.get("e") else b"")
        except Exception:
            self.counters["public_control_drops"] += 1
            return
        now = time.monotonic()
        for key in [k for k, v in self._control_parts.items()
                    if now - v["at"] > 600]:
            del self._control_parts[key]
        # Parts are keyed by sender + message id: another node
        # reusing/guessing an id cannot splice into this set.
        parts_key = (str(from_node), msg_id)
        entry = self._control_parts.setdefault(
            parts_key, {"n": count, "parts": {}, "eph": eph,
                        "hello": bool(frame.get("h")), "at": now,
                        "from": from_node})
        if (entry["n"] != count
                or entry["hello"] != bool(frame.get("h"))
                or (eph and entry["eph"] and eph != entry["eph"])
                or (index in entry["parts"]
                    and entry["parts"][index] != chunk)
                or len(self._control_parts) > 64):
            self._control_parts.pop(parts_key, None)
            self.counters["public_control_drops"] += 1
            return
        if eph:
            entry["eph"] = eph
        entry["parts"][index] = chunk
        if len(entry["parts"]) < count:
            return
        payload = b"".join(entry["parts"][i] for i in range(count))
        hello, eph = entry["hello"], entry["eph"]
        del self._control_parts[parts_key]
        slot = channel if isinstance(channel, int) \
            and not isinstance(channel, bool) and 0 <= channel <= 7 \
            else self.transport_channel
        try:
            if hello:
                request = json.loads(payload.decode())
                result = {"op": "hello", "nonce": request.get("nonce", ""),
                          "signing_public_key": base64.b64encode(
                              self.signing_public_key).decode(),
                          "x_public_key": base64.b64encode(
                              self._x_public_key or b"").decode(),
                          "transport_slot": self.transport_channel,
                          "public_slot": self.public_channel,
                          "emergency_slot": self.emergency_channel}
                reply = self._signed_control_reply(result)
                frames = self._control_frames(reply, b"", hello=True)
            else:
                if self._x_private_key is None:
                    raise protocol.ProtocolError("no control key")
                shared = protocol.x25519_shared(self._x_private_key, eph)
                request = json.loads(protocol.open_control(
                    protocol.control_key(shared, b"request"),
                    payload).decode())
                result = await self._async_public_op(request, from_node)
                reply = protocol.seal_control(
                    protocol.control_key(shared, b"reply"),
                    self._signed_control_reply(result))
                frames = self._control_frames(reply, b"")
        except Exception:
            self.counters["public_control_drops"] += 1
            return
        for text in frames:
            await self._async_send_mesh_text(text, slot)

    def _signed_control_reply(self, result: dict) -> bytes:
        body = json.dumps(result, separators=(",", ":"),
                          sort_keys=True).encode()
        sig = protocol.sign(self._ensure_signing_key(),
                            b"mpa1/reply\x00" + body)
        return json.dumps(
            {"result": result,
             "sig": base64.b85encode(sig).decode()},
            separators=(",", ":")).encode()

    def _public_account(self, request: dict, *, proof_op: str | None = None):
        account = self.public.accounts.get(
            public_mod.username_key(request.get("username", "")))
        if account is None or account.status != "active":
            raise HomeAssistantError("log in first")
        if proof_op is not None and not account.check_proof(
                proof_op, str(request.get("nonce", "")),
                str(request.get("proof", ""))):
            raise HomeAssistantError("bad proof")
        return account

    def _public_chats_for(self, account) -> list[Group]:
        return [g for g in self.groups.values()
                if g.kind.startswith("public_") and not g.ended
                and any(public_mod.username_key(m.name) == account.key
                        and not m.revoked
                        for m in g.members.values())]

    def _public_sync(self, account) -> dict:
        chats = []
        for group in self._public_chats_for(account):
            member = next(
                m for m in group.members.values()
                if public_mod.username_key(m.name) == account.key
                and not m.revoked)
            bundle = group.provisioning_bundle(
                member, server_public_key=self.signing_public_key,
                channel_slot=self.effective_channel_slot(group))
            bundle["kind"] = group.kind
            bundle["member_names"] = {
                str(m.member_id): m.name
                for m in group.members.values() if not m.revoked}
            sealed = protocol.seal_with_secret(
                account.account_secret,
                b"bundle/" + group.tag_hex.encode(),
                json.dumps(bundle).encode())
            chats.append({
                "group_tag": group.tag_hex, "name": group.name,
                "kind": group.kind,
                "members": [m.name for m in group.members.values()
                            if not m.revoked],
                "creator": next(
                    (m.name for m in group.members.values()
                     if m.role == "head" and not m.revoked), ""),
                "sealed_bundle": base64.b85encode(sealed).decode()})
        names = {k: a.username for k, a in self.public.accounts.items()}
        return {
            "username": account.username,
            "contacts": [names.get(c, c) for c in account.contacts],
            "blocked": [names.get(c, c) for c in account.blocked],
            "requests_in": [names.get(r["from"], r["from"])
                            for r in self.public.requests
                            if r.get("to") == account.key],
            "requests_out": [names.get(r["to"], r["to"])
                             for r in self.public.requests
                             if r.get("from") == account.key],
            "invites": [{
                "group_tag": r["group_tag"],
                "group_name": (self.groups[bytes.fromhex(
                    r["group_tag"])].name
                    if bytes.fromhex(r["group_tag"]) in self.groups
                    else ""),
                "from": names.get(r["from"], r["from"])}
                for r in self.public.invites
                if r.get("to") == account.key],
            "chats": chats,
            "public_slot": self.public_channel,
            "emergency_slot": self.emergency_channel,
            "transport_slot": self.transport_channel}

    async def _async_public_op(self, request: dict, from_node: Any) -> dict:
        op = str(request.get("op", ""))
        try:
            return await self._async_public_op_inner(op, request, from_node)
        except (HomeAssistantError, Unauthorized) as err:
            return {"op": op, "error": str(err) or "not allowed"}

    async def _async_public_op_inner(
            self, op: str, request: dict, from_node: Any) -> dict:
        now = int(time.time())
        if op == "signup":
            username = str(request.get("username", "")).strip()
            problem = public_mod.valid_username(username)
            if problem:
                raise HomeAssistantError(problem)
            key = public_mod.username_key(username)
            if key in self.public.accounts:
                raise HomeAssistantError("username is taken")
            if len(self.public.accounts) >= public_mod.MAX_ACCOUNTS:
                raise HomeAssistantError("account limit reached")
            recent = [e for e in self.public.signup_log
                      if e.get("node") == from_node
                      and now - int(e.get("at", 0)) < 3600]
            if len(recent) >= public_mod.SIGNUP_PER_NODE_HOUR:
                raise HomeAssistantError(
                    "too many new accounts from this node; wait an hour")
            salt = base64.b64decode(request["salt"])
            verifier = base64.b64decode(request["verifier"])
            secret = base64.b64decode(request["account_secret"])
            if len(salt) < 8 or len(verifier) != 32 or len(secret) != 32:
                raise HomeAssistantError("bad signup")
            account = public_mod.Account(
                username=username, salt=salt, verifier=verifier,
                account_secret=secret,
                recovery_hash=str(request.get("recovery_hash", "")),
                last_login_at=now)
            self.public.accounts[key] = account
            self.public.signup_log.append({"node": from_node, "at": now})
            self.audit(key, "public_signup", target=key)
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        if op == "login_salt":
            account = self.public.accounts.get(
                public_mod.username_key(request.get("username", "")))
            if account is None or account.status == "disabled":
                raise HomeAssistantError("no such account")
            if account.status == "reset":
                raise HomeAssistantError(
                    "login was reset; use your recovery code")
            return {"op": op,
                    "salt": base64.b64encode(account.salt).decode()}
        if op == "login":
            account = self.public.accounts.get(
                public_mod.username_key(request.get("username", "")))
            if account is None or account.status != "active":
                raise HomeAssistantError("wrong username or password")
            if account.lock_until > now:
                raise HomeAssistantError(
                    "too many wrong passwords; wait and try again")
            verifier = base64.b64decode(request.get("verifier", ""))
            if not hmac.compare_digest(verifier, account.verifier):
                account.failed_logins += 1
                if account.failed_logins >= public_mod.LOGIN_FAIL_LIMIT:
                    account.lock_until = now + public_mod.LOGIN_LOCK_SECONDS
                    account.failed_logins = 0
                await self.async_save_state()
                raise HomeAssistantError("wrong username or password")
            account.failed_logins = 0
            account.last_login_at = now
            await self.async_save_state()
            return {"op": op,
                    "account_secret": base64.b64encode(
                        account.account_secret).decode(),
                    **self._public_sync(account)}
        if op == "recover":
            account = self.public.accounts.get(
                public_mod.username_key(request.get("username", "")))
            if account is None or account.status == "disabled":
                raise HomeAssistantError("no such account")
            if account.recovery_lock_until > now:
                raise HomeAssistantError(
                    "too many wrong recovery codes; wait and try again")
            if not account.recovery_hash or not hmac.compare_digest(
                    public_mod.recovery_hash(
                        str(request.get("recovery_code", ""))),
                    account.recovery_hash):
                account.failed_recoveries += 1
                if account.failed_recoveries >= \
                        public_mod.RECOVERY_FAIL_LIMIT:
                    account.recovery_lock_until = (
                        now + public_mod.RECOVERY_LOCK_SECONDS)
                    account.failed_recoveries = 0
                await self.async_save_state()
                raise HomeAssistantError("wrong recovery code")
            salt = base64.b64decode(request["salt"])
            verifier = base64.b64decode(request["verifier"])
            if len(salt) < 8 or len(verifier) != 32:
                raise HomeAssistantError("bad new password")
            account.salt, account.verifier = salt, verifier
            account.status = "active"
            account.failed_logins = 0
            account.lock_until = 0
            account.failed_recoveries = 0
            account.recovery_lock_until = 0
            account.last_login_at = now
            self.audit(account.key, "public_recover", target=account.key)
            await self.async_save_state()
            return {"op": op,
                    "account_secret": base64.b64encode(
                        account.account_secret).decode(),
                    **self._public_sync(account)}

        # Everything below needs the account proof (HMAC of the
        # account secret over op+nonce; nonce is single-use).
        account = self._public_account(request, proof_op=op)
        target_key = public_mod.username_key(request.get("target", ""))
        target = self.public.accounts.get(target_key)

        if op == "sync":
            return {"op": op, **self._public_sync(account)}
        if op == "delete_account":
            # Self-delete, proof-gated above like every authed op:
            # only the account holder's own secret can do this.
            username = account.username
            await self._async_delete_public_account(account)
            self.audit(username.lower(), "public_delete_self",
                       target=username.lower())
            await self.async_save_state()
            return {"op": op, "username": username, "deleted": True}
        if op == "add":
            if target is None or target.status != "active":
                raise HomeAssistantError("no such username")
            if target.key == account.key:
                raise HomeAssistantError("that is your own username")
            if account.key in target.blocked:
                raise HomeAssistantError("request not sent")
            if target.key in account.contacts:
                raise HomeAssistantError("already added")
            if any(r.get("from") == account.key
                   and r.get("to") == target.key
                   for r in self.public.requests):
                raise HomeAssistantError("request already sent")
            if sum(1 for r in self.public.requests
                   if r.get("from") == account.key) \
                    >= public_mod.MAX_PENDING_REQUESTS:
                raise HomeAssistantError("too many pending requests")
            # They already asked you: adding back accepts both ways.
            reverse = [r for r in self.public.requests
                       if r.get("from") == target.key
                       and r.get("to") == account.key]
            if reverse:
                return await self._public_accept(account, target, op)
            self.public.requests.append(
                {"from": account.key, "to": target.key,
                 "created_at": now})
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        if op in ("accept", "decline", "block", "unblock", "report"):
            if target is None:
                raise HomeAssistantError("no such username")
            if op == "accept":
                if not any(r.get("from") == target.key
                           and r.get("to") == account.key
                           for r in self.public.requests):
                    raise HomeAssistantError("no request from them")
                return await self._public_accept(account, target, op)
            if op == "decline":
                self.public.requests = [
                    r for r in self.public.requests
                    if not (r.get("from") == target.key
                            and r.get("to") == account.key)]
            elif op == "block":
                if target.key not in account.blocked:
                    account.blocked.append(target.key)
                self.public.requests = [
                    r for r in self.public.requests
                    if target.key not in (r.get("from"), r.get("to"))
                    or account.key not in (r.get("from"), r.get("to"))]
                self.public.invites = [
                    r for r in self.public.invites
                    if not (r.get("from") == target.key
                            and r.get("to") == account.key)]
            elif op == "unblock":
                if target.key in account.blocked:
                    account.blocked.remove(target.key)
            elif op == "report":
                account.report_log = [
                    t for t in account.report_log if now - t < 3600]
                if len(account.report_log) >= \
                        public_mod.REPORTS_PER_HOUR:
                    raise HomeAssistantError(
                        "too many reports; wait and try again")
                account.report_log.append(now)
                target.reports += 1
                self.audit(account.key, "public_report",
                           target=target.key)
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        if op == "create_group":
            name = str(request.get("name", "")).strip()[:60]
            if not name:
                raise HomeAssistantError("group needs a name")
            created = sum(
                1 for g in self.groups.values()
                if g.kind == "public_group" and not g.ended
                and any(public_mod.username_key(m.name) == account.key
                        and m.role == "head" and not m.revoked
                        for m in g.members.values()))
            if created >= public_mod.MAX_GROUPS_CREATED:
                raise HomeAssistantError("group limit reached")
            group = create_group(
                name, body_id="public_access", body_name="Public Access",
                kind="public_group",
                channel_slot=self.transport_channel)
            while group.tag in self.groups:
                group = create_group(
                    name, body_id="public_access",
                    body_name="Public Access", kind="public_group",
                    channel_slot=self.transport_channel)
            self.groups[group.tag] = group
            group.add_member(account.username,
                             user_id=f"public:{account.key}", role="head")
            for invitee in list(request.get("invite") or [])[:50]:
                await self._public_invite(account, group, str(invitee))
            self.audit(account.key, "public_create_group",
                       target=group.tag_hex)
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        if op == "invite":
            group = self._public_group(request, account, creator_only=True)
            await self._public_invite(
                account, group, str(request.get("target", "")))
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        if op in ("accept_invite", "decline_invite"):
            tag = str(request.get("group_tag", ""))
            invite = next(
                (r for r in self.public.invites
                 if r.get("group_tag") == tag
                 and r.get("to") == account.key), None)
            if invite is None:
                raise HomeAssistantError("no invite for that group")
            self.public.invites.remove(invite)
            if op == "accept_invite":
                group = self.groups.get(bytes.fromhex(tag))
                if group is None or group.ended:
                    raise HomeAssistantError("group is gone")
                members = [m for m in group.members.values()
                           if not m.revoked]
                if len(members) >= public_mod.MAX_GROUP_MEMBERS:
                    raise HomeAssistantError("group is full")
                if not any(public_mod.username_key(m.name) == account.key
                           for m in members):
                    if members:
                        await self.async_rotate_group(group)
                    group.add_member(
                        account.username,
                        user_id=f"public:{account.key}")
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        if op in ("remove_member", "leave"):
            group = self._public_group(
                request, account,
                creator_only=(op == "remove_member"))
            victim_key = target_key if op == "remove_member" \
                else account.key
            victim = next(
                (m for m in group.members.values()
                 if public_mod.username_key(m.name) == victim_key
                 and not m.revoked), None)
            if victim is None:
                raise HomeAssistantError("not a member")
            if op == "remove_member" and victim_key == account.key:
                raise HomeAssistantError("use leave for yourself")
            victim.revoked = True
            remaining = [m for m in group.members.values()
                         if not m.revoked]
            if not remaining:
                group.ended = True
            elif victim.role == "head":
                remaining[0].role = "head"
            await self.async_rotate_group(group)
            self.audit(account.key, f"public_{op}",
                       target=group.tag_hex)
            await self.async_save_state()
            return {"op": op, **self._public_sync(account)}
        raise HomeAssistantError(f"unknown op {op!r}")

    def _public_group(self, request: dict, account,
                      creator_only: bool = False) -> Group:
        try:
            group = self.groups.get(
                bytes.fromhex(str(request.get("group_tag", ""))))
        except ValueError:
            group = None
        if group is None or group.kind != "public_group" or group.ended:
            raise HomeAssistantError("unknown group")
        member = next(
            (m for m in group.members.values()
             if public_mod.username_key(m.name) == account.key
             and not m.revoked), None)
        if member is None or (creator_only and member.role != "head"):
            raise Unauthorized
        return group

    async def _public_invite(self, account, group: Group,
                             username: str) -> None:
        target = self.public.accounts.get(
            public_mod.username_key(username))
        if target is None or target.status != "active":
            raise HomeAssistantError(f"no such username: {username}")
        if account.key in target.blocked:
            raise HomeAssistantError("invite not sent")
        if any(public_mod.username_key(m.name) == target.key
               and not m.revoked for m in group.members.values()):
            return
        if any(r.get("group_tag") == group.tag_hex
               and r.get("to") == target.key
               for r in self.public.invites):
            return
        if sum(1 for r in self.public.invites
               if r.get("to") == target.key) \
                >= public_mod.MAX_PENDING_REQUESTS:
            raise HomeAssistantError("their invite list is full")
        self.public.invites.append(
            {"group_tag": group.tag_hex, "from": account.key,
             "to": target.key, "created_at": int(time.time())})

    async def _public_accept(self, account, target, op: str) -> dict:
        self.public.requests = [
            r for r in self.public.requests
            if {r.get("from"), r.get("to")} != {account.key, target.key}]
        for a, b in ((account, target), (target, account)):
            if b.key not in a.contacts:
                if len(a.contacts) >= public_mod.MAX_CONTACTS:
                    raise HomeAssistantError("contact limit reached")
                a.contacts.append(b.key)
        existing = next(
            (g for g in self.groups.values()
             if g.kind == "public_private" and not g.ended
             and {public_mod.username_key(m.name)
                  for m in g.members.values() if not m.revoked}
             == {account.key, target.key}), None)
        if existing is None:
            group = create_group(
                "Private chat", body_id="public_access",
                body_name="Public Access", kind="public_private",
                channel_slot=self.transport_channel)
            while group.tag in self.groups:
                group = create_group(
                    "Private chat", body_id="public_access",
                    body_name="Public Access", kind="public_private",
                    channel_slot=self.transport_channel)
            self.groups[group.tag] = group
            group.add_member(account.username,
                             user_id=f"public:{account.key}")
            group.add_member(target.username,
                             user_id=f"public:{target.key}")
        self.audit(account.key, "public_accept", target=target.key)
        await self.async_save_state()
        return {"op": op, **self._public_sync(account)}

    def _fire_message_event(
        self, kind: str, group_tag: str | None, member_id: int | None,
        packet_id: Any, channel: int | None = None,
    ) -> None:
        self.hass.bus.async_fire(EVENT_MESSAGE, {
            "kind": kind,
            "group_tag": group_tag,
            "member_id": member_id,
            "channel": channel,
            "packet_id": packet_id if isinstance(packet_id, int) else None,
        })


async def _async_require_admin(hass: HomeAssistant, call: ServiceCall) -> None:
    """Locked-group services are admin or system (automation) only."""
    user_id = call.context.user_id
    if user_id is None:
        return  # internal/automation call
    user = await hass.auth.async_get_user(user_id)
    if user is None or not user.is_admin:
        raise Unauthorized


def _register_services(hass: HomeAssistant, manager: LockedGroupsManager) -> None:
    async def create_group_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = await manager.async_create_group(
            call.data["name"],
            channel_slot=call.data.get("channel_slot"))
        manager.audit(call.context.user_id or "system", "create_group",
                      target=group.tag_hex, body_id=group.body_id)
        await manager.async_save_state()
        return {"group_tag": group.tag_hex, "name": group.name,
                "epoch": group.epoch,
                "channel_slot": manager.effective_channel_slot(group)}

    async def add_member_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        manager._require_restricted_group(group)
        manager._require_live(group)  # no bundles before approval
        member = await manager.async_add_member(
            group, call.data["name"], node_id=call.data.get("node_id"),
            user_id=call.data.get("user_id"),
            role=call.data.get("role", "worker"),
            actor=call.context.user_id or "system", is_admin=True)
        # The bundle contains secrets.  Shown once, to the admin who
        # asked, for handing to that member in person / by QR.
        bundle = group.claim_bundle(
            member, call.context.user_id or "system",
            server_public_key=manager.signing_public_key,
            channel_slot=manager.effective_channel_slot(group))
        manager.audit(call.context.user_id or "system", "add_member",
                      target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex)
        manager.audit(call.context.user_id or "system",
                      "provisioning_shown", target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex)
        # Save AFTER the claim so shown-once survives a restart.
        await manager.async_save_state()
        return bundle

    async def revoke_member_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        return await manager.async_revoke_member(
            call.context.user_id or "system", True, group,
            call.data["member_id"],
            rotate=bool(call.data.get("rotate_key", True)))

    async def rotate_key_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        sent = await manager.async_rotate_locked_group(
            call.context.user_id or "system", True, group)
        manager.audit(call.context.user_id or "system", "rotate",
                      target=group.tag_hex,
                      body_id=group.body_id or group.tag_hex)
        await manager.async_save_state()
        return {"epoch": group.epoch, "key_updates_sent": sent}

    async def send_group_service(call: ServiceCall) -> None:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        manager._require_restricted_group(group)
        try:
            await manager.async_send_group_text(group, call.data["text"])
        except protocol.ProtocolError as err:
            raise HomeAssistantError(str(err)) from err

    async def send_plain_service(call: ServiceCall) -> None:
        await _async_require_admin(hass, call)
        await manager.async_send_plain(call.data["channel_kind"], call.data["text"])

    async def set_body_channel_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        return await manager.async_set_body_channel(
            call.context.user_id or "system", True,
            call.data["body_id"], call.data["channel_slot"])

    async def set_group_channel_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        return await manager.async_set_group_channel(
            call.context.user_id or "system", True, group,
            call.data["channel_slot"])

    async def approve_body_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        return await manager.async_approve_body(
            call.context.user_id or "system", True,
            call.data["body_id"], call.data["channel_slot"])

    async def reject_body_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        return await manager.async_reject_body(
            call.context.user_id or "system", True, call.data["body_id"])

    async def suspend_body_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        return await manager.async_suspend_body(
            call.context.user_id or "system", True, call.data["body_id"])

    async def break_glass_join_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        return await manager.async_admin_break_glass_join(
            call.context.user_id or "system", True, group,
            call.data["reason"])

    async def break_glass_leave_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        return await manager.async_admin_break_glass_leave(
            call.context.user_id or "system", True, group)

    async def list_groups_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        groups = []
        for g in manager.groups.values():
            if g.kind.startswith("public_"):
                continue
            entry = g.public_dict()
            entry["channel_slot"] = manager.effective_channel_slot(g)
            groups.append(entry)
        return {"groups": groups}

    services = [
        ("create_group", create_group_service,
         vol.Schema({vol.Required("name"): cv.string,
                     vol.Optional("channel_slot"): vol.Coerce(int)}),
         SupportsResponse.ONLY),
        ("set_body_channel", set_body_channel_service,
         vol.Schema({vol.Required("body_id"): cv.string,
                     vol.Required("channel_slot"): vol.Coerce(int)}),
         SupportsResponse.ONLY),
        ("set_group_channel", set_group_channel_service,
         vol.Schema({vol.Required("group_tag"): cv.string,
                     vol.Required("channel_slot"): vol.Coerce(int)}),
         SupportsResponse.ONLY),
        ("add_member", add_member_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("name"): cv.string,
             vol.Optional("node_id"): vol.Coerce(int),
             vol.Optional("user_id"): cv.string,
             vol.Optional("role", default="worker"):
                 vol.In(["head", "deputy", "worker"]),
         }), SupportsResponse.ONLY),
        ("revoke_member", revoke_member_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("member_id"): vol.Coerce(int),
             vol.Optional("rotate_key", default=True): cv.boolean,
         }), SupportsResponse.ONLY),
        ("rotate_group_key", rotate_key_service,
         vol.Schema({vol.Required("group_tag"): cv.string}), SupportsResponse.ONLY),
        ("send_group_message", send_group_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("text"): cv.string,
         }), SupportsResponse.NONE),
        ("send_plain_message", send_plain_service,
         vol.Schema({
             vol.Required("channel_kind"): vol.In(["public", "emergency"]),
             vol.Required("text"): cv.string,
         }), SupportsResponse.NONE),
        ("list_groups", list_groups_service, vol.Schema({}), SupportsResponse.ONLY),
        ("approve_body", approve_body_service,
         vol.Schema({vol.Required("body_id"): cv.string,
                     vol.Required("channel_slot"): vol.Coerce(int)}),
         SupportsResponse.ONLY),
        ("reject_body", reject_body_service,
         vol.Schema({vol.Required("body_id"): cv.string}),
         SupportsResponse.ONLY),
        ("admin_break_glass_join", break_glass_join_service,
         vol.Schema({vol.Required("group_tag"): cv.string,
                     vol.Required("reason"): cv.string}),
         SupportsResponse.ONLY),
        ("admin_break_glass_leave", break_glass_leave_service,
         vol.Schema({vol.Required("group_tag"): cv.string}),
         SupportsResponse.ONLY),
        ("suspend_body", suspend_body_service,
         vol.Schema({vol.Required("body_id"): cv.string}),
         SupportsResponse.ONLY),
    ]
    for name, handler, schema, supports in services:
        hass.services.async_register(
            DOMAIN, name, handler, schema=schema, supports_response=supports
        )


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    manager = LockedGroupsManager(hass, entry)
    await manager.async_load()
    hass.data.setdefault(DOMAIN, {})[entry.entry_id] = manager

    async def _on_event(event: Event) -> None:
        await manager.async_handle_upstream_event(event)

    entry.async_on_unload(
        hass.bus.async_listen(UPSTREAM_TEXT_EVENT, _on_event)
    )
    _register_services(hass, manager)

    # No websocket API: the app never connects to HA.  Local setup
    # page HTTP (HA login) is the only management surface.
    from .http_views import async_register_http_views

    async_register_http_views(hass, manager)
    entry.async_on_unload(entry.add_update_listener(_async_reload_entry))
    return True


async def _async_reload_entry(hass: HomeAssistant, entry: ConfigEntry) -> None:
    await hass.config_entries.async_reload(entry.entry_id)


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    hass.data.get(DOMAIN, {}).pop(entry.entry_id, None)
    for service in (
        "create_group", "add_member", "revoke_member", "rotate_group_key",
        "send_group_message", "send_plain_message", "list_groups",
        "set_body_channel", "set_group_channel",
        "approve_body", "reject_body", "suspend_body",
    ):
        hass.services.async_remove(DOMAIN, service)
    return True
