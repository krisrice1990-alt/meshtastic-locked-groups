"""Approval gate: pending until admin approves + chooses channel."""
import asyncio
import sys
import types
from pathlib import Path
from types import SimpleNamespace

_root = Path(__file__).parents[1]
_pkg_dir = _root / "custom_components" / "meshtastic_locked_groups"
# Real package __init__ is loaded below, after HA stubs.

# Minimal HA stubs so the manager/dispatch import offline.
_vol = types.ModuleType("voluptuous")
_vol.Schema = lambda x: x
_vol.Required = lambda x, **k: x
_vol.Optional = lambda x, **k: x
_vol.In = lambda x: x
_vol.Coerce = lambda x: x
sys.modules.setdefault("voluptuous", _vol)
_ha = types.ModuleType("homeassistant")
sys.modules.setdefault("homeassistant", _ha)
for _name in ("config_entries", "core", "exceptions", "helpers",
              "helpers.config_validation", "helpers.storage"):
    sys.modules.setdefault(f"homeassistant.{_name}",
                           types.ModuleType(f"homeassistant.{_name}"))
sys.modules["homeassistant.config_entries"].ConfigEntry = object
_core = sys.modules["homeassistant.core"]
_core.Event = object
_core.HomeAssistant = object
_core.ServiceCall = object
_core.SupportsResponse = SimpleNamespace(ONLY="only", NONE="none")
_exc = sys.modules["homeassistant.exceptions"]


class _HAError(Exception):
    pass


class _Unauthorized(Exception):
    pass


_exc.HomeAssistantError = _HAError
_exc.Unauthorized = _Unauthorized
_cv = sys.modules["homeassistant.helpers.config_validation"]
_cv.string = str
_cv.boolean = bool


class _Store:
    def __init__(self, *a):
        self.data = {}

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.data = data


sys.modules["homeassistant.helpers.storage"].Store = _Store

import importlib.util  # noqa: E402

_spec = importlib.util.spec_from_file_location(
    "meshtastic_locked_groups", _pkg_dir / "__init__.py",
    submodule_search_locations=[str(_pkg_dir)])
_pkg = importlib.util.module_from_spec(_spec)
sys.modules["meshtastic_locked_groups"] = _pkg
_spec.loader.exec_module(_pkg)
LockedGroupsManager = _pkg.LockedGroupsManager
from meshtastic_locked_groups import dispatch, protocol  # noqa: E402
from meshtastic_locked_groups.models import (  # noqa: E402
    Group, create_group, setup_checks)


class _Services:
    def __init__(self):
        self.calls = []

    async def async_call(self, domain, service, data, blocking=False):
        self.calls.append((domain, service, dict(data)))


def _manager():
    hass = SimpleNamespace(
        services=_Services(),
        bus=SimpleNamespace(async_fire=lambda *a: None))
    entry = SimpleNamespace(
        data={"transport_channel": 1, "transport_channels": [1, 2],
              "public_channel": 0, "emergency_channel": 0,
              "fallback_channels": [3, 4, 5, 6, 7]},
        options={})
    return LockedGroupsManager(hass, entry)


def _run(coro):
    return asyncio.get_event_loop_policy().new_event_loop().run_until_complete(coro)


def test_body_channel_admin_only_heads_locked_to_own_body():
    async def go():
        m = _manager()


def _uplink(group, member, text="hello", counter=1, message_id=1):
    return protocol.seal_uplink_parts(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id,
        epoch=group.epoch, first_counter=counter,
        message_id=message_id, text=text)[0]


def _event(message, channel=1, packet_id=42):
    return SimpleNamespace(data={
        "message_id": packet_id,
        "data": {"message": message, "from": 999,
                 "to": {"channel": channel}, "gateway": None}})


