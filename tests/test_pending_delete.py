"""Pending deletes: head/user asks, admin decides.

A head/user deleting their body/setup/chat must not delete
anything: the request queues, the admin is notified (banner data
+ HA notification + event, no message content), and only admin
approval deletes.  Rejection leaves everything untouched.
Approved/admin deletes back the body/chat up first so an
accidental delete can be restored.
"""
import asyncio
import sys
import types
from pathlib import Path
from types import SimpleNamespace

_root = Path(__file__).parents[1]
_pkg_dir = _root / "custom_components" / "meshtastic_locked_groups"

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
from meshtastic_locked_groups import dispatch  # noqa: E402
from meshtastic_locked_groups.setup_page import SETUP_HTML  # noqa: E402


class _Services:
    def __init__(self):
        self.calls = []

    async def async_call(self, domain, service, data, blocking=False):
        self.calls.append((domain, service, dict(data)))


def _manager():
    events = []
    hass = SimpleNamespace(
        services=_Services(),
        bus=SimpleNamespace(
            async_fire=lambda name, data: events.append((name, data))))
    entry = SimpleNamespace(
        data={"transport_channel": 1, "transport_channels": [1, 2],
              "public_channel": 0, "emergency_channel": 0,
              "fallback_channels": [3, 4, 5, 6, 7]},
        options={})
    manager = LockedGroupsManager(hass, entry)
    manager._test_events = events
    return manager


def _run(coro):
    return asyncio.get_event_loop_policy().new_event_loop(
    ).run_until_complete(coro)


async def _raises(coro):
    try:
        await coro
    except Exception:
        return True
    return False


async def _live_body(m):
    fire = await m.async_create_body("u-fire", "Fire", "Fay")
    await m.async_approve_body("u-admin", True, fire.body_id, 1)
    return fire


def test_head_delete_room_waits_for_admin_then_reject_keeps_it():
    async def go():
        m = _manager()
        fire = await _live_body(m)
        out = await m.async_delete_room("u-fire", False, fire)
        assert out["pending_delete"] is True
        assert out["status"] == "waiting_for_admin_approval"
        assert not fire.ended
        assert all(not mem.revoked for mem in fire.members.values())
        # Admin notified: event + persistent notification, and
        # neither carries the chat name or any content.
        events = [d for n, d in m._test_events
                  if n == "meshtastic_locked_groups_delete_request"]
        assert len(events) == 1 and events[0]["status"] == "pending"
        assert "Fire" not in str(events[0])
        notes = [c for c in m.hass.services.calls
                 if c[0] == "persistent_notification"]
        assert len(notes) == 1
        assert "Fire" not in str(notes[0][2])
        # Duplicate request does not queue or notify twice.
        again = await m.async_delete_room("u-fire", False, fire)
        assert again["request_id"] == out["request_id"]
        assert len(m.pending_deletes) == 1
        # Head cannot approve their own request.
        assert await _raises(m.async_approve_delete(
            "u-fire", False, out["request_id"]))
        assert not fire.ended
        # Admin banner data; head sees only their own request.
        assert len(m.me_payload("u-admin", True)
                   ["pending_deletes"]) == 1
        assert len(m.me_payload("u-fire", False)
                   ["pending_deletes"]) == 1
        assert m.me_payload("u-other", False)["pending_deletes"] == []
        # Reject: nothing deleted, exactly as it was.
        rej = await m.async_reject_delete(
            "u-admin", True, out["request_id"])
        assert rej["rejected"] and not fire.ended
        assert all(not mem.revoked for mem in fire.members.values())
        assert m.pending_deletes == []
        actions = [e["action"] for e in m.access.audit.entries]
        assert "delete_requested" in actions
        assert "delete_rejected" in actions
    _run(go())


def test_approved_delete_backs_up_and_admin_restores():
    async def go():
        m = _manager()
        fire = await _live_body(m)
        out = await m.async_delete_room("u-fire", False, fire)
        approved = await m.async_approve_delete(
            "u-admin", True, out["request_id"])
        assert approved["approved"] and fire.ended
        assert len(m.deleted_backups) == 1
        # Backup list for the admin carries no keys.
        payload = m.me_payload("u-admin", True)["deleted_backups"]
        assert len(payload) == 1
        assert "group_key" not in str(payload)
        assert m.me_payload("u-fire", False)["deleted_backups"] == []
        # Accidental: admin restores, members/keys as they were.
        restored = await m.async_restore_deleted(
            "u-admin", True, payload[0]["backup_id"])
        assert restored["restored"]
        back = m.groups[fire.tag]
        assert not back.ended
        assert all(not mem.revoked for mem in back.members.values())
        assert m.deleted_backups == []
        # Queue + backups persist in the saved state.
        assert "pending_deletes" in m._state_store.data
        assert "deleted_backups" in m._state_store.data
    _run(go())


