import sys
import time
import types
from pathlib import Path

_pkg_dir = Path(__file__).parents[1] / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups import access, protocol  # noqa: E402
from meshtastic_locked_groups.models import (
    Group, create_group, fallback_rebroadcast)  # noqa: E402


def test_role_permissions():
    assert access.role_can("head", "add_member")
    assert access.role_can("head", "create_room")
    assert access.role_can("head", "set_role")
    assert access.role_can("deputy", "rotate")
    assert not access.role_can("deputy", "provision")
    assert not access.role_can("deputy", "reset_worker_password")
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
                         email="head@example.org",
                         username_verified=True, email_verified=True)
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
    state.upsert_account("u1", username="head", email="h@example.org",
                         username_verified=True, email_verified=True)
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


def test_private_requests_direction_and_display_name():
    state = access.AccessState()
    state.upsert_account("u1", username="alice", email="a@example.org",
                         display_name="Alice A", username_verified=True,
                         email_verified=True)
    state.upsert_account("u2", username="bob", email="b@example.org",
                         display_name="Bob B", username_verified=True,
                         email_verified=True)
    req = state.add_private_request("u1", "u2")
    incoming = state.private_requests_for("u2")
    outgoing = state.private_requests_for("u1")
    assert incoming[0]["direction"] == "incoming"
    assert incoming[0]["display_name"] == "Alice A"
    assert incoming[0]["other_username"] == "alice"
    # App 1.27 reads plain "username" (other party) + display_name.
    assert incoming[0]["username"] == "alice"
    assert outgoing[0]["username"] == "bob"
    assert incoming[0]["from_display_name"] == "Alice A"
    assert incoming[0]["to_display_name"] == "Bob B"
    assert outgoing[0]["from_display_name"] == "Alice A"
    assert outgoing[0]["to_display_name"] == "Bob B"
    assert outgoing[0]["direction"] == "outgoing"
    assert outgoing[0]["display_name"] == "Bob B"
    assert incoming[0]["id"] == req.id == outgoing[0]["id"]
    # The other side's email is never exposed.
    assert "a@example.org" not in str(incoming)
    assert "b@example.org" not in str(outgoing)
    assert state.private_requests_for("u3") == []


def test_account_lookup_cannot_be_claimed_by_another():
    state = access.AccessState()
    state.upsert_account("u1", username="alice", email="a@example.org",
                         username_verified=True, email_verified=True)
    assert state.account_conflict("u2", username="ALICE")
    assert state.account_conflict("u2", email="A@example.org")
    assert state.account_conflict("u2", username="x", email="a@example.org")
    assert not state.account_conflict("u1", username="alice",
                                      email="a@example.org")
    assert not state.account_conflict("u2", username="bob",
                                      email="b@example.org")
    assert not state.account_conflict("u2")


def test_mfa_requests_visibility():
    state = access.AccessState()
    state.upsert_account("u1", username="worker1", display_name="Worker One")
    state.mfa_requests["r1"] = access.MfaResetRequest(
        id="r1", user_id="u1", body_id="body1")
    state.mfa_requests["r2"] = access.MfaResetRequest(
        id="r2", user_id="u9", body_id="body2", status="done")
    assert [r["id"] for r in state.mfa_requests_for("admin", True, set())] == ["r1"]
    assert state.mfa_requests_for("admin", True, set())[0]["display_name"] == "Worker One"
    assert [r["id"] for r in state.mfa_requests_for("head", False, {"body1"})] == ["r1"]
    assert state.mfa_requests_for("head", False, {"other"}) == []
    assert [r["id"] for r in state.mfa_requests_for("u1", False, set())] == ["r1"]
    assert state.mfa_requests_for("stranger", False, set()) == []


def test_audit_for_bodies():
    state = access.AccessState()
    state.audit.record(actor="h", action="x", body_id="b1")
    state.audit.record(actor="h", action="y", body_id="b2")
    state.audit.record(actor="h", action="z", body_id="b3")
    assert [e["action"] for e in state.audit.for_bodies({"b1", "b3"})] == ["x", "z"]


def test_bundle_shown_once_then_reissue_only():
    group = create_group("Crew")
    head = group.add_member("Head", user_id="u-head", role="head")
    bundle = group.claim_bundle(head, "u-admin")
    assert bundle and bundle["member_id"] == head.member_id
    assert group.claim_bundle(head, "u-admin") is None  # repeat denied
    assert group.claim_bundle(head, "u-head") is None
    reissued = group.claim_bundle(head, "u-admin", reissue=True)
    assert reissued and reissued["member_id"] == head.member_id
    restored = Group.from_dict(group.to_dict())
    assert restored.members[head.member_id].bundle_shown_at
    assert restored.claim_bundle(
        restored.members[head.member_id], "u-admin") is None


def test_fallback_emergency_unverified_not_trusted():
    kind, wire = fallback_rebroadcast(
        "emergency", "bridge out", "Rescue1", verified=False)
    assert kind == "public"
    assert wire.startswith("UNVERIFIED emergency claim from Rescue1:")
    assert not wire.upper().startswith("EMERGENCY:")
    kind, wire = fallback_rebroadcast(
        "emergency", "bridge out", "Rescue1", verified=True)
    assert kind == "emergency" and wire.startswith("EMERGENCY: Rescue1:")
    kind, wire = fallback_rebroadcast("public", "hi", "Sam", verified=False)
    assert (kind, wire) == ("public", "Sam: hi")