def test_pending_setup_allowed_but_nothing_live():
    async def go():
        m = _manager()
        fire = await m.async_create_body(
            "u-fire", "Fire Department", "Fay")
        assert fire.approval_status == "pending"
        # Head can set up chats/members while pending.
        room = await m.async_create_room(
            "u-fire", False, fire, "Fire chat 2")
        assert room.approval_status == "pending"
        worker = await m.async_add_member(
            fire, "Walt", actor="u-fire")
        # Add-member rotation sent nothing over the mesh.
        assert m.hass.services.calls == []
        # No bundle for anyone, head included.
        for actor, admin in (("u-fire", False), ("u-admin", True)):
            try:
                await m.async_provision_bundle(
                    actor, admin, fire, worker.member_id)
            except _HAError as err:
                assert "waiting for admin approval" in str(err)
            else:
                raise AssertionError("pending bundle issued")
        # Dispatch add_member: member added, bundle withheld plain.
        out = await dispatch.async_dispatch(
            m, "u-fire", False, "add_member",
            {"group_tag": fire.tag_hex, "name": "Wanda"})
        assert out["provisioning_bundle"] is None
        assert "waiting for admin approval" in out["limit"]
        # Rotation sends no key updates while pending.
        assert await m.async_rotate_group(fire) == 0
        assert m.hass.services.calls == []
        # Send refused; uplink dropped, not stored, not relayed.
        try:
            await m.async_send_group_text(fire, "hi")
        except _HAError:
            pass
        else:
            raise AssertionError("pending send went out")
        head = next(m2 for m2 in fire.members.values()
                    if m2.role == "head")
        await m.async_handle_upstream_event(
            _event(_uplink(fire, head)))
        assert m.counters["not_live_drops"] == 1
        assert m.counters["locked_accepted"] == 0
        assert not m._history.get(fire.tag_hex)
        assert m.hass.services.calls == []
        # Head sees waiting status; admin queue lists the body.
        me = m.me_payload("u-fire", False)
        assert {g["status_text"] for g in me["groups"]} == {
            "Waiting for admin approval"}
        assert me["pending_bodies"] == []
        admin_me = m.me_payload("u-admin", True)
        queue = admin_me["pending_bodies"]
        assert len(queue) == 1
        assert queue[0]["body_name"] == "Fire Department"
        assert queue[0]["heads"] == ["Fay"]
        assert queue[0]["chats"] == 2
        assert queue[0]["members"] >= 3
    _run(go())


def test_approve_requires_admin_and_channel_then_live():
    async def go():
        m = _manager()
        fire = await m.async_create_body("u-fire", "Fire", "Fay")
        deputy = await m.async_add_member(
            fire, "Dep", user_id="u-dep", role="deputy",
            actor="u-fire")
        # Head/deputy cannot approve/reject/suspend/self-activate.
        for actor in ("u-fire", "u-dep"):
            for call in (
                    m.async_approve_body(actor, False, fire.body_id, 2),
                    m.async_reject_body(actor, False, fire.body_id),
                    m.async_suspend_body(actor, False, fire.body_id)):
                try:
                    await call
                except _Unauthorized:
                    pass
                else:
                    raise AssertionError("non-admin approval action")
        # Approve without / with invalid channel refused.
        for bad in (None, 3, 0, 9, "x"):
            try:
                await m.async_approve_body(
                    "u-admin", True, fire.body_id, bad)
            except _HAError:
                pass
            else:
                raise AssertionError(f"bad approve slot {bad}")
        assert fire.approval_status == "pending"
        # Channel assignment alone does not activate a pending body.
        try:
            await m.async_set_body_channel(
                "u-admin", True, fire.body_id, 2)
        except _HAError:
            pass
        else:
            raise AssertionError("pending body channel-assigned live")
        # Approve + channel: live, bundle + relay work on slot 2.
        out = await dispatch.async_dispatch(
            m, "u-admin", True, "approve_body",
            {"body_id": fire.body_id, "channel_slot": 2})
        assert out["status"] == "active" and out["channel_slot"] == 2
        assert m.pending_bodies() == []
        bundle = await m.async_provision_bundle(
            "u-fire", False, fire, deputy.member_id)
        assert bundle["provisioning_bundle"]["channel_slot"] == 2
        head = next(m2 for m2 in fire.members.values()
                    if m2.role == "head")
        await m.async_handle_upstream_event(
            _event(_uplink(fire, head, "live now"), channel=2))
        assert m.counters["locked_accepted"] == 1
        assert m.hass.services.calls[-1][2]["channel"] == "2"
        me = m.me_payload("u-fire", False)
        assert {g["status_text"] for g in me["groups"]} == {
            "Live on Channel 2"}
        # Audit entries carry no message content.
        actions = [e["action"] for e in m.access.audit.entries]
        assert "approve_body" in actions
        assert all("live now" not in str(e)
                   for e in m.access.audit.entries)
    _run(go())