def test_head_delete_body_waits_admin_approve_and_restore():
    async def go():
        m = _manager()
        fire = await _live_body(m)
        room = await m.async_create_room("u-fire", False, fire, "Room2")
        # Worker/deputy cannot request a body delete; head can.
        assert await _raises(m.async_delete_body("u-other", False,
                                           fire.body_id))
        out = await m.async_delete_body("u-fire", False, fire.body_id)
        assert out["pending_delete"]
        assert m.body_groups(fire.body_id)  # nothing deleted yet
        # Requester can cancel; someone else cannot.
        assert await _raises(m.async_cancel_delete_request(
            "u-other", False, out["request_id"]))
        cancelled = await m.async_cancel_delete_request(
            "u-fire", False, out["request_id"])
        assert cancelled["cancelled"]
        assert m.body_groups(fire.body_id)
        # Ask again, admin approves: body gone, backup kept.
        out = await m.async_delete_body("u-fire", False, fire.body_id)
        await m.async_approve_delete("u-admin", True,
                                     out["request_id"])
        assert m.body_groups(fire.body_id) == []
        assert len(m.deleted_backups) == 1
        assert m.deleted_backups[0]["kind"] == "delete_body"
        # Restore brings every chat back.
        await m.async_restore_deleted(
            "u-admin", True, m.deleted_backups[0]["id"])
        assert {g.tag for g in m.body_groups(fire.body_id)} == {
            fire.tag, room.tag}
    _run(go())


def test_member_end_private_waits_for_admin():
    async def go():
        m = _manager()
        await _live_body(m)
        made = await m.async_create_private(
            "u-fire", False, "Private chat",
            [{"name": "Ann", "user_id": "u-ann"},
             {"name": "Bob", "user_id": "u-bob"}])
        group = m.group_by_tag_hex(made["group_tag"])
        out = await m.async_end_private("u-ann", False, group.tag_hex)
        assert out["pending_delete"] and not group.ended
        await m.async_reject_delete("u-admin", True, out["request_id"])
        assert not group.ended
        # Admin ends directly, backup kept, purge removes it.
        ended = await m.async_end_private("u-admin", True,
                                          group.tag_hex)
        assert ended["ended"] and group.ended
        assert len(m.deleted_backups) == 1
        assert await _raises(m.async_purge_deleted_backup(
            "u-ann", False, m.deleted_backups[0]["id"]))
        await m.async_purge_deleted_backup(
            "u-admin", True, m.deleted_backups[0]["id"])
        assert m.deleted_backups == []
    _run(go())


def test_dispatch_and_setup_page_wire_pending_deletes():
    for action in ("delete_body", "approve_delete", "reject_delete",
                   "cancel_delete_request", "restore_deleted",
                   "purge_deleted_backup"):
        assert f'action == "{action}"' in (
            _pkg_dir / "dispatch.py").read_text(), action
    for marker in ("pending_deletes", "waiting for your approval",
                   "approveDelete", "rejectDelete", "cancelDelete",
                   "restoreDeleted", "purgeBackup", "deleteBody",
                   "Nothing is deleted until you approve",
                   "deleted_backups"):
        assert marker in SETUP_HTML, marker
    # Ask-twice still guards every delete entry point on the page.
    assert SETUP_HTML.count("confirmTwice(") >= 9


