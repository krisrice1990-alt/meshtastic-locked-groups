"""MLG2: signed relay, splitting, history epochs, setup checker."""
import base64
import sys
import types
from pathlib import Path

import pytest

_pkg_dir = Path(__file__).parents[1] / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups import protocol  # noqa: E402
from meshtastic_locked_groups.models import Group, create_group  # noqa: E402


def _downlink(group, private, text="hello", sender=2, counter=1, msg=1):
    return protocol.seal_downlink_parts(
        group_key=group.group_key, group_tag=group.tag,
        epoch=group.epoch, first_counter=counter,
        sender_member_id=sender, timestamp=100, message_id=msg,
        text=text, signing_private_key=private)


def test_member_forged_relay_dropped():
    # A member holds the group key and can seal a downlink-shaped
    # envelope naming someone else -- but cannot sign as HA.
    group = create_group("Rescue")
    member = group.add_member("Mallory")
    ha_private, ha_public = protocol.new_signing_keypair()
    forged_private, _ = protocol.new_signing_keypair()
    forged = _downlink(group, forged_private, sender=1)[0]
    envelope = protocol.parse(forged)
    assert not protocol.verify_downlink(envelope, ha_public)
    with pytest.raises(protocol.ProtocolError):
        protocol.open_downlink_part(
            envelope, group_key=group.group_key,
            server_public_key=ha_public)
    # Unsigned (old-style seal without signature) also fails.
    key = protocol.downlink_key(group_key=group.group_key,
                                group_tag=group.tag, epoch=group.epoch)
    unsigned = protocol.seal(
        kind=protocol.EnvelopeKind.DOWNLINK, group_tag=group.tag,
        member_id=0, epoch=group.epoch, counter=9, key=key,
        plaintext=b"\x00\x01" + b"\x00" * 10 + b"fake")
    with pytest.raises(protocol.ProtocolError):
        protocol.open_downlink_part(
            protocol.parse(unsigned), group_key=group.group_key,
            server_public_key=ha_public)
    # Real HA relay verifies; member secret is irrelevant here.
    real = _downlink(group, ha_private, sender=member.member_id)[0]
    assert protocol.verify_downlink(protocol.parse(real), ha_public)


def test_tampered_signed_part_fails():
    group = create_group("Rescue")
    private, public = protocol.new_signing_keypair()
    wire = _downlink(group, private, text="x" * 100)[1]
    tampered = wire[:20] + ("A" if wire[20] != "A" else "B") + wire[21:]
    with pytest.raises(protocol.ProtocolError):
        protocol.open_downlink_part(
            protocol.parse(tampered), group_key=group.group_key,
            server_public_key=public)


def test_part_assembler_out_of_order_duplicate_conflict_expire():
    asm = protocol.PartAssembler(timeout=600)
    assert asm.add("k", part_index=1, part_count=3, chunk=b"b",
                   now=1000) is None
    assert asm.add("k", part_index=1, part_count=3, chunk=b"b",
                   now=1001) is None  # duplicate identical ignored
    assert asm.add("k", part_index=2, part_count=3, chunk=b"c",
                   now=1002) is None
    assert asm.add("k", part_index=0, part_count=3, chunk=b"a",
                   now=1003) == b"abc"
    # Conflicting part drops the whole set, never partial.
    assert asm.add("x", part_index=0, part_count=2, chunk=b"a",
                   now=1000) is None
    assert asm.add("x", part_index=0, part_count=2, chunk=b"Z",
                   now=1001) is None
    assert asm.dropped_sets == 1
    assert asm.add("x", part_index=1, part_count=2, chunk=b"b",
                   now=1002) is None  # set restarted, still incomplete
    # Count change drops the set.
    assert asm.add("y", part_index=0, part_count=2, chunk=b"a",
                   now=1000) is None
    assert asm.add("y", part_index=1, part_count=3, chunk=b"b",
                   now=1001) is None
    assert asm.dropped_sets == 2
    # Over-cap part count dropped.
    assert asm.add("z", part_index=0, part_count=17, chunk=b"a",
                   now=1000) is None
    assert asm.dropped_sets == 3
    # Incomplete set expires after timeout.
    assert asm.add("w", part_index=0, part_count=2, chunk=b"a",
                   now=1000) is None
    asm.add("v", part_index=0, part_count=1, chunk=b"q", now=1700)
    assert asm.expired_sets >= 2  # w and the restarted x both stale
    assert asm.pending_sets() == 0  # v completed, nothing partial kept


