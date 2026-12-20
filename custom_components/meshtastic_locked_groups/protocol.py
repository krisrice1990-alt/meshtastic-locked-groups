"""Wire protocol for app-locked Meshtastic group messages.

The envelope travels as ordinary Meshtastic text so the upstream
meshtastic/home-assistant integration can hear it and send replies through
its existing ``meshtastic.send_text`` action.  Binary envelope bytes are
base85-encoded behind a short prefix.

Two directions exist on purpose:

* UPLINK (app -> Home Assistant) is locked with a key derived from the
  member's own secret.  Only Home Assistant can open it, so a successful
  open proves the sender holds that member credential.  Other group
  members cannot read the uplink copy.
* DOWNLINK (Home Assistant -> group) is locked with the group key.
  Home Assistant relays every accepted uplink as a downlink, which is
  what group members read.  The sender member id inside the downlink is
  Home Assistant's verified statement, not the sender's claim.

See docs/PROTOCOL.md for the byte layout and limits.
"""

from __future__ import annotations

import base64
import os
import struct
from dataclasses import dataclass
from enum import IntEnum

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives import hashes
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

PREFIX = "MLG1:"
VERSION = 1
MAX_TEXT_BYTES = 200  # Meshtastic text payload limit
GROUP_TAG_BYTES = 4
NONCE_BYTES = 12
KEY_BYTES = 32
# version, kind, group_tag, member_id, epoch, counter
_HEADER = struct.Struct(">BB4sHHI")
HEADER_BYTES = _HEADER.size
_TAG_BYTES = 16  # Poly1305 tag appended by ChaCha20Poly1305
# Downlink plaintext carries sender member id + unix timestamp before text.
DOWNLINK_META_BYTES = 6


class EnvelopeKind(IntEnum):
    UPLINK = 1
    DOWNLINK = 2
    KEY_UPDATE = 3


class ProtocolError(ValueError):
    """Raised when an envelope is malformed, forged, or too large."""


@dataclass(frozen=True)
class Envelope:
    kind: EnvelopeKind
    group_tag: bytes
    member_id: int
    epoch: int
    counter: int
    nonce: bytes
    ciphertext: bytes

    @property
    def header(self) -> bytes:
        return _HEADER.pack(
            VERSION, int(self.kind), self.group_tag, self.member_id, self.epoch, self.counter
        )


def new_group_tag() -> bytes:
    return os.urandom(GROUP_TAG_BYTES)


def new_key() -> bytes:
    return os.urandom(KEY_BYTES)


def _derive_key(ikm: bytes, *, info: bytes, salt: bytes | None = None) -> bytes:
    return HKDF(
        algorithm=hashes.SHA256(), length=KEY_BYTES, salt=salt, info=info
    ).derive(ikm)


def uplink_key(*, group_key: bytes, member_secret: bytes, group_tag: bytes,
               member_id: int, epoch: int) -> bytes:
    """Key only the member app and Home Assistant can derive."""
    return _derive_key(
        member_secret,
        salt=group_key,
        info=b"mlg1/uplink/" + group_tag + struct.pack(">HH", member_id, epoch),
    )


def downlink_key(*, group_key: bytes, group_tag: bytes, epoch: int) -> bytes:
    return _derive_key(
        group_key,
        info=b"mlg1/downlink/" + group_tag + struct.pack(">H", epoch),
    )


def key_update_key(*, member_secret: bytes, group_tag: bytes,
                   member_id: int, epoch: int) -> bytes:
    """Key for delivering a rotated group key to one remaining member."""
    return _derive_key(
        member_secret,
        info=b"mlg1/key-update/" + group_tag + struct.pack(">HH", member_id, epoch),
    )


