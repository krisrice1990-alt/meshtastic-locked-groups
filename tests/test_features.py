"""Feature-module tests: features.py is pure Python (no HA imports,
injected signer/verifier and clocks), imported via the package stub
like test_access.py / test_backup.py."""
import hashlib
import hmac
import sys
import types
from pathlib import Path

import pytest

_pkg_dir = Path(__file__).parents[1] / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups import features  # noqa: E402


def _msg(mid, ts, text="hi", **kw):
    return {"id": mid, "ts": ts, "text": text, **kw}


# ---------------------------------------------------------------- catch-up

def test_catchup_oldest_first_cursor_and_paging():
    messages = [_msg("c", 30), _msg("a", 10), _msg("b", 20)]
    page = features.select_catchup(messages, limit=2)
    assert [m["id"] for m in page.messages] == ["a", "b"]
    assert page.has_more and page.truncated
    assert page.total_available == 3
    assert (page.next_after_ts, page.next_after_id) == (20, "b")
    rest = features.select_catchup(
        messages, after_ts=page.next_after_ts,
        after_id=page.next_after_id, limit=2)
    assert [m["id"] for m in rest.messages] == ["c"]
    assert not rest.has_more


def test_catchup_cap_is_clamped_and_dedupes():
    messages = [_msg(f"m{i}", i) for i in range(300)]
    messages.append(_msg("m0", 0, text="duplicate"))
    page = features.select_catchup(messages, limit=10_000)
    assert len(page.messages) == features.MAX_CATCHUP_LIMIT
    assert page.total_available == 300
    assert features.select_catchup(messages, limit=0).messages[0]["id"] == "m0"
    assert len(features.select_catchup(messages, limit=0).messages) == 1


def test_catchup_byte_cap_exclusions_and_oversized_first():
    messages = [_msg("a", 1, "x" * 10), _msg("b", 2, "y" * 10),
                _msg("c", 3, "z" * 10)]
    page = features.select_catchup(messages, max_bytes=20)
    assert [m["id"] for m in page.messages] == ["a", "b"]
    assert page.has_more
    # One oversized first message still goes, so paging cannot deadlock.
    page = features.select_catchup(messages, max_bytes=5)
    assert [m["id"] for m in page.messages] == ["a"]
    page = features.select_catchup(
        messages, exclude_ids={"a"}, exclude_sender_id=7)
    assert [m["id"] for m in page.messages] == ["b", "c"]
    own = [_msg("a", 1, sender_id=7), _msg("b", 2, sender_id=8)]
    page = features.select_catchup(own, exclude_sender_id=7)
    assert [m["id"] for m in page.messages] == ["b"]
    # Inputs are not mutated.
    assert messages[0] == _msg("a", 1, "x" * 10)


# ------------------------------------------------------------ signed receipt

_KEY = b"test-signing-key-not-a-real-secret"


def _sign(data):
    return hmac.new(_KEY, data, hashlib.sha256).digest()


def _verify(signature, data):
    return hmac.compare_digest(signature, _sign(data))


def _receipt(**kw):
    args = dict(group_tag="abcd1234", message_id="m1", member_id=3,
                status="read", signer=_sign, ts=1000)
    args.update(kw)
    return features.make_signed_receipt(**args)


def test_receipt_make_verify_round_trip_and_payload_stable():
    receipt = _receipt()
    assert receipt["status"] == "read" and receipt["signature"]
    assert features.verify_signed_receipt(receipt, _verify)
    # Canonical payload: field order in the dict does not matter.
    shuffled = dict(reversed(list(receipt.items())))
    assert features.receipt_payload(shuffled) == \
        features.receipt_payload(receipt)
    assert features.receipt_payload(receipt).startswith(b"mlg2/receipt\x00")


def test_receipt_tamper_and_malformed_rejected():
    receipt = _receipt()
    for field, value in (("status", "delivered"), ("member_id", 4),
                         ("message_id", "m2"), ("ts", 1001),
                         ("group_tag", "ffff0000")):
        forged = {**receipt, field: value}
        assert not features.verify_signed_receipt(forged, _verify), field
    assert not features.verify_signed_receipt(
        {**receipt, "signature": "!!!not-base64"}, _verify)
    assert not features.verify_signed_receipt(
        {**receipt, "signature": ""}, _verify)
    assert not features.verify_signed_receipt(None, _verify)
    assert not features.verify_signed_receipt(
        receipt, lambda sig, data: (_ for _ in ()).throw(RuntimeError()))
    with pytest.raises(ValueError):
        _receipt(status="seen")
    with pytest.raises(ValueError):
        _receipt(member_id=-1)