def test_long_uplink_reassembles_whole():
    group = create_group("Rescue")
    member = group.add_member("One")
    text = "Bridge report. " * 40  # 600 bytes
    parts = protocol.seal_uplink_parts(
        group_key=group.group_key, member_secret=member.secret,
        group_tag=group.tag, member_id=member.member_id,
        epoch=group.epoch, first_counter=5, message_id=5, text=text)
    asm = protocol.PartAssembler()
    whole = None
    for wire in reversed(parts):  # out of order
        env = protocol.parse(wire)
        msg_id, idx, count, chunk = protocol.open_uplink_part(
            env, group_key=group.group_key,
            member_secret=member.secret)
        whole = asm.add((group.tag, member.member_id, msg_id),
                        part_index=idx, part_count=count,
                        chunk=chunk) or whole
    assert whole.decode() == text


def test_signed_emergency_verify_and_tamper():
    private, public = protocol.new_signing_keypair()
    wire = protocol.sign_emergency_text("Bridge closed at mile 12",
                                        private)
    assert wire.startswith("EMERGENCY: Bridge closed")
    assert len(wire.encode()) <= 200
    body = wire[len("EMERGENCY: "):]
    assert protocol.verify_emergency_text(body, public)
    warning, sig = protocol.split_emergency_signature(body)
    assert warning == "Bridge closed at mile 12" and sig is not None
    # Tampered warning and unsigned claim do not verify.
    assert not protocol.verify_emergency_text(
        body.replace("Bridge", "Tunnel"), public)
    assert not protocol.verify_emergency_text("Bridge closed", public)
    # Wrong key does not verify.
    _p2, public2 = protocol.new_signing_keypair()
    assert not protocol.verify_emergency_text(body, public2)
    # Over-long warning cannot be signed (102-byte cap).
    with pytest.raises(protocol.ProtocolError):
        protocol.sign_emergency_text("x" * 103, private)
    assert protocol.EMERGENCY_MAX_TEXT_BYTES == 102


def test_history_readable_across_three_rotations():
    group = create_group("Rescue")
    keeper = group.add_member("Keeper")
    removed = group.add_member("Removed")
    sealed_by_epoch = {}
    for round_no in range(4):
        sealed_by_epoch[group.epoch] = protocol.seal_history_record(
            group_key=group.group_key, group_tag=group.tag,
            epoch=group.epoch,
            plaintext=f"record epoch {group.epoch}".encode())
        if round_no == 0:
            removed.revoked = True
        envelopes = group.rotate_key()
        # Revoked member never gets a new epoch key update.
        assert all(protocol.parse(e).member_id == keeper.member_id
                   for e in envelopes)
    assert group.epoch == 5
    restored = Group.from_dict(group.to_dict())
    for epoch, sealed in sealed_by_epoch.items():
        key = restored.key_for_epoch(epoch)
        assert key is not None, epoch
        assert protocol.open_history_record(
            group_key=key, group_tag=restored.tag, epoch=epoch,
            sealed=sealed) == f"record epoch {epoch}".encode()


def test_history_epoch_migration_from_previous_only():
    group = create_group("Rescue")
    group.add_member("One")
    old_key = group.group_key
    group.rotate_key()
    data = group.to_dict()
    del data["epoch_keys"]  # simulate a pre-MLG2 save
    restored = Group.from_dict(data)
    assert restored.key_for_epoch(1) == old_key
    assert restored.key_for_epoch(2) == group.group_key
    assert restored.key_for_epoch(99) is None


def test_bundle_public_key_and_fingerprint_no_private():
    group = create_group("Rescue")
    member = group.add_member("One")
    private, public = protocol.new_signing_keypair()
    bundle = group.provisioning_bundle(member,
                                       server_public_key=public)
    assert base64.b64decode(bundle["server_public_key"]) == public
    assert base64.b64encode(private).decode() not in str(bundle)
    assert protocol.key_fingerprint(public) == \
        protocol.key_fingerprint(public)
    assert len(protocol.key_fingerprint(public)) == 16
    # Public dict (listings) carries no keys at all.
    assert "server_public_key" not in str(group.public_dict())
    assert "epoch_keys" not in str(group.public_dict())
