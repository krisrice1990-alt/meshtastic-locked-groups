import sys
import time
import types
from pathlib import Path

_pkg_dir = Path(__file__).parents[1] / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups import access, protocol  # noqa: E402
from meshtastic_locked_groups.models import Group, create_group  # noqa: E402


def test_role_permissions():
    assert access.role_can("head", "add_member")
    assert access.role_can("head", "create_room")
    assert access.role_can("head", "set_role")
    assert access.role_can("deputy", "rotate")
    assert not access.role_can("deputy", "set_role")
    assert not access.role_can("deputy", "create_room")
    assert not access.role_can("worker", "add_member")
    assert not access.role_can(None, "rotate")


def test_group_roles_and_body_roundtrip():
    room = create_group("Trail crew", body_name="Snowmobile Club")
    head = room.add_member("Head", user_id="u-head", role="head")
    room.add_member("Worker", user_id="u-worker")
    restored = Group.from_dict(room.to_dict())
    assert restored.body_id == room.body_id
    assert restored.body_name == "Snowmobile Club"
    assert restored.members[head.member_id].role == "head"
    assert restored.public_dict()["members"][0]["role"] == "head"
    assert "secret" not in str(restored.public_dict())


def test_application_walled_off_until_decided():
    state = access.AccessState()
    app = state.add_application(
        org_name="Rescue", head_name="Head", head_email="head@example.org",
        desired_username="rescue-head", proof="official email")
    assert app.status == "pending"
    assert app.group_tag == ""  # no group exists while pending
    app.created_at = int(time.time()) - access.APPLICATION_TTL - 1
    assert state.expire_applications() == 1
    assert app.status == "expired"


def test_reset_token_lifecycle():
    state = access.AccessState()
    raw = state.issue_reset_token("u1", now=1000)
    assert raw not in str(state.to_dict())  # hashed at rest
    assert state.consume_reset_token("wrong", now=1001) is None
    assert state.consume_reset_token(raw, now=1001) == "u1"
    assert state.consume_reset_token(raw, now=1002) is None  # single use
    raw2 = state.issue_reset_token("u1", now=1000)
    assert state.consume_reset_token(
        raw2, now=1000 + access.RESET_TOKEN_TTL + 1) is None  # expired
    # Issuing a new token kills the previous live one.
    first = state.issue_reset_token("u2", now=2000)
    state.issue_reset_token("u2", now=2001)
    assert state.consume_reset_token(first, now=2002) is None


def test_account_lookup_exact_only():
    state = access.AccessState()
    state.upsert_account("u1", username="TrailHead",
                         email="head@example.org")
    assert state.find_account("trailhead").user_id == "u1"
    assert state.find_account("HEAD@example.org").user_id == "u1"
    assert state.find_account("trail") is None
    assert state.find_account("nobody@example.org") is None


def test_private_request_accept_block_expiry():
    state = access.AccessState()
    req = state.add_private_request("u1", "u2")
    assert req is not None and req.status == "pending"
    assert state.add_private_request("u2", "u1") is None  # one per pair
    assert state.add_private_request("u1", "u1") is None
    state.block("u2", "u1")
    assert req.status == "declined"
    assert state.add_private_request("u1", "u2") is None  # blocked
    req2 = state.add_private_request("u3", "u4")
    req2.created_at = int(time.time()) - access.PRIVATE_REQUEST_TTL - 1
    assert state.expire_private_requests() == 1
    assert req2.status == "expired"


def test_private_chat_is_locked_group_of_two():
    group = create_group("Private chat", kind="private")
    a = group.add_member("A", user_id="u1")
    b = group.add_member("B", user_id="u2")
    text = protocol.seal_uplink(
        group_key=group.group_key, member_secret=a.secret,
        group_tag=group.tag, member_id=a.member_id, epoch=group.epoch,
        counter=1, text="pulled over at the crossing")
    envelope = protocol.parse(text)
    assert protocol.open_uplink(
        envelope, group_key=group.group_key, member_secret=a.secret)
    try:
        protocol.open_uplink(envelope, group_key=group.group_key,
                             member_secret=b.secret)
    except protocol.ProtocolError:
        pass
    else:
        raise AssertionError("other member must not open the uplink")