def test_reject_deletes_pending_and_duplicate_name_refused():
    async def go():
        m = _manager()
        fire = await m.async_create_body(
            "u-fire", "Fire Department", "Fay")
        await m.async_create_room("u-fire", False, fire, "Chat 2")
        # Duplicate name (any case) refused while pending/active.
        try:
            await m.async_create_body(
                "u-other", "fire department", "Eve")
        except _HAError:
            pass
        else:
            raise AssertionError("duplicate body name accepted")
        out = await m.async_reject_body("u-admin", True, fire.body_id)
        assert out["rejected"] and out["groups_deleted"] == 2
        assert m.groups == {} and m.pending_bodies() == []
        assert "reject_body" in [
            e["action"] for e in m.access.audit.entries]
        # Name is free again after rejection.
        again = await m.async_create_body(
            "u-fire", "Fire Department", "Fay")
        assert again.approval_status == "pending"
        # A live body cannot be rejected, only suspended.
        await m.async_approve_body("u-admin", True, again.body_id, 1)
        try:
            await m.async_reject_body("u-admin", True, again.body_id)
        except _HAError:
            pass
        else:
            raise AssertionError("live body rejected")
    _run(go())


def test_admin_created_active_migration_and_suspend():
    async def go():
        m = _manager()
        # Admin-created body: active immediately, channel chosen.
        body = await m.async_create_body(
            "u-admin", "Rescue", "Rob", is_admin=True, channel_slot=2)
        assert body.approval_status == "active"
        assert m.effective_channel_slot(body) == 2
        # Admin create_group service path group is active too.
        group = await m.async_create_group("Standalone")
        assert group.approval_status == "active"
        # Migration: pre-gate save has no approval_status -> active.
        data = group.to_dict()
        del data["approval_status"]
        assert Group.from_dict(data).approval_status == "active"
        # Suspend: relay/bundle/uplink stop; approve reactivates.
        head = next(iter(body.members.values()))
        await m.async_suspend_body("u-admin", True, body.body_id)
        assert body.approval_status == "suspended"
        try:
            await m.async_send_group_text(body, "hi")
        except _HAError:
            pass
        else:
            raise AssertionError("suspended send went out")
        await m.async_handle_upstream_event(
            _event(_uplink(body, head), channel=2))
        assert m.counters["not_live_drops"] == 1
        assert m.diagnostics()["suspended_bodies"] == 1
        out = await m.async_approve_body(
            "u-admin", True, body.body_id, 1)
        assert out["status"] == "active" and out["channel_slot"] == 1
        await m.async_send_group_text(body, "back live")
        assert m.hass.services.calls[-1][2]["channel"] == "1"
    _run(go())


def test_private_chat_under_pending_body_gated():
    async def go():
        m = _manager()
        fire = await m.async_create_body("u-fire", "Fire", "Fay")
        out = await m.async_create_private(
            "u-fire", False, "Private chat",
            [{"name": "Ann"}, {"name": "Ben"}])
        private = m.group_by_tag_hex(out["group_tag"])
        assert private.approval_status == "pending"
        try:
            await m.async_provision_bundle(
                "u-admin", True, private,
                out["members"][0]["member_id"])
        except _HAError:
            pass
        else:
            raise AssertionError("pending private bundle issued")
        # Approving the body brings its private chat live too,
        # on the approved channel.
        await m.async_approve_body("u-admin", True, fire.body_id, 2)
        assert private.approval_status == "active"
        assert m.effective_channel_slot(private) == 2
        bundle = await m.async_provision_bundle(
            "u-admin", True, private, out["members"][0]["member_id"])
        assert bundle["provisioning_bundle"]["channel_slot"] == 2
    _run(go())
