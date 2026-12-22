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
* DOWNLINK (Home Assistant -> group) is locked with the group key AND
  signed with Home Assistant's Ed25519 signing key.  The group key
  alone proves nothing about who made a downlink (every member holds
  it, so any member could forge a relay with another member's name);
  the signature is what proves Home Assistant relayed it.  Apps drop
  unsigned or bad-signature downlinks.
* Long chat text is split into parts (see PartAssembler).  Every
  part is its own envelope; a message is shown/stored only whole.

See docs/PROTOCOL.md for the byte layout and limits.
"""

from __future__ import annotations

import base64
import hashlib
import os
import struct
import time
from dataclasses import dataclass
from enum import IntEnum

from cryptography.exceptions import InvalidSignature, InvalidTag
from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric.ed25519 import (
    Ed25519PrivateKey,
    Ed25519PublicKey,
)
from cryptography.hazmat.primitives.ciphers.aead import ChaCha20Poly1305
from cryptography.hazmat.primitives.kdf.hkdf import HKDF

PREFIX = "MLG2:"
VERSION = 2
MAX_TEXT_BYTES = 200  # Meshtastic text payload limit
GROUP_TAG_BYTES = 4
NONCE_BYTES = 12
KEY_BYTES = 32
# version, kind, group_tag, member_id, epoch, counter
_HEADER = struct.Struct(">BB4sHHI")
HEADER_BYTES = _HEADER.size
_TAG_BYTES = 16  # Poly1305 tag appended by ChaCha20Poly1305
# Downlink plaintext carries sender member id + unix timestamp +
# part meta (message id, part index, part count) before the chunk.
DOWNLINK_META_BYTES = 12
# Uplink plaintext carries part meta before the chunk.
PART_META_BYTES = 6
SIGNATURE_BYTES = 64  # Ed25519, appended after downlink ciphertext
MAX_PARTS = 16
PART_TIMEOUT_SECONDS = 600  # incomplete part sets expire after 10 min
MAX_PART_SETS = 64  # bounded reassembly memory per assembler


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
    signature: bytes = b""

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
        info=b"mlg2/uplink/" + group_tag + struct.pack(">HH", member_id, epoch),
    )


def downlink_key(*, group_key: bytes, group_tag: bytes, epoch: int) -> bytes:
    return _derive_key(
        group_key,
        info=b"mlg2/downlink/" + group_tag + struct.pack(">H", epoch),
    )


def key_update_key(*, member_secret: bytes, group_tag: bytes,
                   member_id: int, epoch: int) -> bytes:
    """Key for delivering a rotated group key to one remaining member."""
    return _derive_key(
        member_secret,
        info=b"mlg2/key-update/" + group_tag + struct.pack(">HH", member_id, epoch),
    )


def max_plaintext_bytes() -> int:
    """Largest plaintext that still fits one 200-byte Meshtastic text."""
    # base85 expands 4 bytes to 5 chars; the prefix takes len(PREFIX).
    encoded_budget = MAX_TEXT_BYTES - len(PREFIX)
    binary_budget = (encoded_budget // 5) * 4
    return binary_budget - HEADER_BYTES - NONCE_BYTES - _TAG_BYTES


def max_downlink_plaintext_bytes() -> int:
    """Downlink plaintext budget: signature eats 64 binary bytes."""
    return max_plaintext_bytes() - SIGNATURE_BYTES


def max_downlink_chunk_bytes() -> int:
    return max_downlink_plaintext_bytes() - DOWNLINK_META_BYTES


def max_uplink_chunk_bytes() -> int:
    return max_plaintext_bytes() - PART_META_BYTES


def max_message_bytes() -> int:
    """Largest whole locked chat message, either direction.

    The signed downlink chunk is the tight side (38 bytes), so
    16 parts x 38 = 608 bytes caps the whole message everywhere:
    app uplink, server send, and relay all use the same limit.
    """
    return MAX_PARTS * max_downlink_chunk_bytes()


def split_chunks(data: bytes, chunk_bytes: int) -> list[bytes]:
    if len(data) > max_message_bytes():
        raise ProtocolError(
            f"message too long: {len(data)} bytes, "
            f"max {max_message_bytes()} bytes in one locked message"
        )
    if not data:
        raise ProtocolError("message is empty")
    chunks = [data[i:i + chunk_bytes]
              for i in range(0, len(data), chunk_bytes)]
    if len(chunks) > MAX_PARTS:
        raise ProtocolError(
            f"message too long: needs {len(chunks)} parts, "
            f"max {MAX_PARTS}")
    return chunks


# -- Home Assistant signing key (Ed25519) ---------------------------
# Private key lives only in HA storage.  The public key rides in
# every provisioning bundle and the me payload; apps verify every
# relayed downlink and signed emergency warning against it.  If the
# HA key ever changes, members must be re-provisioned.

def new_signing_keypair() -> tuple[bytes, bytes]:
    """(private_seed, public_key), 32 bytes each."""
    key = Ed25519PrivateKey.generate()
    private = key.private_bytes(
        serialization.Encoding.Raw,
        serialization.PrivateFormat.Raw,
        serialization.NoEncryption(),
    )
    public = key.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return private, public


def signing_public_key(private_seed: bytes) -> bytes:
    key = Ed25519PrivateKey.from_private_bytes(private_seed)
    return key.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw)


def sign(private_seed: bytes, data: bytes) -> bytes:
    return Ed25519PrivateKey.from_private_bytes(private_seed).sign(data)


def verify_signature(public_key: bytes, signature: bytes,
                     data: bytes) -> bool:
    if len(public_key) != 32 or len(signature) != SIGNATURE_BYTES:
        return False
    try:
        Ed25519PublicKey.from_public_bytes(public_key).verify(
            signature, data)
    except (InvalidSignature, ValueError):
        return False
    return True


def key_fingerprint(public_key: bytes) -> str:
    """Short public fingerprint for diagnostics/setup checks."""
    return hashlib.sha256(public_key).hexdigest()[:16]


def seal(*, kind: EnvelopeKind, group_tag: bytes, member_id: int, epoch: int,
         counter: int, key: bytes, plaintext: bytes,
         signing_private_key: bytes | None = None) -> str:
    if len(group_tag) != GROUP_TAG_BYTES:
        raise ProtocolError("group_tag must be 4 bytes")
    if not 0 <= member_id <= 0xFFFF:
        raise ProtocolError("member_id out of range")
    if not 0 <= epoch <= 0xFFFF:
        raise ProtocolError("epoch out of range")
    if not 0 <= counter <= 0xFFFFFFFF:
        raise ProtocolError("counter out of range")
    budget = (max_downlink_plaintext_bytes()
              if signing_private_key is not None
              else max_plaintext_bytes())
    if len(plaintext) > budget:
        raise ProtocolError(
            f"message too long: {len(plaintext)} bytes, "
            f"max {budget} bytes in one locked envelope"
        )
    nonce = os.urandom(NONCE_BYTES)
    header = _HEADER.pack(VERSION, int(kind), group_tag, member_id, epoch, counter)
    ciphertext = ChaCha20Poly1305(key).encrypt(nonce, plaintext, header)
    body = header + nonce + ciphertext
    if signing_private_key is not None:
        body += sign(signing_private_key, b"mlg2/downlink" + body)
    return PREFIX + base64.b85encode(body).decode("ascii")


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
    signature = b""
    ciphertext = raw[HEADER_BYTES + NONCE_BYTES:]
    if kind_enum is EnvelopeKind.DOWNLINK:
        # Signed relay: last 64 bytes are the Ed25519 signature.
        # A downlink too short to carry one parses with an empty
        # signature and fails verification everywhere it matters.
        if len(ciphertext) > SIGNATURE_BYTES + _TAG_BYTES:
            signature = ciphertext[-SIGNATURE_BYTES:]
            ciphertext = ciphertext[:-SIGNATURE_BYTES]
    return Envelope(
        kind=kind_enum,
        group_tag=group_tag,
        member_id=member_id,
        epoch=epoch,
        counter=counter,
        nonce=raw[HEADER_BYTES:HEADER_BYTES + NONCE_BYTES],
        ciphertext=ciphertext,
        signature=signature,
    )


def open_envelope(envelope: Envelope, key: bytes) -> bytes:
    try:
        return ChaCha20Poly1305(key).decrypt(
            envelope.nonce, envelope.ciphertext, envelope.header
        )
    except InvalidTag as err:
        raise ProtocolError("envelope failed authentication") from err


def seal_uplink_part(*, group_key: bytes, member_secret: bytes,
                     group_tag: bytes, member_id: int, epoch: int,
                     counter: int, message_id: int, part_index: int,
                     part_count: int, chunk: bytes) -> str:
    key = uplink_key(group_key=group_key, member_secret=member_secret,
                     group_tag=group_tag, member_id=member_id, epoch=epoch)
    plaintext = struct.pack(">IBB", message_id, part_index,
                            part_count) + chunk
    return seal(kind=EnvelopeKind.UPLINK, group_tag=group_tag,
                member_id=member_id, epoch=epoch, counter=counter, key=key,
                plaintext=plaintext)


def seal_uplink_parts(*, group_key: bytes, member_secret: bytes,
                      group_tag: bytes, member_id: int, epoch: int,
                      first_counter: int, message_id: int,
                      text: str) -> list[str]:
    """Split and seal one whole uplink message.  Counters run
    first_counter, first_counter+1, ... one per part."""
    chunks = split_chunks(text.encode("utf-8"), max_uplink_chunk_bytes())
    return [
        seal_uplink_part(
            group_key=group_key, member_secret=member_secret,
            group_tag=group_tag, member_id=member_id, epoch=epoch,
            counter=first_counter + i, message_id=message_id,
            part_index=i, part_count=len(chunks), chunk=chunk)
        for i, chunk in enumerate(chunks)
    ]


def open_uplink_part(envelope: Envelope, *, group_key: bytes,
                     member_secret: bytes) -> tuple[int, int, int, bytes]:
    """Return (message_id, part_index, part_count, chunk)."""
    if envelope.kind is not EnvelopeKind.UPLINK:
        raise ProtocolError("not an uplink envelope")
    key = uplink_key(group_key=group_key, member_secret=member_secret,
                     group_tag=envelope.group_tag,
                     member_id=envelope.member_id, epoch=envelope.epoch)
    plaintext = open_envelope(envelope, key)
    if len(plaintext) < PART_META_BYTES:
        raise ProtocolError("uplink plaintext too short")
    message_id, part_index, part_count = struct.unpack(
        ">IBB", plaintext[:PART_META_BYTES])
    return message_id, part_index, part_count, plaintext[PART_META_BYTES:]


def seal_downlink_part(*, group_key: bytes, group_tag: bytes, epoch: int,
                       counter: int, sender_member_id: int,
                       timestamp: int, message_id: int, part_index: int,
                       part_count: int, chunk: bytes,
                       signing_private_key: bytes) -> str:
    key = downlink_key(group_key=group_key, group_tag=group_tag, epoch=epoch)
    plaintext = struct.pack(
        ">HIIBB", sender_member_id, timestamp, message_id,
        part_index, part_count) + chunk
    return seal(kind=EnvelopeKind.DOWNLINK, group_tag=group_tag,
                member_id=0, epoch=epoch, counter=counter, key=key,
                plaintext=plaintext,
                signing_private_key=signing_private_key)


def seal_downlink_parts(*, group_key: bytes, group_tag: bytes, epoch: int,
                        first_counter: int, sender_member_id: int,
                        timestamp: int, message_id: int, text: str,
                        signing_private_key: bytes) -> list[str]:
    chunks = split_chunks(text.encode("utf-8"),
                          max_downlink_chunk_bytes())
    return [
        seal_downlink_part(
            group_key=group_key, group_tag=group_tag, epoch=epoch,
            counter=first_counter + i,
            sender_member_id=sender_member_id, timestamp=timestamp,
            message_id=message_id, part_index=i,
            part_count=len(chunks), chunk=chunk,
            signing_private_key=signing_private_key)
        for i, chunk in enumerate(chunks)
    ]


def verify_downlink(envelope: Envelope, public_key: bytes) -> bool:
    """True only for a downlink Home Assistant actually signed."""
    if envelope.kind is not EnvelopeKind.DOWNLINK:
        return False
    body = envelope.header + envelope.nonce + envelope.ciphertext
    return verify_signature(public_key, envelope.signature,
                            b"mlg2/downlink" + body)


def open_downlink_part(
    envelope: Envelope, *, group_key: bytes,
    server_public_key: bytes,
) -> tuple[int, int, int, int, int, bytes]:
    """Verify signature, then open.  Return (sender_member_id,
    timestamp, message_id, part_index, part_count, chunk).
    Unsigned/forged relays raise, never return trusted text."""
    if envelope.kind is not EnvelopeKind.DOWNLINK:
        raise ProtocolError("not a downlink envelope")
    if not verify_downlink(envelope, server_public_key):
        raise ProtocolError("downlink not signed by the server")
    key = downlink_key(group_key=group_key, group_tag=envelope.group_tag,
                       epoch=envelope.epoch)
    plaintext = open_envelope(envelope, key)
    if len(plaintext) < DOWNLINK_META_BYTES:
        raise ProtocolError("downlink plaintext too short")
    sender, ts, message_id, part_index, part_count = struct.unpack(
        ">HIIBB", plaintext[:DOWNLINK_META_BYTES])
    return (sender, ts, message_id, part_index, part_count,
            plaintext[DOWNLINK_META_BYTES:])


class PartAssembler:
    """Reassembles split chat messages, bounded and expiring.

    Out-of-order parts are fine.  A duplicate identical part is
    ignored; a conflicting part, a part-count change, or an
    over-cap total drops the WHOLE set (never a partial message).
    Incomplete sets expire after PART_TIMEOUT_SECONDS and at most
    MAX_PART_SETS sets are held, so memory stays bounded.
    """

    def __init__(self, timeout: float = PART_TIMEOUT_SECONDS,
                 max_sets: int = MAX_PART_SETS):
        self.timeout = timeout
        self.max_sets = max_sets
        self._sets: dict = {}
        self.expired_sets = 0
        self.dropped_sets = 0

    def _expire(self, now: float) -> None:
        stale = [k for k, v in self._sets.items()
                 if now - v["first_at"] > self.timeout]
        for k in stale:
            del self._sets[k]
            self.expired_sets += 1

    def add(self, key, *, part_index: int, part_count: int,
            chunk: bytes, now: float | None = None,
            meta=None) -> bytes | None:
        """Feed one part.  Returns the whole message bytes when the
        set completes, else None.  ``meta`` is stored with the set
        (first part wins) for the caller to read via pop_meta."""
        now = time.monotonic() if now is None else now
        self._expire(now)
        if (part_count < 1 or part_count > MAX_PARTS
                or part_index < 0 or part_index >= part_count
                or len(chunk) > max_uplink_chunk_bytes()):
            self._sets.pop(key, None)
            self.dropped_sets += 1
            return None
        entry = self._sets.get(key)
        if entry is None:
            if len(self._sets) >= self.max_sets:
                oldest = min(self._sets,
                             key=lambda k: self._sets[k]["first_at"])
                del self._sets[oldest]
                self.expired_sets += 1
            entry = {"count": part_count, "parts": {},
                     "first_at": now, "meta": meta, "total": 0}
            self._sets[key] = entry
        if entry["count"] != part_count:
            del self._sets[key]
            self.dropped_sets += 1
            return None
        existing = entry["parts"].get(part_index)
        if existing is not None:
            if existing == chunk:
                return None  # duplicate part, already have it
            del self._sets[key]  # conflicting part: whole set dies
            self.dropped_sets += 1
            return None
        entry["parts"][part_index] = chunk
        entry["total"] += len(chunk)
        if entry["total"] > max_message_bytes():
            del self._sets[key]
            self.dropped_sets += 1
            return None
        if len(entry["parts"]) < entry["count"]:
            return None
        whole = b"".join(entry["parts"][i]
                          for i in range(entry["count"]))
        self._last_meta = entry["meta"]
        del self._sets[key]
        return whole

    _last_meta = None

    def pop_meta(self):
        meta, self._last_meta = self._last_meta, None
        return meta

    def pending_sets(self) -> int:
        return len(self._sets)


# -- signed emergency warnings (public channel) ---------------------
# Wire: "EMERGENCY: <text> [sig:<80 base85 chars>]" — the 64-byte
# Ed25519 signature costs 87 wire bytes with its marker, leaving
# 102 bytes of warning text in one 200-byte Meshtastic text.
# Plain emergency splitting is not supported; keep warnings short.
EMERGENCY_SIG_MARKER = " [sig:"
EMERGENCY_MAX_TEXT_BYTES = (
    MAX_TEXT_BYTES - len("EMERGENCY: ") - len(EMERGENCY_SIG_MARKER)
    - 80 - 1)


def sign_emergency_text(text: str, signing_private_key: bytes) -> str:
    """Full wire text for an HA-signed emergency warning."""
    if len(text.encode("utf-8")) > EMERGENCY_MAX_TEXT_BYTES:
        raise ProtocolError(
            f"emergency warning too long to sign: "
            f"{len(text.encode('utf-8'))} bytes, "
            f"max {EMERGENCY_MAX_TEXT_BYTES} bytes")
    sig = sign(signing_private_key,
               b"mlg2/emergency\x00" + text.encode("utf-8"))
    return ("EMERGENCY: " + text + EMERGENCY_SIG_MARKER
            + base64.b85encode(sig).decode("ascii") + "]")


def split_emergency_signature(text: str) -> tuple[str, bytes | None]:
    """(warning text, signature or None) from the part after the
    EMERGENCY: prefix.  A malformed marker is just text."""
    at = text.rfind(EMERGENCY_SIG_MARKER)
    if at < 0 or not text.endswith("]"):
        return text, None
    encoded = text[at + len(EMERGENCY_SIG_MARKER):-1]
    if len(encoded) != 80:
        return text, None
    try:
        sig = base64.b85decode(encoded.encode("ascii"))
    except (ValueError, UnicodeEncodeError):
        return text, None
    if len(sig) != SIGNATURE_BYTES:
        return text, None
    return text[:at], sig


def verify_emergency_text(text: str, public_key: bytes) -> bool:
    """text is the part after EMERGENCY: .  True only if HA signed."""
    warning, sig = split_emergency_signature(text)
    if sig is None:
        return False
    return verify_signature(
        public_key, sig, b"mlg2/emergency\x00" + warning.encode("utf-8"))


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
    # History info string stays mlg1: old sealed records must
    # stay readable across the MLG2 upgrade.
    key = _derive_key(group_key, info=b"mlg1/history/" + group_tag + struct.pack(">H", epoch))
    nonce = os.urandom(NONCE_BYTES)
    ciphertext = ChaCha20Poly1305(key).encrypt(nonce, plaintext, group_tag)
    return base64.b64encode(nonce + ciphertext).decode("ascii")


def open_history_record(*, group_key: bytes, group_tag: bytes, epoch: int,
                        sealed: str) -> bytes:
    # History info string stays mlg1: old sealed records must
    # stay readable across the MLG2 upgrade.
    key = _derive_key(group_key, info=b"mlg1/history/" + group_tag + struct.pack(">H", epoch))
    raw = base64.b64decode(sealed.encode("ascii"))
    try:
        return ChaCha20Poly1305(key).decrypt(raw[:NONCE_BYTES], raw[NONCE_BYTES:], group_tag)
    except InvalidTag as err:
        raise ProtocolError("history record failed authentication") from err


# -- Public Access control channel (MPA1) ---------------------------
# Account/control payloads are sealed to HA's X25519 key with an
# ephemeral app keypair; HA replies sealed to the ephemeral key and
# signed with the Ed25519 signing key.  The app pins the signing
# key on first hello (trust on first use) and refuses a change.
from cryptography.hazmat.primitives.asymmetric.x25519 import (
    X25519PrivateKey,
    X25519PublicKey,
)


def new_x25519_keypair() -> tuple[bytes, bytes]:
    key = X25519PrivateKey.generate()
    private = key.private_bytes(
        serialization.Encoding.Raw, serialization.PrivateFormat.Raw,
        serialization.NoEncryption())
    public = key.public_key().public_bytes(
        serialization.Encoding.Raw, serialization.PublicFormat.Raw)
    return private, public


def x25519_public_key(private_key: bytes) -> bytes:
    return X25519PrivateKey.from_private_bytes(private_key).public_key(
    ).public_bytes(serialization.Encoding.Raw,
                   serialization.PublicFormat.Raw)


def x25519_shared(private_key: bytes, public_key: bytes) -> bytes:
    if len(public_key) != 32:
        raise ProtocolError("bad X25519 public key")
    try:
        shared = X25519PrivateKey.from_private_bytes(
            private_key).exchange(
                X25519PublicKey.from_public_bytes(public_key))
    except ValueError as err:
        raise ProtocolError("bad X25519 public key") from err
    if shared == bytes(32):
        raise ProtocolError("bad X25519 public key")
    return shared


def control_key(shared: bytes, info: bytes) -> bytes:
    return _derive_key(shared, info=b"mpa1/" + info)


def seal_control(key: bytes, plaintext: bytes) -> bytes:
    nonce = os.urandom(NONCE_BYTES)
    return nonce + ChaCha20Poly1305(key).encrypt(
        nonce, plaintext, b"MPA1")


def open_control(key: bytes, sealed: bytes) -> bytes:
    if len(sealed) < NONCE_BYTES + _TAG_BYTES:
        raise ProtocolError("control payload too short")
    try:
        return ChaCha20Poly1305(key).decrypt(
            sealed[:NONCE_BYTES], sealed[NONCE_BYTES:], b"MPA1")
    except InvalidTag as err:
        raise ProtocolError("control payload failed authentication") from err


def seal_with_secret(secret: bytes, info: bytes, plaintext: bytes) -> bytes:
    return seal_control(control_key(secret, info), plaintext)


def open_with_secret(secret: bytes, info: bytes, sealed: bytes) -> bytes:
    return open_control(control_key(secret, info), sealed)