def test_audit_records_and_bounds():
    state = access.AccessState()
    state.audit.record(actor="u-head", action="add_member", target="3",
                       body_id="body1", source="1.2.3.4")
    state.audit.record(actor="u-admin", action="application_approved",
                       target="app1", body_id="body1")
    assert len(state.audit.for_body("body1")) == 2
    assert state.audit.for_body("other") == []
    for i in range(access.AUDIT_MAX + 10):
        state.audit.record(actor="u", action="x", target=str(i))
    assert len(state.audit.entries) == access.AUDIT_MAX


def test_bot_check_time_trap_and_honeypot():
    state = access.AccessState()
    token = state.issue_form_token(now=1000)
    assert not state.check_form_token(token, now=1001)   # too fast: bot
    assert state.check_form_token(token, now=1010)       # human pace
    assert not state.check_form_token(token, honeypot="spam", now=1010)
    assert not state.check_form_token("1000.forged", now=1010)
    assert not state.check_form_token(token, now=1000 + 7200)  # stale


def test_rate_limiter():
    limiter = access.RateLimiter()
    assert all(limiter.allow("k", 3, 60, now=100 + i) for i in range(3))
    assert not limiter.allow("k", 3, 60, now=104)
    assert limiter.allow("k", 3, 60, now=200)  # window passed


def test_mfa_reset_needs_head_and_admin():
    req = access.MfaResetRequest(id="r1", user_id="u1", body_id="b1")
    assert not req.ready
    req.head_confirmed_by = "u-head"
    assert not req.ready
    req.admin_approved_by = "u-admin"
    assert req.ready


def test_access_state_serialization_roundtrip():
    state = access.AccessState()
    state.upsert_account("u1", username="head", email="h@example.org")
    state.add_application(org_name="Club", head_name="H",
                          head_email="h@example.org",
                          desired_username="club-head")
    state.issue_reset_token("u1")
    state.block("u1", "u2")
    state.audit.record(actor="u1", action="login_relevant")
    restored = access.AccessState.from_dict(state.to_dict())
    assert restored.find_account("head").user_id == "u1"
    assert len(restored.applications) == 1
    assert restored.is_blocked("u1", "u2")
    assert restored.audit.entries[0]["action"] == "login_relevant"
    assert restored.form_secret == state.form_secret


def test_private_requests_direction_and_other_name():
    state = access.AccessState()
    state.upsert_account("u1", username="sam", email="sam@example.org",
                         display_name="Sam Trail")
    state.upsert_account("u2", username="jo", email="jo@example.org")
    req = state.add_private_request("u1", "u2")
    assert req is not None

    incoming = state.private_requests_for("u2")
    assert len(incoming) == 1
    item = incoming[0]
    # Existing fields kept for older clients.
    assert item["id"] == req.id
    assert item["from_user_id"] == "u1"
    assert item["to_user_id"] == "u2"
    assert item["status"] == "pending"
    assert item["created_at"] == req.created_at
    assert item["group_tag"] == ""
    # New fields: direction + the other party (the sender).
    assert item["direction"] == "incoming"
    assert item["display_name"] == "Sam Trail"
    assert item["username"] == "sam"
    assert "email" not in item
    assert "sam@example.org" not in str(item)

    outgoing = state.private_requests_for("u1")
    assert len(outgoing) == 1
    assert outgoing[0]["direction"] == "outgoing"
    # Display name falls back to username when none is set.
    assert outgoing[0]["display_name"] == "jo"
    assert outgoing[0]["username"] == "jo"
    assert "email" not in outgoing[0]
    assert "jo@example.org" not in str(outgoing[0])

    # A non-party sees nothing.
    assert state.private_requests_for("u-stranger") == []
    assert state.private_requests_for("") == []


def test_private_requests_name_empty_without_account():
    state = access.AccessState()
    state.upsert_account("u1", username="sam", email="sam@example.org")
    # u2 has no account record at all.
    assert state.add_private_request("u1", "u2") is not None
    outgoing = state.private_requests_for("u1")
    assert outgoing[0]["direction"] == "outgoing"
    assert outgoing[0]["display_name"] == ""
    assert outgoing[0]["username"] == ""
    incoming = state.private_requests_for("u2")
    assert incoming[0]["direction"] == "incoming"
    assert incoming[0]["display_name"] == "sam"
    assert incoming[0]["username"] == "sam"
