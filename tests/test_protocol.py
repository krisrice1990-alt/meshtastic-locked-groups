import sys
import types
from pathlib import Path

import pytest

# Load protocol/models without executing the package __init__, which
# imports Home Assistant.  The pure modules must stay HA-free.
_pkg_dir = Path(__file__).parents[1] / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups import protocol  # noqa: E402
from meshtastic_locked_groups.models import create_group  # noqa: E402


def test_uplink_roundtrip_and_size():
    group = create_group("Rescue")
    member = group.add_member("Member One")
    text = protocol.seal_uplink(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id, epoch=group.epoch,
        counter=1, text="Bridge is out at the crossing",
    )
    assert len(text.encode()) <= 200
    envelope = protocol.parse(text)
    assert envelope is not None
    assert protocol.open_uplink(
        envelope, group_key=group.group_key, member_secret=member.secret
    ) == "Bridge is out at the crossing"


def test_uplink_wrong_member_secret_fails():
    group = create_group("Rescue")
    member = group.add_member("Member One")
    other = group.add_member("Member Two")
    text = protocol.seal_uplink(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id, epoch=group.epoch,
        counter=1, text="hello",
    )
    envelope = protocol.parse(text)
    with pytest.raises(protocol.ProtocolError):
        protocol.open_uplink(
            envelope, group_key=group.group_key, member_secret=other.secret
        )


def test_tampered_envelope_fails():
    group = create_group("Rescue")
    member = group.add_member("Member One")
    text = protocol.seal_uplink(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id, epoch=group.epoch,
        counter=1, text="hello",
    )
    tampered = text[:-2] + ("AA" if not text.endswith("AA") else "BB")
    envelope = protocol.parse(tampered)
    with pytest.raises(protocol.ProtocolError):
        protocol.open_uplink(
            envelope, group_key=group.group_key, member_secret=member.secret
        )


def test_downlink_roundtrip():
    group = create_group("Public Works")
    text = protocol.seal_downlink(
        group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
        counter=1, sender_member_id=3, timestamp=1_700_000_000,
        text="Plow leaving the depot",
    )
    assert len(text.encode()) <= 200
    envelope = protocol.parse(text)
    sender, ts, plain = protocol.open_downlink(envelope, group_key=group.group_key)
    assert (sender, ts, plain) == (3, 1_700_000_000, "Plow leaving the depot")


def test_max_lengths():
    # Uplink plaintext budget, downlink loses 6 bytes to sender+timestamp.
    assert protocol.max_plaintext_bytes() == 114
    group = create_group("Club")
    member = group.add_member("Member One")
    ok = "x" * 114
    protocol.seal_uplink(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id, epoch=group.epoch,
        counter=1, text=ok,
    )
    with pytest.raises(protocol.ProtocolError):
        protocol.seal_uplink(
            group_key=group.group_key, member_secret=member.secret,
            group_tag=group.tag, member_id=member.member_id,
            epoch=group.epoch, counter=2, text="x" * 115,
        )
    with pytest.raises(protocol.ProtocolError):
        protocol.seal_downlink(
            group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
            counter=1, sender_member_id=1, timestamp=1, text="x" * 109,
        )


def test_plain_text_is_not_an_envelope():
    assert protocol.parse("hello mesh") is None


def test_key_rotation_and_revocation():
    group = create_group("Rescue")
    keeper = group.add_member("Keeper")
    removed = group.add_member("Removed")
    old_key = group.group_key
    removed.revoked = True
    envelopes = group.rotate_key()
    assert group.epoch == 2
    assert group.group_key != old_key
    assert len(envelopes) == 1  # revoked member gets no key update
    envelope = protocol.parse(envelopes[0])
    assert envelope.member_id == keeper.member_id
    assert protocol.open_key_update(
        envelope, member_secret=keeper.secret
    ) == group.group_key
    with pytest.raises(protocol.ProtocolError):
        protocol.open_key_update(envelope, member_secret=removed.secret)


def test_replay_window():
    group = create_group("Rescue")
    member = group.add_member("Member One")
    assert member.check_and_record_counter(10)
    assert not member.check_and_record_counter(10)  # duplicate packet
    assert member.check_and_record_counter(9)  # out-of-order delivery is fine
    assert member.check_and_record_counter(1000)
    assert not member.check_and_record_counter(10)  # ancient replay


def test_group_serialization_roundtrip():
    group = create_group("Snowmobile Club")
    group.add_member("Member One", node_id=12345)
    group.rotate_key()
    from meshtastic_locked_groups.models import Group

    restored = Group.from_dict(group.to_dict())
    assert restored.tag == group.tag
    assert restored.group_key == group.group_key
    assert restored.previous_group_key == group.previous_group_key
    assert restored.members[1].secret == group.members[1].secret
    assert restored.public_dict()["members"][0]["name"] == "Member One"
    assert "secret" not in str(restored.public_dict())


def test_history_record_sealing():
    group = create_group("Rescue")
    sealed = protocol.seal_history_record(
        group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
        plaintext=b'{"text": "secret history"}',
    )
    assert "secret history" not in sealed
    assert protocol.open_history_record(
        group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
        sealed=sealed,
    ) == b'{"text": "secret history"}'


def test_public_emergency_share_one_channel_sorting():
    from meshtastic_locked_groups.models import classify_plain

    assert classify_plain("EMERGENCY: Bridge closed") == (
        "emergency", "Bridge closed")
    assert classify_plain("anyone at the hall?") == (
        "public", "anyone at the hall?")


def test_fallback_channel_slot_parsing():
    from meshtastic_locked_groups.models import parse_channel_slots

    assert parse_channel_slots("2, 3") == [2, 3]
    assert parse_channel_slots("") == []
    assert parse_channel_slots([2, 2, 4]) == [2, 4]
    try:
        parse_channel_slots("9")
    except ValueError:
        pass
    else:
        raise AssertionError("slot 9 must be rejected")


def test_member_user_link_roundtrip():
    from meshtastic_locked_groups.models import Group

    group = create_group("Rescue")
    group.add_member("Member One", user_id="ha-user-123")
    restored = Group.from_dict(group.to_dict())
    assert restored.members[1].user_id == "ha-user-123"
    assert restored.public_dict()["members"][0]["user_id"] == "ha-user-123"
