"""Channel assignment: per body, admin assigns, heads locked to own body."""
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
        fire = await m.async_create_body("u-fire", "Fire Department", "Fay")
        rescue = await m.async_create_body("u-rescue", "Rescue", "Rob")
        room = await m.async_create_room("u-fire", False, fire, "Fire chat 2")
        assert room.body_id == fire.body_id
        # Default slot until admin assigns.
        assert m.effective_channel_slot(fire) == 1
        assert m.effective_channel_slot(room) == 1
        # Head/deputy cannot change channel, own body included.
        deputy = await m.async_add_member(
            fire, "Dep", user_id="u-dep", role="deputy",
            actor="u-fire")
        for actor in ("u-fire", "u-dep", "u-rescue"):
            try:
                await m.async_set_body_channel(
                    actor, False, fire.body_id, 2)
            except _Unauthorized:
                pass
            else:
                raise AssertionError("non-admin changed body channel")
            try:
                await m.async_set_group_channel(actor, False, fire, 2)
            except _Unauthorized:
                pass
            else:
                raise AssertionError("non-admin changed group channel")
        # Admin approves whole body + chooses channel; all its
        # chats go live together on that channel.
        out = await m.async_approve_body(
            "u-admin", True, fire.body_id, 2)
        assert out["groups_live"] == 2
        assert m.effective_channel_slot(fire) == 2
        assert m.effective_channel_slot(room) == 2
        assert m.effective_channel_slot(rescue) == 1
        # New room inherits body channel.
        room3 = await m.async_create_room("u-fire", False, fire, "Fire 3")
        assert m.effective_channel_slot(room3) == 2
        # Fire head sees only Fire, never Rescue or its channel.
        me = m.me_payload("u-fire", False)
        names = {g["name"] for g in me["groups"]}
        assert "Rescue" not in names and "Fire Department" in names
        assert {g["channel_slot"] for g in me["groups"]} == {2}
        me_r = m.me_payload("u-rescue", False)
        assert {g["name"] for g in me_r["groups"]} == {"Rescue"}
        # Dispatch enforces the same refusal server-side.
        try:
            await dispatch.async_dispatch(
                m, "u-fire", False, "set_body_channel",
                {"body_id": rescue.body_id, "channel_slot": 2})
        except _Unauthorized:
            pass
        else:
            raise AssertionError("dispatch let head set channel")
        # Slot validation: not allowed / fallback / public.
        for bad in (3, 0, 9, "x"):
            try:
                await m.async_set_body_channel(
                    "u-admin", True, fire.body_id, bad)
            except _HAError:
                pass
            else:
                raise AssertionError(f"bad slot {bad} accepted")
        return m, fire, rescue
    _run(go())


def test_relay_rotation_and_wrong_slot_arrival_use_assigned_slot():
    async def go():
        m = _manager()
        fire = await m.async_create_body("u-fire", "Fire", "Fay")
        await m.async_approve_body("u-admin", True, fire.body_id, 2)
        member = next(iter(fire.members.values()))
        # Bundle carries the body channel.
        bundle = await m.async_provision_bundle(
            "u-admin", True, fire, member.member_id)
        assert bundle["provisioning_bundle"]["channel_slot"] == 2
        # Relay goes out on assigned slot 2.
        await m.async_send_group_text(fire, "hello fire")
        assert m.hass.services.calls[-1][2]["channel"] == "2"
        # Rotation key updates go on assigned slot.
        m.hass.services.calls.clear()
        await m.async_rotate_group(fire)
        assert m.hass.services.calls
        assert {c[2]["channel"] for c in m.hass.services.calls} == {"2"}
        # Valid uplink arriving on wrong slot 1: accepted, relayed
        # back on assigned slot 2, counter bumped.
        member = next(iter(fire.members.values()))
        uplink = protocol.seal_uplink_parts(
            group_key=fire.group_key, member_secret=member.secret,
            group_tag=fire.tag, member_id=member.member_id,
            epoch=fire.epoch, first_counter=1, message_id=1,
            text="wrong slot but valid")[0]
        m.hass.services.calls.clear()
        event = SimpleNamespace(data={
            "message_id": 42,
            "data": {"message": uplink, "from": 999,
                     "to": {"channel": 1}, "gateway": None}})
        await m.async_handle_upstream_event(event)
        assert m.counters["wrong_slot_arrivals"] == 1
        assert m.hass.services.calls[-1][2]["channel"] == "2"
        diag = m.diagnostics()
        assert diag["groups_per_channel_slot"] == {"2": 1}
        assert diag["transport_channels"] == [1, 2]
    _run(go())


