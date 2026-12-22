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



def _event(message, channel=7, packet_id=1, from_node=555, name="Sam",
           gateway=None, to_node=None):
    # Upstream shape: broadcast channel message to.node is null;
    # a direct message sets to.node to the destination node.
    return SimpleNamespace(data={
        "message_id": packet_id,
        "data": {"message": message, "from": from_node,
                 "from_long_name": name,
                 "to": {"node": to_node, "channel": channel},
                 "gateway": gateway}})


def test_plain_slot7_filed_and_relayed_same_slot():
    async def go():
        m = _manager()
        await m.async_handle_upstream_event(_event("hello ch8", 7, 1))
        rec = m._history["channel_7"][-1]
        assert rec["text"] == "hello ch8" and rec["source_channel"] == 7
        assert rec["plain"] is True and rec["locked"] is False
        call = m.hass.services.calls[-1]
        assert call[2]["channel"] == "7" and "Sam: hello ch8" in call[2]["text"]
        assert m.counters["plain_slot_7"] == 1
        assert m.counters["plain_relays"] == 1
        assert m.counters["plain_fallback_relays"] == 1  # slot 7 fallback
        assert "fallback_rebroadcasts" not in m.counters
        d = m.diagnostics()
        assert d["plain_per_channel_slot"] == {"7": 1}
        assert d["plain_channel_relay"] is True
    _run(go())


def test_plain_transport_slot_never_locked_group():
    async def go():
        m = _manager()
        fire = await m.async_create_body(
            "u-admin", "Fire", "Fay", is_admin=True, channel_slot=1)
        await m.async_handle_upstream_event(
            _event("plain on transport", 1, 2))
        assert m._history["channel_1"][-1]["locked"] is False
        assert not m._history.get(fire.tag_hex)
        assert m.hass.services.calls[-1][2]["channel"] == "1"
    _run(go())


def test_public_filed_public_not_relayed_back():
    async def go():
        m = _manager()
        await m.async_handle_upstream_event(_event("hi everyone", 0, 3))
        assert m._history["public"][-1]["text"] == "hi everyone"
        assert m.hass.services.calls == []
        await m.async_handle_upstream_event(
            _event("EMERGENCY: fire", 0, 4, from_node=556))
        rec = m._history["emergency"][-1]
        assert rec["verified"] is False
        assert m.hass.services.calls == []
    _run(go())


def test_plain_loop_dedupe_rate_and_unverified_emergency():
    async def go():
        m = _manager()
        m.gateway_node_id = 999
        # Gateway's own message: dropped, no loop.
        await m.async_handle_upstream_event(
            _event("own", 7, 10, from_node=999, gateway=999))
        assert m.hass.services.calls == []
        assert m.counters["plain_own_drops"] == 1
        # Unverified emergency on slot 7 stays unverified claim.
        await m.async_handle_upstream_event(
            _event("EMERGENCY: flood", 7, 11, gateway=999))
        wire = m.hass.services.calls[-1][2]["text"]
        assert wire.startswith("UNVERIFIED emergency claim from Sam:")
        assert not wire.startswith("EMERGENCY:")
        rec = m._history["channel_7"][-1]
        assert rec["verified"] is False and rec["emergency_claim"] is True
        # Kris rule: only emergencies may send multiple times.
        # Emergency repeat files again (relay rate-limited);
        # normal identical repeat is deduped.
        n = len(m.hass.services.calls)
        before = len(m._history["channel_7"])
        await m.async_handle_upstream_event(
            _event("EMERGENCY: flood", 7, 12, gateway=999))
        assert len(m._history["channel_7"]) == before + 1
        await m.async_handle_upstream_event(_event(wire, 7, 13, gateway=999))
        await m.async_handle_upstream_event(_event(wire, 7, 15, gateway=999))
        assert len(m.hass.services.calls) == n
        assert m.counters["plain_dedupe_drops"] >= 1
        # Rate limit: rapid second distinct message filed, not relayed.
        await m.async_handle_upstream_event(_event("second", 7, 14, gateway=999))
        assert len(m.hass.services.calls) == n
        assert m.counters["plain_rate_drops"] >= 1
        assert m._history["channel_7"][-1]["text"] == "second"
    _run(go())


def test_plain_relay_toggle_admin_only():
    async def go():
        m = _manager()
        try:
            await m.async_set_plain_channel_relay("u-x", False, False)
            raise AssertionError("non-admin toggled plain relay")
        except _Unauthorized:
            pass
        out = await dispatch.async_dispatch(
            m, "u-admin", True, "set_plain_channel_relay",
            {"enabled": False})
        assert out["plain_channel_relay"] is False
        await m.async_handle_upstream_event(_event("filed only", 7, 20))
        assert m._history["channel_7"][-1]["text"] == "filed only"
        assert m.hass.services.calls == []
    _run(go())


def test_plain_dm_never_filed_or_rebroadcast_broadcast_still_routes():
    async def go():
        m = _manager()
        m.gateway_node_id = 999
        # DM to the gateway, slot present: private, dropped whole.
        await m.async_handle_upstream_event(_event(
            "secret for gateway", 7, 30, gateway=999, to_node=999))
        # DM to another node overheard on slot 7 / public slot 0.
        await m.async_handle_upstream_event(_event(
            "secret for other", 7, 31, gateway=999, to_node=123))
        await m.async_handle_upstream_event(_event(
            "secret on public slot", 0, 32, gateway=999, to_node=999))
        assert not m._history.get("channel_7")
        assert not m._history.get("public")
        assert m.hass.services.calls == []
        assert m.counters["plain_dm_drops"] == 3
        # Broadcast forms still route: to.node null, raw broadcast
        # number, and ^all id.
        await m.async_handle_upstream_event(_event(
            "bcast null", 7, 33, gateway=999, to_node=None))
        await m.async_handle_upstream_event(_event(
            "bcast num", 7, 34, from_node=556, gateway=999,
            to_node=4294967295))
        await m.async_handle_upstream_event(_event(
            "bcast all", 7, 35, from_node=557, gateway=999,
            to_node="^all"))
        texts = [r["text"] for r in m._history["channel_7"]]
        assert texts == ["bcast null", "bcast num", "bcast all"]
        assert [c[2]["channel"] for c in m.hass.services.calls] == \
            ["7", "7", "7"]
        assert m.counters["plain_dm_drops"] == 3
    _run(go())


def test_plain_emoji_filed_and_relayed_as_shortcode():
    async def go():
        m = _manager()
        await m.async_handle_upstream_event(
            _event("hi 😀 :heart: \\:fire: :unknown:", 7, 41))
        rec = m._history["channel_7"][-1]
        assert rec["text"] == "hi :smile: :heart: \\:fire: :unknown:"
        wire = m.hass.services.calls[-1][2]["text"]
        assert "Sam: hi :smile: :heart:" in wire
    _run(go())