def test_unverified_contact_not_findable_until_proven():
    state = access.AccessState()
    # Squatter claims someone else's email/username, unverified.
    state.upsert_account("u-squat", username="alice",
                         email="alice@example.org")
    assert state.find_account("alice") is None
    assert state.find_account("alice@example.org") is None
    assert not state.account_conflict("u-real", username="alice",
                                      email="alice@example.org")
    # Real owner verifies username (HA login match): squatter cleared.
    state.upsert_account("u-real", username="alice",
                         username_verified=True)
    assert state.find_account("alice").user_id == "u-real"
    assert state.accounts["u-squat"].username == ""
    # Email: pending until token entered; token bound + single-use.
    state.upsert_account("u-real", email="alice@example.org")
    assert state.find_account("alice@example.org") is None
    raw = state.issue_email_verify_token("u-real", "alice@example.org",
                                         now=1000)
    assert raw not in str(state.to_dict())
    assert state.verify_email_token("wrong", now=1001) is None
    # A password-purpose consume must not burn the verify token.
    assert state.consume_reset_token(raw, now=1001) is None
    assert state.verify_email_token(raw, now=1002) == "u-real"
    assert state.find_account("alice@example.org").user_id == "u-real"
    assert state.verify_email_token(raw, now=1003) is None
    # Squatter's pending claim on the now-verified email was cleared.
    assert state.accounts["u-squat"].pending_email == ""
    # Expired verify token proves nothing.
    state.upsert_account("u2", email="b@example.org")
    raw2 = state.issue_email_verify_token("u2", "b@example.org", now=1000)
    assert state.verify_email_token(
        raw2, now=1000 + access.RESET_TOKEN_TTL + 1) is None
    assert state.find_account("b@example.org") is None


def test_reset_token_peek_does_not_consume():
    state = access.AccessState()
    raw = state.issue_reset_token("u1", now=1000)
    peeked = state.peek_token(raw, "password", now=1001)
    assert peeked is not None and peeked.user_id == "u1"
    assert state.peek_token(raw, "email_verify", now=1001) is None
    # Failed password change leaves token live; success consumes.
    assert state.consume_token(raw, "password", now=1002) == "u1"
    assert state.peek_token(raw, "password", now=1003) is None


def test_application_duplicate_blocked_at_submit():
    state = access.AccessState()
    state.add_application(org_name="Club", head_name="H",
                          head_email="h@example.org",
                          desired_username="club-head")
    assert state.application_blocked(head_email="other@example.org",
                                     desired_username="CLUB-HEAD")
    assert state.application_blocked(head_email="H@example.org",
                                     desired_username="someone-else")
    assert not state.application_blocked(head_email="x@example.org",
                                         desired_username="new-head")
    state.upsert_account("u1", username="taken", username_verified=True)
    assert state.application_blocked(head_email="y@example.org",
                                     desired_username="taken")


def test_mfa_two_person_and_expiry():
    req = access.MfaResetRequest(id="r1", user_id="u1", body_id="b1")
    req.head_confirmed_by = "u1"  # requester cannot confirm own
    req.admin_approved_by = "u-admin"
    assert not req.ready
    req.head_confirmed_by = "u-admin"  # same person both stages
    assert not req.ready
    req.head_confirmed_by = "u-head"
    assert req.ready
    state = access.AccessState()
    old = access.MfaResetRequest(id="r2", user_id="u2")
    old.created_at = int(time.time()) - access.MFA_REQUEST_TTL - 1
    state.mfa_requests["r2"] = old
    assert state.pending_mfa_for("u2") is None
    assert old.status == "expired"
    assert state.mfa_requests_for("admin", True, set()) == []


def test_form_token_single_use():
    state = access.AccessState()
    token = state.issue_form_token(now=1000)
    assert state.check_form_token(token, now=1010)
    assert not state.check_form_token(token, now=1020)  # replay
    token2 = state.issue_form_token(now=2000)
    assert not state.check_form_token(
        token2, now=2000 + access.FORM_TOKEN_TTL + 10)


def test_block_marks_accepted_request_blocked():
    state = access.AccessState()
    req = state.add_private_request("u1", "u2")
    req.status = "accepted"
    req.group_tag = "abcd"
    state.block("u1", "u2")
    assert req.status == "blocked"