# ------------------------------------------------------------ reaction/quote

def test_reaction_round_trip_and_rejects():
    wire = features.encode_reaction("m-1_2", "👍")
    assert wire == "react:m-1_2:👍"
    assert features.parse_reaction(wire) == features.Reaction("m-1_2", "👍")
    assert features.parse_reaction("hello 👍") is None
    assert features.parse_reaction("react:bad id:👍") is None
    assert features.parse_reaction("react:m1:") is None
    assert features.parse_reaction("react:m1:two words") is None
    with pytest.raises(ValueError):
        features.encode_reaction("m1", "a:b")
    with pytest.raises(ValueError):
        features.encode_reaction("", "👍")


def test_quote_round_trip_with_colons_newlines_unicode():
    wire = features.encode_quote("m1", "meet at 6:30\nbring: rope 🪢",
                                 "ok: see you\nthere")
    parsed = features.parse_quote(wire)
    assert parsed.target_id == "m1"
    assert parsed.quoted == "meet at 6:30\nbring: rope 🪢"
    assert parsed.text == "ok: see you\nthere"
    assert len(wire.encode()) <= features.MAX_LOCKED_TEXT_BYTES


def test_quote_truncates_snippet_and_caps_total():
    wire = features.encode_quote("m1", "q" * 500, "reply")
    parsed = features.parse_quote(wire)
    assert len(parsed.quoted) == 80 and parsed.text == "reply"
    with pytest.raises(ValueError):
        features.encode_quote("m1", "q", "r" * 700)
    with pytest.raises(ValueError):
        features.encode_quote("m1", "q", "   ")
    assert features.parse_quote("quote:m1:notanumber:hi") is None
    assert features.parse_quote("quote:m1:999:short") is None
    assert features.parse_quote("just chatting") is None


# ------------------------------------------------------------- relay blocklist

def test_blocklist_bare_ids_dicts_and_expiry():
    blocklist = [42, {"node_id": 99, "reason": "spam"},
                 {"member_id": 5, "expires_at": 500},
                 {"name": "Kris"}]
    assert features.is_relay_blocked(blocklist=blocklist, node_id=42, now=100)
    decision = features.relay_blocklist_check(
        blocklist=blocklist, node_id=99, now=100)
    assert decision.blocked and decision.reason == "spam"
    assert features.is_relay_blocked(
        blocklist=blocklist, member_id=5, now=100)
    # Expired entry no longer blocks; name-only entry never blocks.
    assert not features.is_relay_blocked(
        blocklist=blocklist, member_id=5, now=500)
    assert not features.is_relay_blocked(
        blocklist=blocklist, node_id=1, member_id=2, user_id="Kris", now=100)
    assert not features.is_relay_blocked(blocklist=[], node_id=42, now=100)
    assert not features.is_relay_blocked(blocklist=blocklist, now=100)


# ------------------------------------------------------- location poll/roster

def test_location_poll_and_response_round_trip():
    assert features.parse_location_poll(
        features.encode_location_poll("p1")) == features.LocationPoll("p1")
    wire = features.encode_location_poll("p2", expires_at=2000)
    assert features.parse_location_poll(wire, now=1000).expires_at == 2000
    assert features.parse_location_poll(wire, now=2000) is None  # stale
    assert features.parse_location_poll("where are you?") is None

    wire = features.encode_location_response(
        "p1", 49.1234567, -57.5, accuracy_m=12.4, ts=1500)
    parsed = features.parse_location_response(wire)
    assert parsed.poll_id == "p1"
    assert parsed.latitude == pytest.approx(49.123457)
    assert parsed.longitude == pytest.approx(-57.5)
    assert parsed.accuracy_m == 12 and parsed.ts == 1500
    assert features.parse_location_response("loc:p1:91,0") is None
    assert features.parse_location_response("loc:p1:0,-181") is None
    with pytest.raises(ValueError):
        features.encode_location_response("p1", 91, 0)


