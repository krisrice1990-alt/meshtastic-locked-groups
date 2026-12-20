"""Meshtastic Locked Groups.

A locked department/group messaging layer on top of the upstream
meshtastic/home-assistant integration.  Upstream owns the radio: it hears
channels, fires ``meshtastic_api_text_message`` events, and sends through
``meshtastic.send_text``.  This integration owns the locking: it opens
app-locked uplinks, sorts each message into its group's locked history,
and relays it back out locked to that group only.

Public chat needs no login.  Locked groups are reached through the app,
which logs into this Home Assistant server with a username and password
before it can connect here; a logged-in user may open only the groups
they are a member of.  Provisioning services stay admin-only.  No
entities are created, so group names and messages never appear in
entity states that every Home Assistant user can see.
"""

from __future__ import annotations

import json
import logging
import time
from typing import Any

import voluptuous as vol
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import Event, HomeAssistant, ServiceCall, SupportsResponse
from homeassistant.exceptions import HomeAssistantError, Unauthorized
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.storage import Store

from . import protocol
from .const import (
    CONF_AUTHORIZED_EMERGENCY_NODES,
    CONF_EMERGENCY_CHANNEL,
    CONF_FALLBACK_CHANNELS,
    CONF_GATEWAY_NODE_ID,
    CONF_HISTORY_SIZE,
    CONF_PUBLIC_CHANNEL,
    CONF_TRANSPORT_CHANNEL,
    DEFAULT_EMERGENCY_CHANNEL,
    DEFAULT_FALLBACK_CHANNELS,
    DEFAULT_HISTORY_SIZE,
    DEFAULT_PUBLIC_CHANNEL,
    DEFAULT_TRANSPORT_CHANNEL,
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
)

