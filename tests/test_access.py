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
    assert not access.role_can("head", "reset_worker_password")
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


def test_private_chat_is_locked_group_of_two():
    group = create_group("Private chat", kind="private")
    a = group.add_member("A", user_id="u1")
    b = group.add_member("B", user_id="u2")
    text = protocol.seal_uplink_parts(
        group_key=group.group_key, member_secret=a.secret,
        group_tag=group.tag, member_id=a.member_id, epoch=group.epoch,
        first_counter=1, message_id=1,
        text="pulled over at the crossing")[0]
    envelope = protocol.parse(text)
    assert protocol.open_uplink_part(
        envelope, group_key=group.group_key, member_secret=a.secret)[3]
    try:
        protocol.open_uplink_part(envelope, group_key=group.group_key,
                                 member_secret=b.secret)
    except protocol.ProtocolError:
        pass
    else:
        raise AssertionError("other member must not open the uplink")


def test_audit_records_and_bounds():
    state = access.AccessState()
    state.audit.record(actor="u-head", action="add_member", target="3",
                       body_id="body1", source="1.2.3.4")
    state.audit.record(actor="u-admin", action="create_group",
                       target="app1", body_id="body1")
    assert len(state.audit.for_body("body1")) == 2
    assert state.audit.for_body("other") == []
    for i in range(access.AUDIT_MAX + 10):
        state.audit.record(actor="u", action="x", target=str(i))
    assert len(state.audit.entries) == access.AUDIT_MAX


def test_audit_for_bodies():
    state = access.AccessState()
    state.audit.record(actor="h", action="x", body_id="b1")
    state.audit.record(actor="h", action="y", body_id="b2")
    state.audit.record(actor="h", action="z", body_id="b3")
    assert [e["action"] for e in state.audit.for_bodies({"b1", "b3"})] == ["x", "z"]


def test_bundle_shown_once_then_reissue_only():
    group = create_group("Crew")
    head = group.add_member("Head", user_id="u-head", role="head")
    _private, public = protocol.new_signing_keypair()
    bundle = group.claim_bundle(head, "u-admin",
                                server_public_key=public)
    assert bundle and bundle["member_id"] == head.member_id
    assert bundle["format"] == "mlg2-provisioning"
    import base64 as _b64
    assert _b64.b64decode(bundle["server_public_key"]) == public
    assert _b64.b64encode(_private).decode() not in str(bundle)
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


def test_setup_checks_plain_pass_warn_manual():
    from meshtastic_locked_groups.models import setup_checks

    checks = setup_checks(
        gateway_node_id=None, gateway_seen=False, public_channel=0,
        emergency_channel=0, transport_channel=0,
        fallback_channels=[0, 2], authorized_emergency_nodes=set(),
        signing_fingerprint="",
        counters={})
    by_name = {c["name"]: c for c in checks}
    assert by_name["Gateway node"]["status"] == "warn"
    assert by_name["Channel slots"]["status"] == "warn"  # transport=public
    assert by_name["Fallback slots"]["status"] == "warn"
    assert by_name["Authorized emergency nodes"]["status"] == "warn"
    assert "Email notify service" not in by_name
    assert by_name["Server signing key"]["status"] == "warn"
    # Radio-side facts are manual, never a faked pass.
    assert by_name["Radio setup (manual check)"]["status"] == "manual"
    good = setup_checks(
        gateway_node_id=123, gateway_seen=True, public_channel=0,
        emergency_channel=0, transport_channel=1,
        fallback_channels=[2, 3], authorized_emergency_nodes={123},
        signing_fingerprint="abc123",
        counters={"failed_envelopes": 2})
    statuses = {c["name"]: c["status"] for c in good}
    assert statuses["Gateway node"] == "pass"
    assert statuses["Channel slots"] == "pass"
    assert statuses["Mesh relay"] == "pass"
    assert "Meshtastic only" in str(good)
    assert "Starlink" in str(good)
    assert "abc123" in str(good)


def test_access_state_audit_only_legacy_internet_keys_dropped():
    state = access.AccessState()
    state.audit.record(actor="u1", action="create_group")
    restored = access.AccessState.from_dict({
        **state.to_dict(),
        "accounts": [{"user_id": "u1", "email": "a@example.org"}],
        "applications": [{"id": "x"}],
        "private_requests": [{"id": "y"}],
        "reset_tokens": [{"token_hash": "z"}],
        "blocks": {"u1": ["u2"]},
    })
    assert restored.audit.entries[0]["action"] == "create_group"
    assert set(restored.to_dict()) == {"audit"}
    for gone in ("accounts", "applications", "private_requests",
                 "reset_tokens", "mfa_requests", "blocks",
                 "find_account", "add_application",
                 "issue_reset_token", "add_private_request"):
        assert not hasattr(restored, gone), gone