def test_public_account_delete_backs_up_restore_and_purge_history():
    async def go():
        from meshtastic_locked_groups import public_access as pub
        from meshtastic_locked_groups.models import create_group
        m = _manager()
        alice = pub.Account("Alice", b"s" * 8, b"v" * 32, b"a" * 32)
        bob = pub.Account("Bob", b"s" * 8, b"v" * 32, b"b" * 32,
                          contacts=["alice"])
        m.public.accounts = {"alice": alice, "bob": bob}
        group = create_group("Crew", body_id="public_access",
                             body_name="Public Access",
                             kind="public_group", channel_slot=1)
        group.add_member("Alice", user_id="public:alice", role="head")
        group.add_member("Bob", user_id="public:bob")
        m.groups[group.tag] = group
        m._history[group.tag_hex] = [{"sealed": "x"}]
        # Admin delete: immediate, but backed up first.
        await m.async_public_admin_action(
            "u-admin", True, "public_delete", "Alice")
        assert "alice" not in m.public.accounts
        assert len(m.deleted_backups) == 1
        assert m.deleted_backups[0]["kind"] == "public_account"
        payload = m.me_payload("u-admin", True)["deleted_backups"]
        assert "account_secret" not in str(payload)
        # Restore: account back, membership back in the live chat.
        out = await m.async_restore_deleted(
            "u-admin", True, payload[0]["backup_id"])
        assert out["username"] == "Alice"
        assert "alice" in m.public.accounts
        assert "alice" in m.public.accounts["bob"].contacts
        assert any(mem.name == "Alice" and not mem.revoked
                   for mem in group.members.values())
        # Delete again, then purge: backup + sealed history gone
        # once the chat is ended.
        await m._async_delete_public_account(
            m.public.accounts["alice"])
        group.ended = True
        purged = await m.async_purge_deleted_backup(
            "u-admin", True, m.deleted_backups[0]["id"])
        assert purged["history_purged"] == 1
        assert group.tag_hex not in m._history
        assert m.deleted_backups == []
    _run(go())


def test_deleted_backups_kept_30_days_then_auto_purge():
    async def go():
        import time as _time
        m = _manager()
        fire = await _live_body(m)
        await m.async_delete_room("u-admin", True, fire)
        assert len(m.deleted_backups) == 1
        backup = m.deleted_backups[0]
        payload = m.deleted_backup_payload()[0]
        assert payload["expires_at"] - payload["deleted_at"] == \
            30 * 24 * 3600
        m._history[fire.tag_hex] = [{"sealed": "x"}]
        # 29 days: still restorable, nothing purged.
        assert await m._async_expire_deleted_backups(
            now=backup["deleted_at"] + 29 * 24 * 3600) == 0
        assert len(m.deleted_backups) == 1
        # 31 days: backup + sealed history auto-purged.
        assert await m._async_expire_deleted_backups(
            now=backup["deleted_at"] + 31 * 24 * 3600) == 1
        assert m.deleted_backups == []
        assert fire.tag_hex not in m._history
        assert await _raises(m.async_restore_deleted(
            "u-admin", True, backup["id"]))
    _run(go())


def test_feature_wiring_blocklist_outbox_repeat():
    async def go():
        m = _manager()
        # Admin relay blocklist; non-admin refused.
        assert await _raises(m.async_admin_feature_action(
            "u-x", False, "relay_block", {"node_id": 42}))
        await m.async_admin_feature_action(
            "u-admin", True, "relay_block", {"node_id": 42})
        assert m.relay_blocklist[0]["node_id"] == 42
        await m.async_admin_feature_action(
            "u-admin", True, "relay_unblock", {"node_id": 42})
        assert m.relay_blocklist == []
        # Repeat rule helper: second identical inside window drops.
        assert not m._is_repeat(("g", 1, "hi"))
        assert m._is_repeat(("g", 1, "hi"))
        assert not m._is_repeat(("g", 1, "different"))
        # Outbox retry sends due entry.
        m.outbox = [{"id": "o1", "text": "MLG2x", "slot": 1,
                     "attempts": 0, "created_at": 0,
                     "next_attempt_at": 0}]
        assert await m.async_retry_outbox() == 1
        assert m.outbox == []
    _run(go())


def test_typing_indicator_removed_unknown_mlgt1_dropped():
    async def go():
        m = _manager()
        fire = await _live_body(m)
        member = next(iter(fire.members.values()))
        def ev(text, pid):
            return SimpleNamespace(data={"data": {
                "message": text, "from": 777, "gateway": 999,
                "to": {"node": None, "channel": 1}},
                "message_id": pid})
        m.gateway_node_id = 999
        # Member, non-member, and unknown-group typing packets all
        # drop whole: never relayed, never filed, no state/counters.
        for pid, text in enumerate([
                f"MLGT1:{fire.tag_hex}:{member.member_id}",
                f"MLGT1:{fire.tag_hex}:{member.member_id}",
                f"MLGT1:{fire.tag_hex}:9999",
                "MLGT1:deadbeef:1"], start=1):
            await m.async_handle_upstream_event(ev(text, pid))
        assert m.hass.services.calls == []
        assert not m._history.get(fire.tag_hex)
        assert not hasattr(m, "_typing_seen")
        assert not any("typing" in k for k in m.counters)
        assert "Typing indicator" not in SETUP_HTML
    _run(go())