def test_head_cannot_plant_verified_contact_on_victim():
    # Chain 1: head adds victim with an email the head controls.
    # Head-set email is not recovery-verified, so the victim's
    # recovery token can never route to the head.
    username_verified, email_verified = (
        access.add_member_contact_verification(
            is_admin=False, username="victim",
            email="head-controlled@example.org",
            target_ha_username="victim"))
    assert username_verified       # matches victim's real login
    assert not email_verified      # head say-so proves nothing
    state = access.AccessState()
    state.upsert_account("u-victim", username="victim",
                         email="head-controlled@example.org",
                         username_verified=username_verified,
                         email_verified=email_verified)
    assert state.find_account("head-controlled@example.org") is None
    assert state.accounts["u-victim"].pending_email == \
        "head-controlled@example.org"
    assert state.accounts["u-victim"].email == ""
    # Deputy entry: same, neither verified by say-so.
    assert access.add_member_contact_verification(
        is_admin=False, username="someone-else",
        email="x@example.org", target_ha_username="victim") == (False, False)
    # Admin-set email may stay verified; username still must match
    # the target's actual HA login even for an admin.
    assert access.add_member_contact_verification(
        is_admin=True, username="victim", email="v@example.org",
        target_ha_username="victim") == (True, True)
    assert access.add_member_contact_verification(
        is_admin=True, username="not-the-login", email="v@example.org",
        target_ha_username="victim") == (False, True)
    # No known HA login username: username never verifies.
    assert access.add_member_contact_verification(
        is_admin=True, username="victim", target_ha_username="") == \
        (False, False)


def test_head_cannot_register_victim_login_username():
    # Chain 2: head registers victim's HA login username on the
    # head's own account.  It does not match the head's login, so
    # it is unverified and not findable; password-set additionally
    # uses only the credential username (wiring test).
    username_verified, _ = access.add_member_contact_verification(
        is_admin=False, username="victim", email="",
        target_ha_username="head-login")
    assert not username_verified
    state = access.AccessState()
    state.upsert_account("u-head", username="victim",
                         username_verified=username_verified)
    assert state.find_account("victim") is None
    # Unverified re-entry cannot downgrade a verified username.
    state.upsert_account("u-real", username="real-login",
                         username_verified=True)
    state.upsert_account("u-real", username="planted",
                         username_verified=False)
    assert state.find_account("real-login").user_id == "u-real"
    assert state.find_account("planted") is None


def test_form_tokens_same_second_do_not_collide():
    state = access.AccessState()
    first = state.issue_form_token(now=1000)
    second = state.issue_form_token(now=1000)
    assert first != second
    assert state.check_form_token(first, now=1010)
    assert state.check_form_token(second, now=1010)
    assert not state.check_form_token(first, now=1011)  # still single-use


def test_private_requests_pushed_031_shape_superset():
    # Pushed v0.3.1 (f3fb0e4) fields must all still be present.
    state = access.AccessState()
    state.upsert_account("u1", username="sam", email="sam@example.org",
                         display_name="Sam Trail")
    assert state.add_private_request("u1", "u2") is not None
    outgoing = state.private_requests_for("u1")[0]
    for field in ("id", "from_user_id", "to_user_id", "status",
                  "created_at", "group_tag", "direction",
                  "display_name", "username"):
        assert field in outgoing
    assert outgoing["display_name"] == ""   # u2 has no account record
    assert outgoing["username"] == ""
    assert "email" not in outgoing
    incoming = state.private_requests_for("u2")[0]
    assert incoming["direction"] == "incoming"
    assert incoming["display_name"] == "Sam Trail"
    assert incoming["username"] == "sam"
    assert state.private_requests_for("") == []
    assert state.private_requests_for("u-stranger") == []


def test_presence_relay_decision():
    # Members: (member_id, user_id, revoked). Sender is member 1.
    presence = access.PresenceTracker(fresh_seconds=300)
    members = [(1, "u-sender", False), (2, "u-a", False),
               (3, "u-b", False)]
    # Nobody checked in (e.g. just after HA restart): relay.
    assert presence.relay_needed(members, 1, now=1000)
    # Sender checking in does not count for the others.
    presence.check_in("u-sender", now=1000)
    assert presence.relay_needed(members, 1, now=1000)
    # One fresh, one absent: relay.
    presence.check_in("u-a", now=1000)
    assert presence.relay_needed(members, 1, now=1000)
    # All other members fresh: no relay, they read off HA.
    presence.check_in("u-b", now=1000)
    assert not presence.relay_needed(members, 1, now=1000)
    assert not presence.relay_needed(members, 1, now=1299)
    # Stale at the freshness edge: relay again.
    assert presence.relay_needed(members, 1, now=1300)
    # Radio-only member (no HA user id) always needs the relay.
    assert presence.relay_needed(
        [(1, "u-sender", False), (2, None, False)], 1, now=1000)
    # Revoked members and a group of only the sender: no relay.
    assert not presence.relay_needed(
        [(1, "u-sender", False), (2, None, True)], 1, now=1000)
    assert not presence.relay_needed([(1, "u-sender", False)], 1, now=1000)
    # Private chat is a group of two: same rule either direction.
    pair = [(1, "u-a", False), (2, "u-b", False)]
    assert not presence.relay_needed(pair, 1, now=1000)
    assert presence.relay_needed(pair, 2, now=2000)
    # Always-relay config overrides fresh presence.
    assert presence.relay_needed(members, 1, now=1000, always_relay=True)
    # Empty check-in records nobody; counts prune stale entries.
    presence.check_in("", now=1000)
    assert presence.fresh_count(now=1000) == 3
    assert presence.fresh_count(now=2000) == 0