_LOGGER = logging.getLogger(__name__)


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
        self.groups: dict[bytes, Group] = {}
        self._state_store: Store = Store(hass, STORAGE_VERSION, f"{DOMAIN}.state")
        self._history_stores: dict[str, Store] = {}
        self._history: dict[str, list[dict[str, Any]]] = {}
        self._seen_packet_ids: set[tuple[int, int]] = set()
        self._fallback_rebroadcast_at: dict[Any, float] = {}

    # -- persistence -----------------------------------------------------

    async def async_load(self) -> None:
        state = await self._state_store.async_load() or {}
        for group_data in state.get("groups", []):
            group = Group.from_dict(group_data)
            self.groups[group.tag] = group
        for group in self.groups.values():
            await self._async_load_history(group.tag_hex)
        await self._async_load_history("public")
        await self._async_load_history("emergency")

    async def async_save_state(self) -> None:
        await self._state_store.async_save(
            {"groups": [g.to_dict() for g in self.groups.values()]}
        )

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

    async def async_create_group(self, name: str) -> Group:
        group = create_group(name)
        while group.tag in self.groups:  # 4-byte tag collision guard
            group = create_group(name)
        self.groups[group.tag] = group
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
            if self.member_for_user(g, user_id) is not None
        ]

    # -- sending -----------------------------------------------------------

    async def _async_send_mesh_text(self, text: str, channel: int) -> None:
        data: dict[str, Any] = {"text": text, "channel": str(channel), "ack": False}
        if self.gateway_node_id is not None:
            data["from"] = str(self.gateway_node_id)
        await self.hass.services.async_call(
            *UPSTREAM_SEND_SERVICE, data, blocking=True
        )

    async def async_send_group_text(
        self, group: Group, text: str, sender_member_id: int = 0
    ) -> None:
        envelope = protocol.seal_downlink(
            group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
            counter=group.next_downlink_counter(),
            sender_member_id=sender_member_id,
            timestamp=int(time.time()), text=text,
        )
        await self.async_save_state()
        await self._async_send_mesh_text(envelope, self.transport_channel)
        await self._async_store_group_record(
            group, sender_member_id=sender_member_id, text=text, direction="out"
        )

    async def async_send_plain(self, channel_kind: str, text: str) -> None:
        channel = (
            self.emergency_channel if channel_kind == "emergency"
            else self.public_channel
        )
        # Emergency warnings carry a plain prefix so the app and this
        # integration can sort them into the emergency block even when
        # public and emergency share one channel slot.
        wire_text = text
        if channel_kind == "emergency" and not text.upper().startswith(
            EMERGENCY_PREFIX
        ):
            wire_text = EMERGENCY_PREFIX + text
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
        for envelope in envelopes:
            await self._async_send_mesh_text(envelope, self.transport_channel)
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

    def history(self, key: str) -> list[dict[str, Any]]:
        """Decoded history for one group tag, or 'public' / 'emergency'."""
        records = self._history.get(key, [])
        if key in ("public", "emergency"):
            return list(records)
        group = self.group_by_tag_hex(key)
        decoded = []
        for record in records:
            epoch = int(record.get("epoch", group.epoch))
            if epoch == group.epoch:
                key_bytes = group.group_key
            elif epoch == group.previous_epoch and group.previous_group_key:
                key_bytes = group.previous_group_key
            else:
                continue  # sealed under a key rotated away twice; unreadable
            try:
                plain = protocol.open_history_record(
                    group_key=key_bytes, group_tag=group.tag, epoch=epoch,
                    sealed=record["sealed"],
                )
            except protocol.ProtocolError:
                continue
            decoded.append(json.loads(plain.decode("utf-8")))
        return decoded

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
        packet_id = event.data.get("message_id")
        if isinstance(from_node, int) and isinstance(packet_id, int):
            dedupe_key = (from_node, packet_id)
            if dedupe_key in self._seen_packet_ids:
                return
            self._seen_packet_ids.add(dedupe_key)
            if len(self._seen_packet_ids) > 4096:
                self._seen_packet_ids = set(list(self._seen_packet_ids)[-2048:])

        # A locked envelope is authenticated by its own keys, not by the
        # channel it arrived on, so one sent on the wrong channel by
        # mistake is still picked up and sorted into its group.
        try:
            envelope = protocol.parse(message)
        except protocol.ProtocolError:
            envelope = None
        if envelope is not None:
            await self._async_handle_transport(message, from_node, packet_id)
            return
        if channel == self.transport_channel:
            return  # plain text on the private channel: never filed public
        if channel in (
            self.public_channel, self.emergency_channel
        ) or channel in self.fallback_channels:
            # Public and emergency are both public and may share one
            # slot; the EMERGENCY: prefix sorts them into blocks.  On
            # separate slots the slot decides.  Fallback slots are spare
            # gateway channels (default LongFast first) for a member of
            # the public on the wrong channel by mistake: their message
            # is filed the same way and rebroadcast onto the real public
            # channel so the rest of the network sees it.  Either way an
            # emergency message is verified only from an authorized
            # node, because anyone on a public channel can type the
            # prefix.
            kind, text = classify_plain(message)
            if (
                channel in (self.public_channel, self.emergency_channel)
                and self.public_channel != self.emergency_channel
            ):
                kind = (
                    "emergency" if channel == self.emergency_channel else "public"
                )
            record = {
                "ts": int(time.time()), "from_node": from_node, "text": text,
                "direction": "in", "packet_id": packet_id,
                "source_channel": channel,
            }
            if kind == "emergency":
                # Node numbers alone can be spoofed on the mesh; a
                # verified warning must also carry a valid packet
                # signature from that node.
                record["verified"] = (
                    from_node in self.authorized_emergency_nodes
                    and data.get("xeddsa_signed") is True
                )
            await self._async_append_history(kind, record)
            self._fire_message_event(kind, None, None, packet_id)
            if channel in self.fallback_channels:
                await self._async_rebroadcast_fallback(kind, text, data)

    async def _async_rebroadcast_fallback(
        self, kind: str, text: str, data: dict[str, Any]
    ) -> None:
        """Put a fallback-channel message onto the real public channel."""
        now = time.monotonic()
        last = self._fallback_rebroadcast_at.get(data.get("from"), 0.0)
        if now - last < 10.0:
            return  # one rebroadcast per node per 10s; no amplification
        self._fallback_rebroadcast_at[data.get("from")] = now
        name = str(
            data.get("from_long_name") or data.get("from_short_name")
            or data.get("from_id") or "public"
        )
        name = "".join(c for c in name if c.isprintable())[:32] or "public"
        prefix = EMERGENCY_PREFIX if kind == "emergency" else ""
        wire = f"{prefix}{name}: {text}"
        while len(wire.encode("utf-8")) > protocol.MAX_TEXT_BYTES:
            wire = wire[:-1]
        channel = (
            self.emergency_channel if kind == "emergency" else self.public_channel
        )
        await self._async_send_mesh_text(wire, channel)

    async def _async_handle_transport(
        self, message: str, from_node: Any, packet_id: Any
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
            _LOGGER.debug("Locked message for unknown group tag; dropped")
            return
        member = group.members.get(envelope.member_id)
        if member is None or member.revoked:
            _LOGGER.warning(
                "Locked message from unknown/revoked member %s in group %s; dropped",
                envelope.member_id, group.tag_hex,
            )
            return
        if envelope.epoch != group.epoch:
            _LOGGER.warning(
                "Locked message at stale epoch %s (group at %s); dropped",
                envelope.epoch, group.epoch,
            )
            return
        try:
            text = protocol.open_uplink(
                envelope, group_key=group.group_key, member_secret=member.secret
            )
        except protocol.ProtocolError:
            _LOGGER.warning(
                "Locked message failed authentication for member %s; dropped",
                envelope.member_id,
            )
            return
        if not member.check_and_record_counter(envelope.counter):
            _LOGGER.debug("Replayed locked message counter; dropped")
            return
        await self.async_save_state()
        await self._async_store_group_record(
            group, sender_member_id=member.member_id, text=text,
            direction="in", from_node=from_node if isinstance(from_node, int) else None,
            packet_id=packet_id if isinstance(packet_id, int) else None,
        )
        self._fire_message_event("group", group.tag_hex, member.member_id, packet_id)
        # Relay back out locked to the group.  This downlink is the copy
        # group members read, with Home Assistant's verified sender id.
        await self.async_send_group_text(group, text, sender_member_id=member.member_id)

    def _fire_message_event(
        self, kind: str, group_tag: str | None, member_id: int | None,
        packet_id: Any,
    ) -> None:
        self.hass.bus.async_fire(EVENT_MESSAGE, {
            "kind": kind,
            "group_tag": group_tag,
            "member_id": member_id,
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
        group = await manager.async_create_group(call.data["name"])
        return {"group_tag": group.tag_hex, "name": group.name, "epoch": group.epoch}

    async def add_member_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        if any(not m.revoked for m in group.members.values()):
            # Rotate before adding so the new member's key cannot open
            # anything from before they joined.
            await manager.async_rotate_group(group)
        member = group.add_member(
            call.data["name"], call.data.get("node_id"), call.data.get("user_id")
        )
        await manager.async_save_state()
        # The bundle contains secrets.  It is returned once, to the admin
        # who asked, for handing to that member in person / by QR.
        return group.provisioning_bundle(member)

    async def revoke_member_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        member = group.members.get(call.data["member_id"])
        if member is None:
            raise HomeAssistantError("unknown member_id")
        member.revoked = True
        await manager.async_save_state()
        rotated = 0
        if call.data.get("rotate_key", True):
            rotated = await manager.async_rotate_group(group)
        return {"revoked": member.member_id, "epoch": group.epoch,
                "key_updates_sent": rotated}

    async def rotate_key_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        sent = await manager.async_rotate_group(group)
        return {"epoch": group.epoch, "key_updates_sent": sent}

    async def send_group_service(call: ServiceCall) -> None:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        try:
            await manager.async_send_group_text(group, call.data["text"])
        except protocol.ProtocolError as err:
            raise HomeAssistantError(str(err)) from err

    async def send_plain_service(call: ServiceCall) -> None:
        await _async_require_admin(hass, call)
        await manager.async_send_plain(call.data["channel_kind"], call.data["text"])

    async def list_groups_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        return {"groups": [g.public_dict() for g in manager.groups.values()]}

    services = [
        ("create_group", create_group_service,
         vol.Schema({vol.Required("name"): cv.string}), SupportsResponse.ONLY),
        ("add_member", add_member_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("name"): cv.string,
             vol.Optional("node_id"): vol.Coerce(int),
             vol.Optional("user_id"): cv.string,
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

    from .websocket_api import async_register_websocket_api

    async_register_websocket_api(hass, manager)
    entry.async_on_unload(entry.add_update_listener(_async_reload_entry))
    return True


async def _async_reload_entry(hass: HomeAssistant, entry: ConfigEntry) -> None:
    await hass.config_entries.async_reload(entry.entry_id)


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    hass.data.get(DOMAIN, {}).pop(entry.entry_id, None)
    for service in (
        "create_group", "add_member", "revoke_member", "rotate_group_key",
        "send_group_message", "send_plain_message", "list_groups",
    ):
        hass.services.async_remove(DOMAIN, service)
    return True