def test_roster_last_seen_status_and_immutability():
    roster = features.update_roster({}, 1, now=1000, name="Ann")
    roster = features.update_roster(
        roster, 2, now=900, name="Bo",
        location=features.LocationResponse("p1", 49.0, -57.0, 10, 900))
    before = {k: dict(v) for k, v in roster.items()}
    roster2 = features.update_roster(roster, 1, now=2000)
    assert roster == before  # input not mutated
    assert roster2["1"]["last_seen"] == 2000
    assert roster2["1"]["name"] == "Ann"  # kept when not re-supplied

    rows = features.roster_status(
        roster2, now=2100, stale_after_seconds=3600, member_ids=[1, 2, 3])
    assert [(r["member_id"], r["status"]) for r in rows] == [
        (1, "online"), (2, "online"), (3, "never")]
    rows = features.roster_status(roster2, now=99999, member_ids=[1, 2, 3])
    assert [r["status"] for r in rows] == ["stale", "stale", "never"]
    # Shared location expired after an hour: never shown stale.
    assert rows[1]["location"] is None
    fresh = features.roster_status(roster2, now=900 + 3599)
    assert fresh[1]["location"]["latitude"] == 49.0
    assert fresh[1]["location"]["expires_at"] == 900 + 3600
    assert rows[2]["age_seconds"] is None


# ------------------------------------------------------------- HA command gate

def test_ha_command_admin_allowlisted_ok():
    result = features.validate_ha_command(
        "ha:light.turn_on:light.kitchen:{\"brightness\": 128}",
        is_admin=True)
    assert result.ok and result.errors == ()
    assert (result.domain, result.service, result.entity_id) == (
        "light", "turn_on", "light.kitchen")
    assert result.data == {"brightness": 128}
    result = features.validate_ha_command(
        {"domain": "scene", "service": "turn_on",
         "entity_id": "scene.movie_night"}, is_admin=True)
    assert result.ok


def test_ha_command_non_admin_and_denied_domains():
    command = {"domain": "light", "service": "turn_on",
               "entity_id": "light.kitchen"}
    result = features.validate_ha_command(command, is_admin=False)
    assert not result.ok and "admin only" in result.errors
    for domain, service, entity in (
            ("shell_command", "run", "shell_command.run"),
            ("lock", "unlock", "lock.front_door"),
            ("alarm_control_panel", "alarm_disarm",
             "alarm_control_panel.home"),
            ("cover", "open_cover", "cover.garage"),
            ("script", "turn_on", "script.evil"),
            ("homeassistant", "restart", "homeassistant.restart")):
        result = features.validate_ha_command(
            {"domain": domain, "service": service, "entity_id": entity},
            is_admin=True,
            # Even a custom allowlist naming them cannot widen the gate.
            allowlist={domain: {service}})
        assert not result.ok, domain


def test_ha_command_allowlist_entity_and_data_validation():
    # Service not on the default allowlist for its domain.
    assert not features.validate_ha_command(
        {"domain": "light", "service": "explode",
         "entity_id": "light.kitchen"}, is_admin=True).ok
    # Entity must belong to the service domain.
    assert not features.validate_ha_command(
        {"domain": "light", "service": "turn_on",
         "entity_id": "lock.front_door"}, is_admin=True).ok
    assert not features.validate_ha_command(
        {"domain": "light", "service": "turn_on",
         "entity_id": "not an entity"}, is_admin=True).ok
    # Out-of-range / oversized service data.
    assert not features.validate_ha_command(
        {"domain": "light", "service": "turn_on",
         "entity_id": "light.kitchen",
         "data": {"brightness": 9999}}, is_admin=True).ok
    assert not features.validate_ha_command(
        {"domain": "light", "service": "turn_on",
         "entity_id": "light.kitchen",
         "data": {"x": "y" * 500}}, is_admin=True).ok
    # Data may not redirect the call at another entity.
    assert not features.validate_ha_command(
        {"domain": "light", "service": "turn_on",
         "entity_id": "light.kitchen",
         "data": {"entity_id": "lock.front_door"}}, is_admin=True).ok
    # Ordinary chat / malformed text is not a command.
    assert features.parse_ha_command("turn the light on") is None
    assert not features.validate_ha_command("hello", is_admin=True).ok
    # A narrower custom allowlist replaces the default.
    assert not features.validate_ha_command(
        {"domain": "light", "service": "turn_on",
         "entity_id": "light.kitchen"}, is_admin=True,
        allowlist={"switch": {"turn_on"}}).ok


# ---------------------------------------------------------------------- SOS

def test_sos_encode_parse_round_trip():
    assert features.parse_sos(features.encode_sos()) == features.Sos()
    wire = features.encode_sos("stuck on the ice",
                               latitude=49.1, longitude=-57.2)
    parsed = features.parse_sos(wire)
    assert parsed.text == "stuck on the ice"
    assert parsed.latitude == pytest.approx(49.1)
    assert parsed.longitude == pytest.approx(-57.2)
    assert features.parse_sos("sos: need help").text == "need help"
    assert features.parse_sos("MAYDAY - taking on water").text == \
        "taking on water"
    assert len(wire.encode()) <= features.MAX_PUBLIC_TEXT_BYTES
    with pytest.raises(ValueError):
        features.encode_sos("x" * 300)
    with pytest.raises(ValueError):
        features.encode_sos(latitude=91, longitude=0)


