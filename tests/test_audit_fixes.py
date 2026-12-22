"""Audit FAIL fixes: typing removal, catch-up caps/cursor/rate and
join floor, safety/outbox timers, SOS coalescing, location
expiry/scope, plain repeat per sender."""
import asyncio
import base64
import hashlib
import hmac
import json
import os
import sys
import time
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
        self.saves = 0

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.saves += 1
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
from meshtastic_locked_groups import const, features, protocol, public_access  # noqa: E402
from meshtastic_locked_groups.models import Group  # noqa: E402
from meshtastic_locked_groups.setup_page import SETUP_HTML  # noqa: E402


class _Services:
    def __init__(self):
        self.calls = []

    async def async_call(self, domain, service, data, blocking=False):
        self.calls.append((domain, service, dict(data)))

    def async_register(self, *a, **k):
        pass

    def async_remove(self, *a, **k):
        pass


def _manager():
    events = []
    hass = SimpleNamespace(
        services=_Services(), data={},
        bus=SimpleNamespace(
            async_fire=lambda name, data: events.append((name, data)),
            async_listen=lambda *a: (lambda: None)))
    entry = SimpleNamespace(
        entry_id="e1",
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


def _signup(m, username, node=111):
    salt = os.urandom(16)
    verifier = hashlib.pbkdf2_hmac(
        "sha256", b"pw-" + username.encode(), salt, 1000)
    secret = os.urandom(32)
    r = _run(m._async_public_op({
        "op": "signup", "username": username,
        "salt": base64.b64encode(salt).decode(),
        "verifier": base64.b64encode(verifier).decode(),
        "account_secret": base64.b64encode(secret).decode(),
        "recovery_hash": public_access.recovery_hash("ABCD-1234")}, node))
    assert "error" not in r, r
    return secret


def _auth(m, op, username, secret, **kw):
    nonce = f"{int(__import__('time').time())}." + os.urandom(8).hex()
    proof = hmac.new(
        secret, f"mpa1/{op}/{username.lower()}/{nonce}".encode(),
        hashlib.sha256).hexdigest()
    return _run(m._async_public_op(
        {"op": op, "username": username, "nonce": nonce,
         "proof": proof, **kw}, 111))


def _seed(m, group, sender_id, text, ts, epoch=None, rid=None):
    epoch = group.epoch if epoch is None else epoch
    record = {"id": rid or f"{ts}-seed{len(m._history.get(group.tag_hex, [])):04d}",
              "ts": ts, "epoch": epoch,
              "sender_member_id": sender_id, "text": text,
              "direction": "in", "from_node": None, "packet_id": None}
    sealed = protocol.seal_history_record(
        group_key=group.epoch_keys[epoch], group_tag=group.tag,
        epoch=epoch, plaintext=json.dumps(record).encode())
    m._history.setdefault(group.tag_hex, []).append(
        {"epoch": epoch, "sealed": sealed})
    return record["id"]


def _plain_event(message, channel=7, packet_id=1, from_node=555,
                 name="Sam"):
    return SimpleNamespace(data={
        "message_id": packet_id,
        "data": {"message": message, "from": from_node,
                 "from_long_name": name,
                 "to": {"node": None, "channel": channel},
                 "gateway": None}})


def _downlink_texts(m, group, start=0):
    """Reassembled signed downlink texts sent from calls[start:]."""
    parts = {}
    order = []
    for _d, _s, data in m.hass.services.calls[start:]:
        text = data.get("text", "")
        if not text.startswith("MLG2:"):
            continue
        env = protocol.parse(text)
        if env is None or env.kind is not protocol.EnvelopeKind.DOWNLINK:
            continue
        sender, _ts, mid, pi, pc, chunk = protocol.open_downlink_part(
            env, group_key=group.group_key,
            server_public_key=m.signing_public_key)
        if mid not in parts:
            parts[mid] = {}
            order.append(mid)
        parts[mid][pi] = chunk
    return [b"".join(parts[mid][i] for i in sorted(parts[mid])).decode()
            for mid in order]


def _uplink(m, group, member, text, counter, packet_id):
    envs = protocol.seal_uplink_parts(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id,
        epoch=group.epoch, first_counter=counter,
        message_id=counter, text=text)
    for i, env in enumerate(envs):
        _run(m.async_handle_upstream_event(SimpleNamespace(data={
            "message_id": packet_id + i,
            "data": {"message": env, "from": 777, "gateway": None,
                     "to": {"node": None, "channel": 1}}})))


# ------------------------------------------------------------------ typing

def test_typing_removed_everywhere_integration():
    init = (_pkg_dir / "__init__.py").read_text()
    assert "_typing_seen" not in init
    assert "Typing indicator" not in SETUP_HTML
    m = _manager()
    body = _run(m.async_create_body(
        "root", "Fire", "Chief", is_admin=True, channel_slot=1))
    member = next(iter(body.members.values()))
    for pid, text in enumerate([
            f"MLGT1:{body.tag_hex}:{member.member_id}",
            "MLGT1:deadbeef:1", "MLGT1:garbage"], start=1):
        _run(m.async_handle_upstream_event(
            _plain_event(text, channel=1, packet_id=pid, from_node=777)))
    assert m.hass.services.calls == []
    assert not m._history.get(body.tag_hex)
    assert not any("typing" in k for k in m.counters)


# ---------------------------------------------------------------- catch-up

def test_catchup_constants():
    assert const.CATCHUP_MAX_SEALED_REPLY_BYTES <= 4096
    assert const.CATCHUP_MAX_CONTROL_FRAMES <= 24
    assert const.CATCHUP_RESTRICTED_MAX_TEXT_BYTES <= 608
    # Frame cap is accounted: 24 frames * 72 sealed bytes each.
    assert const.CATCHUP_MAX_CONTROL_FRAMES * \
        const.CONTROL_FRAME_PAYLOAD_BYTES == 1728


def test_public_catchup_caps_cursor_join_floor():
    m = _manager()
    sa = _signup(m, "Alice")
    sb = _signup(m, "Bob", node=222)
    _auth(m, "add", "Alice", sa, target="Bob")
    acc = _auth(m, "accept", "Bob", sb, target="Alice")
    group = m.groups[bytes.fromhex(acc["chats"][0]["group_tag"])]
    alice = next(x for x in group.members.values() if x.name == "Alice")
    bob = next(x for x in group.members.values() if x.name == "Bob")
    bob.joined_at = 1000
    bob.joined_epoch = 1
    _seed(m, group, alice.member_id, "pre-join secret", 999)
    for i in range(30):
        _seed(m, group, alice.member_id,
              f"msg {i} " + "x" * 180, 1000 + i)
    seen, after_ts, after_id, pages = [], 0, "", 0
    while True:
        page = _auth(m, "catch_up", "Bob", sb, group_tag=group.tag_hex,
                     after_ts=after_ts, after_id=after_id, limit=20)
        assert "error" not in page, page
        sealed = len(m._signed_control_reply(page)) + 28
        assert sealed <= const.CATCHUP_MAX_SEALED_REPLY_BYTES
        frames = m._control_frames(b"x" * sealed, b"")
        assert len(frames) <= const.CATCHUP_MAX_CONTROL_FRAMES
        assert page["messages"]
        for msg in page["messages"]:
            assert set(msg) >= {"id", "ts", "sender_member_id",
                                "sender", "text"}
            assert msg["sender"] == "Alice"
        seen.extend(msg["text"] for msg in page["messages"])
        after_ts = page["next_after_ts"]
        after_id = page["next_after_id"]
        pages += 1
        assert pages <= const.CATCHUP_RATE_LIMIT
        if not page["has_more"]:
            break
    assert len(seen) == 30
    assert all("pre-join" not in t for t in seen)
    assert seen[0].startswith("msg 0") and seen[-1].startswith("msg 29")
    # Cursor at the end: empty page, cursor echoed, no more.
    # (Rate window may now be full; clear it for this check.)
    m._catchup_rate.clear()
    page = _auth(m, "catch_up", "Bob", sb, group_tag=group.tag_hex,
                 after_ts=after_ts, after_id=after_id)
    assert page["messages"] == [] and page["has_more"] is False
    assert page["next_after_id"] == after_id


def test_public_catchup_rate_limit_and_nonmember():
    m = _manager()
    sa = _signup(m, "Alice")
    sb = _signup(m, "Bob", node=222)
    sc = _signup(m, "Carol", node=333)
    _auth(m, "add", "Alice", sa, target="Bob")
    acc = _auth(m, "accept", "Bob", sb, target="Alice")
    tag = acc["chats"][0]["group_tag"]
    for _ in range(const.CATCHUP_RATE_LIMIT):
        page = _auth(m, "catch_up", "Bob", sb, group_tag=tag,
                     after_ts=0, after_id="")
        assert "error" not in page
    page = _auth(m, "catch_up", "Bob", sb, group_tag=tag,
                 after_ts=0, after_id="")
    assert "rate limited" in page["error"]
    assert m.counters["catchup_rate_drops"] >= 1
    # Non-member and bad cursor are refused.
    assert "error" in _auth(m, "catch_up", "Carol", sc, group_tag=tag,
                            after_ts=0, after_id="")
    m._catchup_rate.clear()
    assert "error" in _auth(m, "catch_up", "Bob", sb, group_tag=tag,
                            after_ts=-1, after_id="")
    assert "error" in _auth(m, "catch_up", "Bob", sb, group_tag=tag,
                            after_ts=0, after_id="bad:id")


def test_public_invite_join_floor_epoch_and_same_second():
    m = _manager()
    sa = _signup(m, "Alice")
    sb = _signup(m, "Bob", node=222)
    r = _auth(m, "create_group", "Alice", sa, name="Trip",
              invite=["Bob"])
    group = m.groups[bytes.fromhex(r["chats"][0]["group_tag"])]
    alice = next(iter(group.members.values()))
    now = int(time.time())
    _seed(m, group, alice.member_id, "before invite accepted", now)
    _auth(m, "accept_invite", "Bob", sb, group_tag=group.tag_hex)
    bob = next(x for x in group.members.values() if x.name == "Bob")
    assert bob.joined_epoch == group.epoch and bob.joined_at >= now
    # Same second as joining, current epoch: included.
    _seed(m, group, alice.member_id, "same second post-join",
          bob.joined_at)
    # Same second, old epoch: excluded by the epoch floor.
    _seed(m, group, alice.member_id, "old epoch same second",
          bob.joined_at, epoch=group.epoch - 1)
    page = _auth(m, "catch_up", "Bob", sb, group_tag=group.tag_hex,
                 after_ts=0, after_id="")
    texts = [msg["text"] for msg in page["messages"]]
    assert texts == ["same second post-join"]


def test_restricted_catchup_uplink_reply_caps_no_store_no_repeat_block():
    m = _manager()
    body = _run(m.async_create_body(
        "root", "Fire", "Chief", is_admin=True, channel_slot=1))
    chief = next(iter(body.members.values()))
    assert chief.joined_epoch == 1 and chief.joined_at > 0
    worker = _run(m.async_add_member(
        body, "Worker", actor="root", is_admin=True))
    # Restricted add rotated first: floor is the new epoch.
    assert worker.joined_epoch == body.epoch == 2
    _seed(m, body, chief.member_id, "pre-join", worker.joined_at,
          epoch=1)
    for i in range(8):
        _seed(m, body, chief.member_id, f"post {i} " + "y" * 150,
              worker.joined_at + i)
    history_len = len(m._history[body.tag_hex])
    start = len(m.hass.services.calls)
    _uplink(m, body, worker, "MLGCATCH1:0:", counter=1, packet_id=10)
    replies = [t for t in _downlink_texts(m, body, start)
               if t.startswith("MLGCATCHR1:")]
    assert len(replies) == 1
    reply = replies[0]
    assert len(reply.encode()) <= 608
    frames = [c for c in m.hass.services.calls[start:]
              if c[2]["text"].startswith("MLG2:")]
    assert len(frames) <= 16
    payload = json.loads(reply[len("MLGCATCHR1:"):])
    assert set(payload) == {"group_tag", "messages", "next_after_ts",
                            "next_after_id", "has_more"}
    assert payload["group_tag"] == body.tag_hex
    assert payload["has_more"] is True
    assert all("pre-join" not in msg["text"]
               for msg in payload["messages"])
    # Request not stored, not relayed as chat.
    assert len(m._history[body.tag_hex]) == history_len
    assert m.counters["locked_accepted"] == 0
    # Identical request again: not repeat-blocked, page 2 by cursor.
    start = len(m.hass.services.calls)
    _uplink(m, body, worker,
            f"MLGCATCH1:{payload['next_after_ts']}:"
            f"{payload['next_after_id']}", counter=2, packet_id=20)
    replies2 = [t for t in _downlink_texts(m, body, start)
                if t.startswith("MLGCATCHR1:")]
    assert len(replies2) == 1
    payload2 = json.loads(replies2[0][len("MLGCATCHR1:"):])
    first_ids = {msg["id"] for msg in payload["messages"]}
    assert not first_ids & {msg["id"] for msg in payload2["messages"]}
    # Malformed request drops whole: no reply, no filing.
    start = len(m.hass.services.calls)
    _uplink(m, body, worker, "MLGCATCH1:abc", counter=3, packet_id=30)
    assert _downlink_texts(m, body, start) == []
    assert len(m._history[body.tag_hex]) == history_len


def test_restricted_catchup_oversized_single_truncated_and_rate():
    m = _manager()
    body = _run(m.async_create_body(
        "root", "Fire", "Chief", is_admin=True, channel_slot=1))
    chief = next(iter(body.members.values()))
    _seed(m, body, chief.member_id, "z" * 608, chief.joined_at)
    start = len(m.hass.services.calls)
    _uplink(m, body, chief, "MLGCATCH1:0:", counter=1, packet_id=10)
    reply = [t for t in _downlink_texts(m, body, start)
             if t.startswith("MLGCATCHR1:")][0]
    assert len(reply.encode()) <= 608
    payload = json.loads(reply[len("MLGCATCHR1:"):])
    assert payload["messages"][0]["truncated"] is True
    assert payload["has_more"] is False
    # Rate limit: 6 replies per window, then silence.
    for i in range(const.CATCHUP_RATE_LIMIT - 1):
        _uplink(m, body, chief, "MLGCATCH1:0:", counter=10 + i,
                packet_id=100 + i * 20)
    start = len(m.hass.services.calls)
    _uplink(m, body, chief, "MLGCATCH1:0:", counter=99, packet_id=900)
    assert [t for t in _downlink_texts(m, body, start)
            if t.startswith("MLGCATCHR1:")] == []
    assert m.counters["catchup_rate_drops"] >= 1


def test_joined_floor_all_add_paths_and_legacy_migration():
    m = _manager()
    # Creator (body head) and private-chat members.
    body = _run(m.async_create_body(
        "root", "Fire", "Chief", is_admin=True, channel_slot=1))
    chief = next(iter(body.members.values()))
    assert chief.joined_epoch == body.epoch and chief.joined_at > 0
    priv = _run(m.async_create_private(
        "root", True, "Chat",
        [{"name": "Ann"}, {"name": "Ben"}], channel_slot=1))
    pgroup = m.groups[bytes.fromhex(priv["group_tag"])]
    assert all(x.joined_epoch == pgroup.epoch and x.joined_at > 0
               for x in pgroup.members.values())
    # Room creator.
    room = _run(m.async_create_room("root", True, body, "Room2"))
    # (root is not a member of body, so no creator member; add one)
    worker = _run(m.async_add_member(
        room, "Wanda", actor="root", is_admin=True))
    assert worker.joined_epoch == room.epoch
    # Legacy save without joined fields: conservative migration.
    data = body.to_dict()
    for member_data in data["members"]:
        member_data.pop("joined_at")
        member_data.pop("joined_epoch")
    before = int(time.time())
    restored = Group.from_dict(data)
    for x in restored.members.values():
        assert x.joined_epoch == restored.epoch
        assert before <= x.joined_at <= int(time.time())
    # Persisted form round-trips the floor unchanged.
    again = Group.from_dict(restored.to_dict())
    assert [(x.joined_at, x.joined_epoch)
            for x in again.members.values()] == \
        [(x.joined_at, x.joined_epoch)
         for x in restored.members.values()]


def test_break_glass_join_floor_notice_only():
    m = _manager()
    sa = _signup(m, "Alice")
    sb = _signup(m, "Bob", node=222)
    _auth(m, "add", "Alice", sa, target="Bob")
    acc = _auth(m, "accept", "Bob", sb, target="Alice")
    group = m.groups[bytes.fromhex(acc["chats"][0]["group_tag"])]
    alice = next(x for x in group.members.values() if x.name == "Alice")
    _seed(m, group, alice.member_id, "past secret", int(time.time()))
    _run(m.async_admin_break_glass_join(
        "root", True, group, "safety check"))
    admin = next(x for x in group.members.values()
                 if (x.user_id or "").startswith("admin:"))
    assert admin.joined_epoch == group.epoch
    records = _run(m._async_group_history_records(group, admin))
    texts = [r["text"] for r in records]
    assert "past secret" not in texts
    assert any("Admin joined this chat" in t for t in texts)


# ------------------------------------------------------------------- timers

def test_safety_timer_method_notifies_once():
    m = _manager()
    now = int(time.time())
    m.safety_checkins = {
        "alice": {"last_checkin_at": now - 7200,
                  "interval_seconds": 3600, "enabled": True,
                  "notified": False},
        "bob": {"last_checkin_at": now, "interval_seconds": 3600,
                "enabled": True, "notified": False},
        "carol": {"last_checkin_at": now - 7200,
                  "interval_seconds": 3600, "enabled": False,
                  "notified": False}}
    assert _run(m.async_check_safety_timers(now=now)) == 1
    assert _run(m.async_check_safety_timers(now=now)) == 0
    notes = [c for c in m.hass.services.calls
             if c[0] == "persistent_notification"]
    assert len(notes) == 1


def test_setup_entry_periodic_timers_and_unload_cleanup():
    m_hass = SimpleNamespace(
        services=_Services(), data={},
        bus=SimpleNamespace(async_fire=lambda *a: None,
                            async_listen=lambda *a: (lambda: None)))
    on_unload = []
    entry = SimpleNamespace(
        entry_id="e9",
        data={"transport_channel": 1, "transport_channels": [1],
              "public_channel": 0, "emergency_channel": 0,
              "fallback_channels": [3, 4, 5, 6, 7]},
        options={},
        async_on_unload=on_unload.append,
        add_update_listener=lambda cb: (lambda: None))
    ticks, cancelled = [], []

    def fake_tracker(hass, callback, interval):
        ticks.append((callback, interval.total_seconds()))
        return lambda: cancelled.append(interval.total_seconds())

    async def _noop(*a, **k):
        return None

    fake_http = types.ModuleType("meshtastic_locked_groups.http_views")
    fake_http.async_register_http_views = lambda hass, manager: None
    saved = (_pkg.async_track_time_interval,
             _pkg.async_restore_entity_customizations,
             _pkg.async_snapshot_entry,
             sys.modules.get("meshtastic_locked_groups.http_views"))
    _pkg.async_track_time_interval = fake_tracker
    _pkg.async_restore_entity_customizations = _noop
    _pkg.async_snapshot_entry = _noop
    sys.modules["meshtastic_locked_groups.http_views"] = fake_http
    try:
        assert _run(_pkg.async_setup_entry(m_hass, entry)) is True
        assert sorted(iv for _cb, iv in ticks) == [
            const.OUTBOX_RETRY_INTERVAL_SECONDS,
            const.SAFETY_TIMER_INTERVAL_SECONDS]
        manager = m_hass.data["meshtastic_locked_groups"]["e9"]
        now = int(time.time())
        manager.safety_checkins = {"alice": {
            "last_checkin_at": now - 7200, "interval_seconds": 3600,
            "enabled": True, "notified": False}}
        manager.outbox = [{"id": "o1", "text": "MLG2x", "slot": 1,
                           "attempts": 0, "created_at": 0,
                           "next_attempt_at": 0}]
        for callback, _iv in ticks:
            _run(callback())
        notes = [c for c in m_hass.services.calls
                 if c[0] == "persistent_notification"]
        assert len(notes) == 1  # safety tick notified, no save needed
        assert manager.outbox == []  # outbox tick retried and sent
        # Unload cleanup cancels both timers.
        for cancel in on_unload:
            cancel()
        assert sorted(cancelled) == [
            const.OUTBOX_RETRY_INTERVAL_SECONDS,
            const.SAFETY_TIMER_INTERVAL_SECONDS]
    finally:
        (_pkg.async_track_time_interval,
         _pkg.async_restore_entity_customizations,
         _pkg.async_snapshot_entry, old_http) = saved
        if old_http is None:
            sys.modules.pop("meshtastic_locked_groups.http_views", None)
        else:
            sys.modules["meshtastic_locked_groups.http_views"] = old_http


def test_outbox_retry_no_change_no_save():
    m = _manager()
    m.outbox = [{"id": "o1", "text": "MLG2x", "slot": 1, "attempts": 0,
                 "created_at": 0,
                 "next_attempt_at": time.time() + 3600}]
    saves = m._state_store.saves
    assert _run(m.async_retry_outbox()) == 0
    assert m._state_store.saves == saves


# -------------------------------------------------------------- SOS / plain

def test_sos_coalesce_per_sender_emergency_repeat_otherwise():
    m = _manager()
    _run(m.async_handle_upstream_event(
        _plain_event("SOS: trapped", packet_id=1, from_node=555)))
    assert len(m._history["channel_7"]) == 1
    assert m.counters["sos_received"] == 1
    calls = len(m.hass.services.calls)
    events = len(m._test_events)
    # Repeat SOS, different text, same sender: coalesced whole.
    _run(m.async_handle_upstream_event(
        _plain_event("SOS: still trapped, send help", packet_id=2,
                     from_node=555)))
    assert len(m._history["channel_7"]) == 1
    assert len(m.hass.services.calls) == calls
    assert len(m._test_events) == events
    assert m.counters["sos_coalesced_drops"] == 1
    assert m.counters["sos_received"] == 1
    # Another sender's SOS is its own first.
    _run(m.async_handle_upstream_event(
        _plain_event("SOS: me too", packet_id=3, from_node=556)))
    assert len(m._history["channel_7"]) == 2
    assert m.counters["sos_received"] == 2
    # Non-SOS emergency repeats still file (emergency repeat rule).
    _run(m.async_handle_upstream_event(
        _plain_event("EMERGENCY: flood", packet_id=4, from_node=555)))
    _run(m.async_handle_upstream_event(
        _plain_event("EMERGENCY: flood", packet_id=5, from_node=555)))
    texts = [r["text"] for r in m._history["channel_7"]]
    assert texts.count("flood") == 2


def test_plain_repeat_per_sender_only_not_wire():
    m = _manager()
    _run(m.async_handle_upstream_event(
        _plain_event("hello", packet_id=1, from_node=555)))
    wire = m.hass.services.calls[-1][2]["text"]
    assert wire == "Sam: hello"
    # Another sender sending the same relay wire text is not
    # blocked by the first sender's repeat key.
    _run(m.async_handle_upstream_event(
        _plain_event(wire, packet_id=2, from_node=556)))
    texts = [r["text"] for r in m._history["channel_7"]]
    assert texts == ["hello", "Sam: hello"]
    # Same sender + slot + text repeat still drops.
    _run(m.async_handle_upstream_event(
        _plain_event("hello", packet_id=3, from_node=555)))
    assert len(m._history["channel_7"]) == 2
    assert m.counters["plain_dedupe_drops"] >= 1
    assert not hasattr(m, "_plain_relayed_wire")


# ----------------------------------------------------------------- location

def test_location_expiry_scope_coords_and_admin_roster():
    m = _manager()
    sa = _signup(m, "Alice")
    sb = _signup(m, "Bob", node=222)
    sc = _signup(m, "Carol", node=333)
    _auth(m, "add", "Alice", sa, target="Bob")
    _auth(m, "accept", "Bob", sb, target="Alice")
    # Bob (contact + shared chat) and Carol (stranger) share.
    out = _auth(m, "loc_share", "Bob", sb, share=True,
                latitude=49.0, longitude=-57.0)
    assert out["shared"] is True
    assert out["location_expires_seconds"] == 3600
    assert out["expires_at"] > int(time.time())
    _auth(m, "loc_share", "Carol", sc, share=True,
          latitude=48.0, longitude=-56.0)
    poll = _auth(m, "loc_poll", "Alice", sa)
    names = {row["name"] for row in poll["roster"]}
    assert names == {"Alice", "Bob"}  # never everybody
    bob_row = next(r for r in poll["roster"] if r["name"] == "Bob")
    assert bob_row["location"]["latitude"] == 49.0
    # Expired location drops from poll and admin roster alike.
    m.roster["Bob"]["location"]["expires_at"] = int(time.time()) - 1
    poll = _auth(m, "loc_poll", "Alice", sa)
    bob_row = next(r for r in poll["roster"] if r["name"] == "Bob")
    assert bob_row["location"] is None
    admin_roster = m.me_payload("root", True)["roster"]
    assert next(r for r in admin_roster
                if r["name"] == "Bob")["location"] is None
    # Non-finite / non-numeric coords refused.
    for bad in (float("nan"), float("inf"), True, "49.0", None, 91):
        out = _auth(m, "loc_share", "Bob", sb, share=True,
                    latitude=bad, longitude=-57.0)
        assert "error" in out, bad
    assert features.valid_lat_lon(49, -57) == (49.0, -57.0)
    assert features.valid_lat_lon(float("nan"), 0) is None
    # Legacy roster row without expires_at expires by ts + 1h.
    roster = {"Ann": {"member_id": "Ann", "name": "Ann",
                      "last_seen": 1000,
                      "location": {"latitude": 49.0, "longitude": -57.0,
                                   "ts": 1000}}}
    assert features.roster_status(roster, now=4599)[0]["location"]
    assert features.roster_status(roster, now=4600)[0]["location"] is None
    # Poisoned stored coords never surface.
    roster["Ann"]["location"] = {"latitude": float("inf"),
                                 "longitude": 0, "ts": 1000,
                                 "expires_at": 99999}
    assert features.roster_status(roster, now=2000)[0]["location"] is None