def test_migration_default_and_setup_checker_overlaps():
    old = create_group("Old")
    data = old.to_dict()
    del data["channel_slot"]  # pre-assignment save
    restored = Group.from_dict(data)
    assert restored.channel_slot is None  # -> default transport slot
    checks = setup_checks(
        gateway_node_id=1, gateway_seen=True, public_channel=0,
        emergency_channel=0, transport_channel=1,
        transport_channels=[1, 2], groups_per_slot={1: 3, 2: 2},
        fallback_channels=[2, 3], authorized_emergency_nodes={1},
        signing_fingerprint="abc", counters={})
    by_name = {c["name"]: c for c in checks}
    assert by_name["Channel slots"]["status"] == "pass"
    assert "slot 1: 3" in by_name["Channel slots"]["detail"]
    assert "slot 2: 2" in by_name["Channel slots"]["detail"]
    assert by_name["Fallback slots"]["status"] == "warn"  # 2 overlaps
    clash = setup_checks(
        gateway_node_id=1, gateway_seen=True, public_channel=0,
        emergency_channel=0, transport_channel=1,
        transport_channels=[0, 1], fallback_channels=[],
        authorized_emergency_nodes=set(), signing_fingerprint="abc",
        counters={})
    assert {c["name"]: c for c in clash}["Channel slots"]["status"] == "warn"


def test_three_bodies_same_channel_then_move_keeps_everything():
    async def go():
        m = _manager()
        fire = await m.async_create_body("u-fire", "Fire", "Fay")
        rescue = await m.async_create_body("u-rescue", "Rescue", "Rob")
        amb = await m.async_create_body("u-amb", "Ambulance", "Amy")
        for body in (fire, rescue, amb):
            await m.async_create_room(
                next(iter(body.members.values())).user_id, False,
                body, body.name + " chat 2")
        # Top admin approves all three onto the SAME channel.
        for body in (fire, rescue, amb):
            await m.async_approve_body(
                "u-admin", True, body.body_id, 2)
        assert {m.effective_channel_slot(g)
                for g in m.groups.values()} == {2}
        # Each body relays on slot 2, still locked apart by tag/key.
        for body in (fire, rescue, amb):
            await m.async_send_group_text(body, body.name + " report")
        assert [c[2]["channel"] for c in m.hass.services.calls] == \
            ["2", "2", "2"]
        # Later move: Rescue gets its own channel.  Chats, members,
        # keys, epoch and history record survive the move.
        before = {g.tag_hex: (g.group_key, g.epoch, len(g.members))
                  for g in m.groups.values()
                  if g.body_id == rescue.body_id}
        history_before = {k: list(v) for k, v in m._history.items()}
        out = await m.async_set_body_channel(
            "u-admin", True, rescue.body_id, 1)
        assert out["groups_moved"] == 2
        assert "fresh bundle" in out["next"]
        after = {g.tag_hex: (g.group_key, g.epoch, len(g.members))
                 for g in m.groups.values()
                 if g.body_id == rescue.body_id}
        assert before == after
        assert m._history == history_before
        assert {m.effective_channel_slot(g) for g in m.groups.values()
                if g.body_id == rescue.body_id} == {1}
        assert {m.effective_channel_slot(g) for g in m.groups.values()
                if g.body_id == fire.body_id} == {2}
        # Relay follows the new assignment.
        m.hass.services.calls.clear()
        await m.async_send_group_text(rescue, "rescue on own channel")
        assert m.hass.services.calls[-1][2]["channel"] == "1"
    _run(go())


def test_admin_sets_allowed_slots_signed_in_head_refused():
    async def go():
        m = _manager()
        fire = await m.async_create_body("u-fire", "Fire", "Fay")
        for actor in ("u-fire",):
            try:
                await m.async_set_transport_channels(actor, False, "1,2")
            except _Unauthorized:
                pass
            else:
                raise AssertionError("head set allowed slots")
        out = await m.async_set_transport_channels(
            "u-admin", True, "1,2")
        assert out["transport_channels"] == [1, 2]
        # Cannot drop a slot a body is on, or clash fallback/public.
        await m.async_approve_body("u-admin", True, fire.body_id, 2)
        for bad in ("1", "1,3", "0,1", "x"):
            try:
                await m.async_set_transport_channels(
                    "u-admin", True, bad)
            except _HAError:
                pass
            else:
                raise AssertionError(f"bad slot list {bad} accepted")
    _run(go())