def test_sos_rejects_lookalikes():
    assert features.parse_sos("sossage for supper") is None
    assert features.parse_sos("we said SOS earlier") is None
    assert features.parse_sos("EMERGENCY: storm warning") is None
    assert features.parse_sos("SOS @91,0: bad coords") is None
    assert features.parse_sos("") is None
    assert features.parse_sos(None) is None


# ---------------------------------------------------------- safety check-in

def test_checkin_status_windows():
    kwargs = dict(interval_seconds=3600, grace_seconds=600)
    assert features.checkin_status(0, now=3599, **kwargs).status == "ok"
    assert features.checkin_status(0, now=3600, **kwargs).status == "due"
    overdue = features.checkin_status(0, now=4500, **kwargs)
    assert overdue.status == "overdue"
    assert overdue.due_at == 3600 and overdue.overdue_by_seconds == 300
    assert features.checkin_status(None, now=99999, **kwargs).status == "never"
    with pytest.raises(ValueError):
        features.checkin_status(0, now=0, interval_seconds=0)


def test_overdue_checkins_sorted_and_overrides():
    overdue = features.overdue_checkins(
        {1: 0, 2: 1000, 3: 99999}, now=10000,
        interval_seconds=3600, grace_seconds=0)
    assert [s.member_id for s in overdue] == [1, 2]  # most overdue first
    rows = [
        {"member_id": 1, "last_checkin_at": 0, "enabled": False},
        {"member_id": 2, "last_checkin_at": 0,
         "interval_seconds": 999999},
        {"member_id": 3, "last_checkin_at": None},
        {"member_id": 4, "last_checkin_at": 0},
    ]
    overdue = features.overdue_checkins(rows, now=10000,
                                        interval_seconds=3600)
    assert [s.member_id for s in overdue] == [4]


# -------------------------------------------------------------------- outbox

def test_retry_backoff_curve_cap_and_deterministic_jitter():
    assert features.retry_backoff_seconds(0) == 0
    assert [features.retry_backoff_seconds(n) for n in (1, 2, 3, 4)] == \
        [30, 60, 120, 240]
    assert features.retry_backoff_seconds(100) == 3600  # capped
    jittered = features.retry_backoff_seconds(2, jitter_key="outbox-1")
    assert jittered == features.retry_backoff_seconds(2, jitter_key="outbox-1")
    assert 45 <= jittered <= 75  # +/-25% of 60
    assert features.next_retry_at(now=1000, attempt=1) == 1030
    with pytest.raises(ValueError):
        features.retry_backoff_seconds(1, base_seconds=0)


def test_outbox_schedule_retry_and_dead():
    entry = {"id": "o1", "status": "pending", "attempts": 0,
             "created_at": 900}
    failed = features.schedule_outbox_retry(entry, now=1000)
    assert entry["attempts"] == 0  # input not mutated
    assert failed["attempts"] == 1 and failed["status"] == "pending"
    assert 1022 <= failed["next_attempt_at"] <= 1038  # 30s +/- jitter
    dead = features.schedule_outbox_retry(
        {"id": "o2", "attempts": 7}, now=1000, max_attempts=8)
    assert dead["status"] == "dead" and dead["next_attempt_at"] is None


def test_outbox_due_filtering_and_order():
    entries = [
        {"id": "later", "status": "pending", "next_attempt_at": 5000},
        {"id": "sent", "status": "sent"},
        {"id": "dead", "status": "dead"},
        {"id": "exhausted", "status": "pending", "attempts": 8},
        {"id": "normal", "status": "pending", "next_attempt_at": 900,
         "created_at": 100},
        {"id": "urgent", "status": "failed", "next_attempt_at": 950,
         "priority": 5, "created_at": 200},
        {"id": "fresh", "created_at": 300},
    ]
    due = features.outbox_due(entries, now=1000)
    assert [e["id"] for e in due] == ["urgent", "fresh", "normal"]
    assert [e["id"] for e in features.outbox_due(
        entries, now=1000, limit=1)] == ["urgent"]
    due[0]["status"] = "mutated"
    assert entries[5]["status"] == "failed"  # copies, not aliases