def max_plaintext_bytes() -> int:
    """Largest plaintext that still fits one 200-byte Meshtastic text."""
    # base85 expands 4 bytes to 5 chars; the prefix takes len(PREFIX).
    encoded_budget = MAX_TEXT_BYTES - len(PREFIX)
    binary_budget = (encoded_budget // 5) * 4
    return binary_budget - HEADER_BYTES - NONCE_BYTES - _TAG_BYTES


def seal(*, kind: EnvelopeKind, group_tag: bytes, member_id: int, epoch: int,
         counter: int, key: bytes, plaintext: bytes) -> str:
    if len(group_tag) != GROUP_TAG_BYTES:
        raise ProtocolError("group_tag must be 4 bytes")
    if not 0 <= member_id <= 0xFFFF:
        raise ProtocolError("member_id out of range")
    if not 0 <= epoch <= 0xFFFF:
        raise ProtocolError("epoch out of range")
    if not 0 <= counter <= 0xFFFFFFFF:
        raise ProtocolError("counter out of range")
    if len(plaintext) > max_plaintext_bytes():
        raise ProtocolError(
            f"message too long: {len(plaintext)} bytes, "
            f"max {max_plaintext_bytes()} bytes in one locked message"
        )
    nonce = os.urandom(NONCE_BYTES)
    header = _HEADER.pack(VERSION, int(kind), group_tag, member_id, epoch, counter)
    ciphertext = ChaCha20Poly1305(key).encrypt(nonce, plaintext, header)
    return PREFIX + base64.b85encode(header + nonce + ciphertext).decode("ascii")


def parse(text: str) -> Envelope | None:
    """Parse an envelope, or return None if the text is not one of ours."""
    if not isinstance(text, str) or not text.startswith(PREFIX):
        return None
    try:
        raw = base64.b85decode(text[len(PREFIX):].encode("ascii"))
    except (ValueError, UnicodeEncodeError) as err:
        raise ProtocolError("envelope is not valid base85") from err
    minimum = HEADER_BYTES + NONCE_BYTES + _TAG_BYTES
    if len(raw) < minimum:
        raise ProtocolError("envelope too short")
    version, kind, group_tag, member_id, epoch, counter = _HEADER.unpack(
        raw[:HEADER_BYTES]
    )
    if version != VERSION:
        raise ProtocolError(f"unsupported envelope version {version}")
    try:
        kind_enum = EnvelopeKind(kind)
    except ValueError as err:
        raise ProtocolError(f"unknown envelope kind {kind}") from err
    return Envelope(
        kind=kind_enum,
        group_tag=group_tag,
        member_id=member_id,
        epoch=epoch,
        counter=counter,
        nonce=raw[HEADER_BYTES:HEADER_BYTES + NONCE_BYTES],
        ciphertext=raw[HEADER_BYTES + NONCE_BYTES:],
    )


def open_envelope(envelope: Envelope, key: bytes) -> bytes:
    try:
        return ChaCha20Poly1305(key).decrypt(
            envelope.nonce, envelope.ciphertext, envelope.header
        )
    except InvalidTag as err:
        raise ProtocolError("envelope failed authentication") from err


def seal_uplink(*, group_key: bytes, member_secret: bytes, group_tag: bytes,
                member_id: int, epoch: int, counter: int, text: str) -> str:
    key = uplink_key(group_key=group_key, member_secret=member_secret,
                     group_tag=group_tag, member_id=member_id, epoch=epoch)
    return seal(kind=EnvelopeKind.UPLINK, group_tag=group_tag,
                member_id=member_id, epoch=epoch, counter=counter, key=key,
                plaintext=text.encode("utf-8"))


def open_uplink(envelope: Envelope, *, group_key: bytes,
                member_secret: bytes) -> str:
    if envelope.kind is not EnvelopeKind.UPLINK:
        raise ProtocolError("not an uplink envelope")
    key = uplink_key(group_key=group_key, member_secret=member_secret,
                     group_tag=envelope.group_tag, member_id=envelope.member_id,
                     epoch=envelope.epoch)
    return open_envelope(envelope, key).decode("utf-8")


def seal_downlink(*, group_key: bytes, group_tag: bytes, epoch: int,
                  counter: int, sender_member_id: int, timestamp: int,
                  text: str) -> str:
    key = downlink_key(group_key=group_key, group_tag=group_tag, epoch=epoch)
    plaintext = struct.pack(">HI", sender_member_id, timestamp) + text.encode("utf-8")
    return seal(kind=EnvelopeKind.DOWNLINK, group_tag=group_tag, member_id=0,
                epoch=epoch, counter=counter, key=key, plaintext=plaintext)


def open_downlink(envelope: Envelope, *, group_key: bytes) -> tuple[int, int, str]:
    """Return (sender_member_id, timestamp, text)."""
    if envelope.kind is not EnvelopeKind.DOWNLINK:
        raise ProtocolError("not a downlink envelope")
    key = downlink_key(group_key=group_key, group_tag=envelope.group_tag,
                       epoch=envelope.epoch)
    plaintext = open_envelope(envelope, key)
    if len(plaintext) < DOWNLINK_META_BYTES:
        raise ProtocolError("downlink plaintext too short")
    sender_member_id, timestamp = struct.unpack(
        ">HI", plaintext[:DOWNLINK_META_BYTES]
    )
    return sender_member_id, timestamp, plaintext[DOWNLINK_META_BYTES:].decode("utf-8")


def seal_key_update(*, member_secret: bytes, group_tag: bytes, member_id: int,
                    epoch: int, counter: int, new_group_key: bytes) -> str:
    if len(new_group_key) != KEY_BYTES:
        raise ProtocolError("group key must be 32 bytes")
    key = key_update_key(member_secret=member_secret, group_tag=group_tag,
                         member_id=member_id, epoch=epoch)
    return seal(kind=EnvelopeKind.KEY_UPDATE, group_tag=group_tag,
                member_id=member_id, epoch=epoch, counter=counter, key=key,
                plaintext=new_group_key)


def open_key_update(envelope: Envelope, *, member_secret: bytes) -> bytes:
    if envelope.kind is not EnvelopeKind.KEY_UPDATE:
        raise ProtocolError("not a key-update envelope")
    key = key_update_key(member_secret=member_secret,
                         group_tag=envelope.group_tag,
                         member_id=envelope.member_id, epoch=envelope.epoch)
    return open_envelope(envelope, key)


def seal_history_record(*, group_key: bytes, group_tag: bytes, epoch: int,
                        plaintext: bytes) -> str:
    """Seal one stored history record so the file alone is unreadable."""
    key = _derive_key(group_key, info=b"mlg1/history/" + group_tag + struct.pack(">H", epoch))
    nonce = os.urandom(NONCE_BYTES)
    ciphertext = ChaCha20Poly1305(key).encrypt(nonce, plaintext, group_tag)
    return base64.b64encode(nonce + ciphertext).decode("ascii")


def open_history_record(*, group_key: bytes, group_tag: bytes, epoch: int,
                        sealed: str) -> bytes:
    key = _derive_key(group_key, info=b"mlg1/history/" + group_tag + struct.pack(">H", epoch))
    raw = base64.b64decode(sealed.encode("ascii"))
    try:
        return ChaCha20Poly1305(key).decrypt(raw[:NONCE_BYTES], raw[NONCE_BYTES:], group_tag)
    except InvalidTag as err:
        raise ProtocolError("history record failed authentication") from err
