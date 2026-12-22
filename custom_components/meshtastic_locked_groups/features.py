"""Pure-Python feature helpers for Meshtastic Locked Groups.

No Home Assistant imports, no I/O, no wall-clock reads except where a
``now`` argument is optional, and no cryptography dependency: signed
receipts take injected signer/verifier callables (the integration can
pass partials around ``protocol.sign`` / ``protocol.verify_signature``).
Nothing here wires itself into relay, history, or services; callers
decide when a helper runs.  In particular the safety check-in helpers
are opt-in bookkeeping only -- they never gate relay (the removed
presence check-in stays removed).

Wire-text helpers (reaction / quote / location / SOS / HA command)
produce short prefixed plain text that fits inside one locked message
(608 bytes) or, for SOS, one public message (200 bytes).  Parsers
return ``None`` for ordinary chat text and for malformed feature text,
so ingest paths never crash on a member typing a prefix by hand.
Encoders raise ``ValueError`` on invalid input instead of emitting
text the parser would drop.
"""

from __future__ import annotations

import base64
import hashlib
import json
import math
import re
import time
from dataclasses import dataclass, field
from typing import Any, Callable, Iterable, Mapping

__all__ = [
    "MAX_LOCKED_TEXT_BYTES", "MAX_PUBLIC_TEXT_BYTES",
    "DEFAULT_CATCHUP_LIMIT", "MAX_CATCHUP_LIMIT",
    "CatchUpSelection", "select_catchup",
    "RECEIPT_STATUSES", "receipt_payload", "make_signed_receipt",
    "verify_signed_receipt",
    "Reaction", "encode_reaction", "parse_reaction",
    "Quote", "encode_quote", "parse_quote",
    "BlockDecision", "relay_blocklist_check", "is_relay_blocked",
    "LocationPoll", "encode_location_poll", "parse_location_poll",
    "LocationResponse", "encode_location_response",
    "parse_location_response", "update_roster", "roster_status",
    "LOCATION_EXPIRY_SECONDS", "valid_lat_lon",
    "DEFAULT_ALLOWED_HA_SERVICES", "DENIED_HA_DOMAINS",
    "HaCommandValidation", "parse_ha_command", "validate_ha_command",
    "Sos", "encode_sos", "parse_sos",
    "CheckinStatus", "checkin_status", "overdue_checkins",
    "retry_backoff_seconds", "next_retry_at", "schedule_outbox_retry",
    "outbox_due",
]

MAX_LOCKED_TEXT_BYTES = 608   # whole locked message cap (protocol.py)
MAX_PUBLIC_TEXT_BYTES = 200   # one Meshtastic public text
LOCATION_EXPIRY_SECONDS = 3600  # a shared location lives one hour
DEFAULT_CATCHUP_LIMIT = 50
MAX_CATCHUP_LIMIT = 200

_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$")
_ENTITY_RE = re.compile(r"^[a-z][a-z0-9_]*\.[a-z0-9_]+$")
_SERVICE_RE = re.compile(r"^[a-z][a-z0-9_]*$")


def _valid_id(value: Any) -> bool:
    return isinstance(value, str) and bool(_ID_RE.match(value))


def _require_id(value: Any, name: str) -> str:
    if not _valid_id(value):
        raise ValueError(f"{name} must be 1-64 chars of [A-Za-z0-9_-]")
    return value


def _utf8_len(text: str) -> int:
    return len(text.encode("utf-8"))


def _clean_text(text: Any, *, name: str, max_bytes: int) -> str:
    if not isinstance(text, str):
        raise ValueError(f"{name} must be text")
    cleaned = "".join(c for c in text if c == "\n" or c.isprintable())
    cleaned = cleaned.strip()
    if _utf8_len(cleaned) > max_bytes:
        raise ValueError(f"{name} too long: max {max_bytes} bytes")
    return cleaned


def _finite_number(value: Any) -> float | None:
    if isinstance(value, bool) or not isinstance(value, (int, float)):
        return None
    number = float(value)
    return number if math.isfinite(number) else None


# ---------------------------------------------------------------- catch-up

@dataclass(frozen=True)
class CatchUpSelection:
    """One page of missed messages, oldest first."""

    messages: tuple[dict[str, Any], ...]
    next_after_ts: float
    next_after_id: str
    has_more: bool
    total_available: int

    @property
    def truncated(self) -> bool:
        return self.has_more


def _message_id(message: Mapping[str, Any]) -> str:
    for key in ("id", "message_id"):
        value = message.get(key)
        if value is not None:
            return str(value)
    return ""


def _message_ts(message: Mapping[str, Any]) -> float:
    for key in ("ts", "timestamp", "created_at"):
        number = _finite_number(message.get(key))
        if number is not None:
            return number
    return 0.0


def _message_size(message: Mapping[str, Any]) -> int:
    number = _finite_number(message.get("size_bytes"))
    if number is not None and number >= 0:
        return int(number)
    text = message.get("text", message.get("body", ""))
    return _utf8_len(text) if isinstance(text, str) else 0


def select_catchup(
    messages: Iterable[Mapping[str, Any]],
    *,
    after_ts: float = 0,
    after_id: str = "",
    limit: int = DEFAULT_CATCHUP_LIMIT,
    max_bytes: int | None = None,
    exclude_ids: Iterable[Any] = (),
    exclude_sender_id: Any = None,
) -> CatchUpSelection:
    """Select the next catch-up page after a (ts, id) cursor.

    Messages sort by (timestamp, id); duplicates by id keep the first
    in that order.  ``limit`` is clamped to 1..MAX_CATCHUP_LIMIT -- a
    returning member can never pull an unbounded history dump over the
    mesh in one page.  ``max_bytes`` stops the page before it would
    exceed the byte budget, except that a single first message is
    always included so one oversized record cannot deadlock paging.
    Feed ``next_after_ts``/``next_after_id`` back in for the next page
    while ``has_more`` is true.  Input dicts are returned as-is and
    never mutated.
    """
    cap = max(1, min(int(limit), MAX_CATCHUP_LIMIT))
    excluded = {str(value) for value in exclude_ids}
    cursor = (float(after_ts), str(after_id))
    ordered = sorted(
        (m for m in messages if isinstance(m, Mapping)),
        key=lambda m: (_message_ts(m), _message_id(m)))
    available: list[dict[str, Any]] = []
    seen: set[str] = set()
    for message in ordered:
        message_id = _message_id(message)
        if not message_id or message_id in seen or message_id in excluded:
            continue
        if (_message_ts(message), message_id) <= cursor:
            continue
        if exclude_sender_id is not None:
            sender = message.get("sender_id", message.get("member_id"))
            if sender is not None and str(sender) == str(exclude_sender_id):
                continue
        seen.add(message_id)
        available.append(dict(message))

    page: list[dict[str, Any]] = []
    used_bytes = 0
    for message in available:
        if len(page) >= cap:
            break
        size = _message_size(message)
        if (max_bytes is not None and page
                and used_bytes + size > int(max_bytes)):
            break
        page.append(message)
        used_bytes += size

    if page:
        next_ts = _message_ts(page[-1])
        next_id = _message_id(page[-1])
    else:
        next_ts, next_id = cursor
    return CatchUpSelection(
        messages=tuple(page),
        next_after_ts=next_ts,
        next_after_id=next_id,
        has_more=len(page) < len(available),
        total_available=len(available),
    )


# ------------------------------------------------------------ signed receipt

RECEIPT_STATUSES = ("delivered", "read")
_RECEIPT_DOMAIN = b"mlg2/receipt\x00"


def _receipt_fields(receipt: Mapping[str, Any]) -> dict[str, Any]:
    status = receipt.get("status")
    if status not in RECEIPT_STATUSES:
        raise ValueError(f"receipt status must be one of {RECEIPT_STATUSES}")
    ts = _finite_number(receipt.get("ts"))
    if ts is None or ts < 0:
        raise ValueError("receipt ts must be a non-negative number")
    member_id = receipt.get("member_id")
    if isinstance(member_id, bool) or not isinstance(member_id, int) \
            or member_id < 0:
        raise ValueError("receipt member_id must be a non-negative int")
    return {
        "group_tag": _require_id(receipt.get("group_tag"), "group_tag"),
        "message_id": _require_id(receipt.get("message_id"), "message_id"),
        "member_id": member_id,
        "status": status,
        "ts": int(ts),
    }


def receipt_payload(receipt: Mapping[str, Any]) -> bytes:
    """Canonical bytes a receipt signature covers (domain-separated)."""
    fields = _receipt_fields(receipt)
    canonical = json.dumps(
        fields, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return _RECEIPT_DOMAIN + canonical


def make_signed_receipt(
    *,
    group_tag: str,
    message_id: str,
    member_id: int,
    status: str,
    signer: Callable[[bytes], bytes],
    ts: float | None = None,
) -> dict[str, Any]:
    """Build a receipt dict with a base64 signature over its payload.

    ``signer`` maps payload bytes to signature bytes, e.g.
    ``lambda data: protocol.sign(private_seed, data)``.
    """
    receipt: dict[str, Any] = {
        "group_tag": group_tag,
        "message_id": message_id,
        "member_id": member_id,
        "status": status,
        "ts": int(time.time() if ts is None else ts),
    }
    fields = _receipt_fields(receipt)
    signature = signer(receipt_payload(fields))
    if not isinstance(signature, (bytes, bytearray)) or not signature:
        raise ValueError("signer must return non-empty signature bytes")
    fields["signature"] = base64.b64encode(bytes(signature)).decode("ascii")
    return fields


def verify_signed_receipt(
    receipt: Any,
    verifier: Callable[[bytes, bytes], bool],
) -> bool:
    """True only if fields are valid and ``verifier(sig, payload)`` passes.

    ``verifier`` maps (signature, payload) to bool, e.g.
    ``lambda sig, data: protocol.verify_signature(public, sig, data)``.
    Any malformed field, bad base64, or verifier error is a False,
    never an exception -- forged receipts are expected input.
    """
    if not isinstance(receipt, Mapping):
        return False
    try:
        payload = receipt_payload(receipt)
        signature = base64.b64decode(
            str(receipt.get("signature", "")).encode("ascii"), validate=True)
    except (ValueError, TypeError):
        return False
    if not signature:
        return False
    try:
        return bool(verifier(signature, payload))
    except Exception:
        return False


# ------------------------------------------------------------ reaction/quote

@dataclass(frozen=True)
class Reaction:
    target_id: str
    emoji: str


def encode_reaction(target_id: str, emoji: str) -> str:
    """``react:<target_id>:<emoji>`` -- one short locked message."""
    _require_id(target_id, "target_id")
    if not isinstance(emoji, str):
        raise ValueError("emoji must be text")
    emoji = emoji.strip()
    if not emoji or len(emoji) > 16 or ":" in emoji \
            or any(c.isspace() or not c.isprintable() for c in emoji):
        raise ValueError("emoji must be 1-16 printable chars, no colon/space")
    return f"react:{target_id}:{emoji}"


def parse_reaction(text: Any) -> Reaction | None:
    if not isinstance(text, str) or not text.startswith("react:"):
        return None
    parts = text.split(":", 2)
    if len(parts) != 3 or not _valid_id(parts[1]):
        return None
    try:
        encode_reaction(parts[1], parts[2])
    except ValueError:
        return None
    return Reaction(target_id=parts[1], emoji=parts[2].strip())


@dataclass(frozen=True)
class Quote:
    target_id: str
    quoted: str
    text: str


def encode_quote(
    target_id: str,
    quoted: str,
    text: str,
    *,
    max_bytes: int = MAX_LOCKED_TEXT_BYTES,
    max_quoted_chars: int = 80,
) -> str:
    """``quote:<id>:<quoted utf8 len>:<quoted><reply>``.

    The quoted snippet is truncated to ``max_quoted_chars`` so the
    reply itself keeps the airtime; the byte-length prefix makes the
    snippet/reply boundary exact even when either contains colons or
    newlines.  Raises if the reply alone cannot fit ``max_bytes``.
    """
    _require_id(target_id, "target_id")
    snippet = _clean_text(quoted, name="quoted", max_bytes=max_bytes)
    snippet = snippet[:max(0, int(max_quoted_chars))].rstrip()
    reply = _clean_text(text, name="text", max_bytes=max_bytes)
    if not reply:
        raise ValueError("quote reply text is empty")
    wire = f"quote:{target_id}:{_utf8_len(snippet)}:{snippet}{reply}"
    if _utf8_len(wire) > max_bytes:
        raise ValueError(f"quote too long: max {max_bytes} bytes")
    return wire


def parse_quote(text: Any) -> Quote | None:
    if not isinstance(text, str) or not text.startswith("quote:"):
        return None
    parts = text.split(":", 3)
    if len(parts) != 4 or not _valid_id(parts[1]) \
            or not parts[2].isdigit():
        return None
    quoted_len = int(parts[2])
    raw = parts[3].encode("utf-8")
    if quoted_len > len(raw):
        return None
    try:
        quoted = raw[:quoted_len].decode("utf-8")
        reply = raw[quoted_len:].decode("utf-8")
    except UnicodeDecodeError:
        return None
    if not reply.strip():
        return None
    return Quote(target_id=parts[1], quoted=quoted, text=reply)


# ------------------------------------------------------------- relay blocklist

@dataclass(frozen=True)
class BlockDecision:
    blocked: bool
    reason: str = ""
    entry: Any = None


_BLOCK_ID_FIELDS = ("node_id", "member_id", "user_id", "sender_id", "id")


def relay_blocklist_check(
    *,
    blocklist: Iterable[Any],
    node_id: Any = None,
    member_id: Any = None,
    user_id: Any = None,
    now: float | None = None,
) -> BlockDecision:
    """Decide whether a sender is blocklisted for relay.

    Entries may be bare ids (matched against any supplied sender id)
    or dicts with node_id/member_id/user_id/sender_id/id plus an
    optional ``expires_at`` (expired entries do not block) and
    ``reason``.  Display names are deliberately not matched: names are
    spoofable on the mesh, so only stable ids can block a relay.
    """
    sender_ids = {str(v) for v in (node_id, member_id, user_id)
                  if v is not None and str(v) != ""}
    if not sender_ids:
        return BlockDecision(False)
    moment = time.time() if now is None else float(now)
    for entry in blocklist or ():
        if isinstance(entry, Mapping):
            expires = _finite_number(entry.get("expires_at"))
            if expires is not None and expires <= moment:
                continue
            entry_ids = {str(entry[f]) for f in _BLOCK_ID_FIELDS
                         if entry.get(f) is not None and str(entry[f]) != ""}
            if sender_ids & entry_ids:
                return BlockDecision(
                    True, str(entry.get("reason") or "blocklisted"), entry)
        elif entry is not None and str(entry) in sender_ids:
            return BlockDecision(True, "blocklisted", entry)
    return BlockDecision(False)


def is_relay_blocked(**kwargs: Any) -> bool:
    return relay_blocklist_check(**kwargs).blocked


# ------------------------------------------------------- location poll/roster

@dataclass(frozen=True)
class LocationPoll:
    poll_id: str
    expires_at: int | None = None


def valid_lat_lon(latitude: Any, longitude: Any) -> tuple[float, float] | None:
    """(lat, lon) only for finite in-range numbers (no bool/str/nan)."""
    return _valid_lat_lon(latitude, longitude)


def _clean_location(location: Any, *, now: float) -> dict[str, Any] | None:
    """Stored location dict if still valid at ``now``, else None.

    Expiry is hard: ``expires_at`` when stored, else ts + one hour
    for legacy rows.  Non-finite / out-of-range coordinates, a
    missing timestamp, or a passed expiry all drop the location --
    a stale position must never be shown as current.
    """
    if isinstance(location, LocationResponse):
        raw: Mapping[str, Any] = {
            "latitude": location.latitude,
            "longitude": location.longitude,
            "accuracy_m": location.accuracy_m,
            "ts": location.ts, "poll_id": location.poll_id}
    elif isinstance(location, Mapping):
        raw = location
    else:
        return None
    coords = _valid_lat_lon(raw.get("latitude"), raw.get("longitude"))
    if coords is None:
        return None
    ts = _finite_number(raw.get("ts"))
    if ts is None or ts < 0:
        return None
    ts = min(ts, float(now))
    expires = _finite_number(raw.get("expires_at"))
    if expires is None:
        expires = ts + LOCATION_EXPIRY_SECONDS
    expires = min(expires, ts + LOCATION_EXPIRY_SECONDS) \
        if raw.get("expires_at") is not None else expires
    if expires <= float(now):
        return None
    accuracy = raw.get("accuracy_m")
    if accuracy is not None:
        accuracy = _finite_number(accuracy)
        if accuracy is None or accuracy < 0:
            return None
    return {"latitude": coords[0], "longitude": coords[1],
            "accuracy_m": accuracy, "ts": int(ts),
            "expires_at": int(expires),
            "poll_id": raw.get("poll_id")}


def encode_location_poll(poll_id: str, *, expires_at: float | None = None) -> str:
    """``locpoll:<poll_id>[:<expires_at>]`` -- asks members to reply
    with a location response.  Asking is all this does; whether a
    member answers is their app's / their choice."""
    _require_id(poll_id, "poll_id")
    if expires_at is None:
        return f"locpoll:{poll_id}"
    expiry = _finite_number(expires_at)
    if expiry is None or expiry < 0:
        raise ValueError("expires_at must be a non-negative number")
    return f"locpoll:{poll_id}:{int(expiry)}"


def parse_location_poll(text: Any, *, now: float | None = None) -> LocationPoll | None:
    if not isinstance(text, str) or not text.startswith("locpoll:"):
        return None
    parts = text.split(":")
    if len(parts) not in (2, 3) or not _valid_id(parts[1]):
        return None
    expires_at = None
    if len(parts) == 3:
        if not parts[2].isdigit():
            return None
        expires_at = int(parts[2])
        if now is not None and expires_at <= float(now):
            return None  # stale poll: do not answer it
    return LocationPoll(poll_id=parts[1], expires_at=expires_at)


@dataclass(frozen=True)
class LocationResponse:
    poll_id: str
    latitude: float
    longitude: float
    accuracy_m: float | None = None
    ts: int | None = None


def _valid_lat_lon(latitude: Any, longitude: Any) -> tuple[float, float] | None:
    lat = _finite_number(latitude)
    lon = _finite_number(longitude)
    if lat is None or lon is None or not -90 <= lat <= 90 \
            or not -180 <= lon <= 180:
        return None
    return lat, lon


def encode_location_response(
    poll_id: str,
    latitude: float,
    longitude: float,
    *,
    accuracy_m: float | None = None,
    ts: float | None = None,
) -> str:
    """``loc:<poll_id>:<lat>,<lon>[:<accuracy_m>[:<ts>]]`` (6dp ~0.1m)."""
    _require_id(poll_id, "poll_id")
    coords = _valid_lat_lon(latitude, longitude)
    if coords is None:
        raise ValueError("latitude/longitude out of range")
    wire = f"loc:{poll_id}:{coords[0]:.6f},{coords[1]:.6f}"
    if accuracy_m is not None or ts is not None:
        accuracy = _finite_number(accuracy_m) if accuracy_m is not None else None
        if accuracy_m is not None and (accuracy is None or accuracy < 0):
            raise ValueError("accuracy_m must be non-negative")
        wire += f":{accuracy:.0f}" if accuracy is not None else ":"
    if ts is not None:
        stamp = _finite_number(ts)
        if stamp is None or stamp < 0:
            raise ValueError("ts must be a non-negative number")
        wire += f":{int(stamp)}"
    return wire


def parse_location_response(text: Any) -> LocationResponse | None:
    if not isinstance(text, str) or not text.startswith("loc:"):
        return None
    parts = text.split(":")
    if len(parts) not in (3, 4, 5) or not _valid_id(parts[1]):
        return None
    coord_parts = parts[2].split(",")
    if len(coord_parts) != 2:
        return None
    try:
        coords = _valid_lat_lon(float(coord_parts[0]), float(coord_parts[1]))
    except ValueError:
        return None
    if coords is None:
        return None
    accuracy = None
    if len(parts) >= 4 and parts[3] != "":
        try:
            accuracy = float(parts[3])
        except ValueError:
            return None
        if not math.isfinite(accuracy) or accuracy < 0:
            return None
    ts = None
    if len(parts) == 5:
        if not parts[4].isdigit():
            return None
        ts = int(parts[4])
    return LocationResponse(
        poll_id=parts[1], latitude=coords[0], longitude=coords[1],
        accuracy_m=accuracy, ts=ts)


def update_roster(
    roster: Mapping[Any, Any] | None,
    member_id: Any,
    *,
    now: float,
    name: str | None = None,
    location: LocationResponse | Mapping[str, Any] | None = None,
) -> dict[str, dict[str, Any]]:
    """Return a new roster dict with one member's last-seen updated.

    Roster shape: ``{member_id_str: {member_id, name, last_seen,
    location|None}}`` -- plain JSON-able data the caller may persist.
    The input roster is not mutated.  A location is stored only when
    the caller passes one (i.e. the member answered a poll); a plain
    sighting never invents or clears a stored location.
    """
    moment = _finite_number(now)
    if moment is None or moment < 0:
        raise ValueError("now must be a non-negative number")
    updated: dict[str, dict[str, Any]] = {
        str(key): dict(value) if isinstance(value, Mapping) else {}
        for key, value in (roster or {}).items()
    }
    for entry_copy in updated.values():
        # Expired/invalid locations do not survive a roster write.
        entry_copy["location"] = _clean_location(
            entry_copy.get("location"), now=moment)
    key = str(member_id)
    entry = dict(updated.get(key) or {})
    entry["member_id"] = member_id
    entry["last_seen"] = int(moment)
    if name is not None:
        entry["name"] = str(name)[:64]
    entry.setdefault("name", "")
    entry.setdefault("location", None)
    if location is not None:
        if isinstance(location, LocationResponse):
            location = {"latitude": location.latitude,
                        "longitude": location.longitude,
                        "accuracy_m": location.accuracy_m,
                        "ts": location.ts, "poll_id": location.poll_id}
        if not isinstance(location, Mapping):
            raise ValueError("location must be a LocationResponse or dict")
        coords = _valid_lat_lon(
            location.get("latitude"), location.get("longitude"))
        if coords is None:
            raise ValueError("latitude/longitude out of range")
        accuracy = location.get("accuracy_m")
        if accuracy is not None:
            accuracy = _finite_number(accuracy)
            if accuracy is None or accuracy < 0:
                raise ValueError("accuracy_m must be non-negative")
        shared_at = int(moment)
        expires = _finite_number(location.get("expires_at"))
        entry["location"] = {
            "latitude": coords[0], "longitude": coords[1],
            "accuracy_m": accuracy, "ts": shared_at,
            "expires_at": int(min(
                shared_at + LOCATION_EXPIRY_SECONDS,
                expires if expires is not None
                else shared_at + LOCATION_EXPIRY_SECONDS)),
            "poll_id": location.get("poll_id"),
        }
    updated[key] = entry
    return updated


def roster_status(
    roster: Mapping[Any, Any] | None,
    *,
    now: float,
    stale_after_seconds: float = 3600,
    member_ids: Iterable[Any] = (),
) -> list[dict[str, Any]]:
    """Last-seen rows sorted most-recent first, never-seen last.

    ``member_ids`` names everyone who should be on the roster;
    members with no sighting appear as status ``never`` instead of
    silently missing.  Status is ``online`` within
    ``stale_after_seconds`` of ``now``, else ``stale``.
    """
    moment = float(now)
    rows: dict[str, dict[str, Any]] = {}
    for key, value in (roster or {}).items():
        entry = value if isinstance(value, Mapping) else {}
        last_seen = _finite_number(entry.get("last_seen"))
        age = None if last_seen is None else max(0.0, moment - last_seen)
        rows[str(key)] = {
            "member_id": entry.get("member_id", key),
            "name": entry.get("name", ""),
            "last_seen": None if last_seen is None else int(last_seen),
            "age_seconds": None if age is None else int(age),
            "status": ("never" if age is None
                       else "online" if age <= stale_after_seconds
                       else "stale"),
            "location": _clean_location(entry.get("location"), now=moment),
        }
    for member_id in member_ids:
        rows.setdefault(str(member_id), {
            "member_id": member_id, "name": "", "last_seen": None,
            "age_seconds": None, "status": "never", "location": None,
        })
    return sorted(
        rows.values(),
        key=lambda row: (row["last_seen"] is None,
                         -(row["last_seen"] or 0),
                         str(row["member_id"])))


# ------------------------------------------------------------- HA command gate

# Allowlist, not blocklist, is the gate: only these domain/service
# pairs may ever run from a mesh command, and only for an admin.
# Anything that can execute code, open a door, or disarm a panel is
# absent here AND hard-denied below, so even a caller-supplied custom
# allowlist cannot widen into it.
DEFAULT_ALLOWED_HA_SERVICES: dict[str, frozenset[str]] = {
    "light": frozenset({"turn_on", "turn_off", "toggle"}),
    "switch": frozenset({"turn_on", "turn_off", "toggle"}),
    "fan": frozenset({"turn_on", "turn_off", "toggle", "set_percentage"}),
    "climate": frozenset({"set_temperature", "set_hvac_mode",
                          "turn_on", "turn_off"}),
    "media_player": frozenset({"media_play", "media_pause", "media_stop",
                               "volume_set", "turn_on", "turn_off"}),
    "scene": frozenset({"turn_on"}),
    "input_boolean": frozenset({"turn_on", "turn_off", "toggle"}),
    "vacuum": frozenset({"start", "pause", "stop", "return_to_base"}),
    "notify": frozenset({"send_message"}),
}

DENIED_HA_DOMAINS = frozenset({
    "shell_command", "command_line", "python_script", "rest_command",
    "lock", "alarm_control_panel", "cover", "homeassistant", "hassio",
    "automation", "script", "system_log", "logger", "recorder",
    "frontend", "person", "device_tracker", "update", "backup",
    "meshtastic", "meshtastic_locked_groups",
})

_MAX_COMMAND_DATA_KEYS = 16
_MAX_COMMAND_STRING = 200


@dataclass(frozen=True)
class HaCommandValidation:
    ok: bool
    domain: str = ""
    service: str = ""
    entity_id: str = ""
    data: dict[str, Any] = field(default_factory=dict)
    errors: tuple[str, ...] = ()


def parse_ha_command(text: Any) -> dict[str, Any] | None:
    """Parse ``ha:<domain>.<service>:<entity_id>[:<json data>]``.

    Returns a command dict for validate_ha_command, or None for
    ordinary chat / malformed text.  Parsing proves nothing about
    permission -- validation is the gate.
    """
    if not isinstance(text, str) or not text.startswith("ha:"):
        return None
    parts = text.split(":", 3)
    if len(parts) < 3 or "." not in parts[1]:
        return None
    domain, _, service = parts[1].partition(".")
    command: dict[str, Any] = {
        "domain": domain.strip().lower(),
        "service": service.strip().lower(),
        "entity_id": parts[2].strip().lower(),
    }
    if len(parts) == 4 and parts[3].strip():
        try:
            data = json.loads(parts[3])
        except ValueError:
            return None
        if not isinstance(data, dict):
            return None
        command["data"] = data
    return command


def _command_data_errors(data: Any) -> list[str]:
    if data is None:
        return []
    if not isinstance(data, Mapping):
        return ["service data must be an object"]
    if len(data) > _MAX_COMMAND_DATA_KEYS:
        return ["service data has too many keys"]
    errors: list[str] = []

    def walk(value: Any, depth: int) -> None:
        if depth > 3:
            errors.append("service data nested too deep")
        elif isinstance(value, Mapping):
            for key, item in value.items():
                if not isinstance(key, str) or not _SERVICE_RE.match(key):
                    errors.append(f"bad service data key: {key!r}")
                walk(item, depth + 1)
        elif isinstance(value, (list, tuple)):
            if len(value) > 16:
                errors.append("service data list too long")
            for item in value:
                walk(item, depth + 1)
        elif isinstance(value, str):
            if len(value) > _MAX_COMMAND_STRING:
                errors.append("service data string too long")
        elif value is not None and not isinstance(value, (bool, int, float)):
            errors.append("service data value type not allowed")
        elif isinstance(value, float) and not math.isfinite(value):
            errors.append("service data number not finite")

    walk(data, 0)
    # Target keys inside data could redirect the call at another
    # entity when a caller merges data into the service call; the
    # validated entity_id is the only target allowed.
    for key in ("entity_id", "target", "area_id", "device_id", "label_id"):
        if key in data:
            errors.append(f"service data may not set {key}")
    # Range-check the common numeric fields so a mesh command cannot
    # push absurd values at a device.
    for key, low, high in (("brightness", 0, 255),
                           ("brightness_pct", 0, 100),
                           ("percentage", 0, 100),
                           ("volume_level", 0, 1),
                           ("temperature", -50, 60)):
        if key in data:
            number = _finite_number(data[key])
            if number is None or not low <= number <= high:
                errors.append(f"{key} out of range {low}-{high}")
    return errors


def validate_ha_command(
    command: Mapping[str, Any] | str | None,
    *,
    is_admin: bool,
    allowlist: Mapping[str, Iterable[str]] | None = None,
) -> HaCommandValidation:
    """Gate a mesh-originated HA service call.  Fail-closed.

    All must hold: caller is an admin; domain/service is on the
    allowlist (default DEFAULT_ALLOWED_HA_SERVICES); domain is not
    hard-denied (shell/lock/alarm and friends, even if a custom
    allowlist names them); entity_id is well-formed and belongs to
    the service domain (notify excepted: its entity is the notify
    target); service data is small, plain, and in range.  This only
    validates -- executing the call is the caller's job, after this
    returns ok.
    """
    if isinstance(command, str):
        parsed = parse_ha_command(command)
        command = parsed if parsed is not None else {}
    if not isinstance(command, Mapping):
        command = {}
    domain = str(command.get("domain") or "").strip().lower()
    service = str(command.get("service") or "").strip().lower()
    entity_id = str(command.get("entity_id") or "").strip().lower()
    data = command.get("data") or {}
    errors: list[str] = []

    if not is_admin:
        errors.append("admin only")
    if not _SERVICE_RE.match(domain) or not _SERVICE_RE.match(service):
        errors.append("bad domain/service")
    elif domain in DENIED_HA_DOMAINS:
        errors.append(f"domain denied: {domain}")
    else:
        allowed = DEFAULT_ALLOWED_HA_SERVICES if allowlist is None else {
            str(d).lower(): {str(s).lower() for s in services}
            for d, services in allowlist.items()
        }
        if service not in allowed.get(domain, frozenset()):
            errors.append(f"service not allowlisted: {domain}.{service}")
    if not _ENTITY_RE.match(entity_id):
        errors.append("bad entity_id")
    elif entity_id.split(".", 1)[0] != domain:
        errors.append("entity_id domain does not match service domain")
    errors.extend(_command_data_errors(data))
    return HaCommandValidation(
        ok=not errors, domain=domain, service=service,
        entity_id=entity_id,
        data=dict(data) if isinstance(data, Mapping) else {},
        errors=tuple(errors))


# ---------------------------------------------------------------------- SOS

@dataclass(frozen=True)
class Sos:
    text: str = ""
    latitude: float | None = None
    longitude: float | None = None


_SOS_RE = re.compile(
    r"^\s*(?:SOS|MAYDAY)\b"
    r"(?:\s*@\s*(-?\d+(?:\.\d+)?)\s*,\s*(-?\d+(?:\.\d+)?))?"
    r"\s*(?::|-)?\s*(.*?)\s*$",
    re.IGNORECASE | re.DOTALL)


def encode_sos(
    text: str = "",
    *,
    latitude: float | None = None,
    longitude: float | None = None,
    max_bytes: int = MAX_PUBLIC_TEXT_BYTES,
) -> str:
    """``SOS [@lat,lon][: text]`` fitting one public text message."""
    cleaned = _clean_text(text, name="sos text", max_bytes=max_bytes)
    wire = "SOS"
    if latitude is not None or longitude is not None:
        coords = _valid_lat_lon(latitude, longitude)
        if coords is None:
            raise ValueError("latitude/longitude out of range")
        wire += f" @{coords[0]:.6f},{coords[1]:.6f}"
    if cleaned:
        wire += f": {cleaned}"
    if _utf8_len(wire) > max_bytes:
        raise ValueError(f"SOS too long: max {max_bytes} bytes")
    return wire


def parse_sos(text: Any) -> Sos | None:
    """Parse a leading SOS/MAYDAY.  Mid-message mentions, words like
    'sossage', and EMERGENCY: warnings (a separate verified path) do
    not parse as SOS.  Out-of-range coordinates reject the whole SOS
    rather than silently dropping the position."""
    if not isinstance(text, str):
        return None
    match = _SOS_RE.match(text)
    if not match:
        return None
    latitude = longitude = None
    if match.group(1) is not None:
        coords = _valid_lat_lon(float(match.group(1)), float(match.group(2)))
        if coords is None:
            return None
        latitude, longitude = coords
    return Sos(text=match.group(3).strip(),
               latitude=latitude, longitude=longitude)


# ---------------------------------------------------------- safety check-in

@dataclass(frozen=True)
class CheckinStatus:
    member_id: Any
    status: str            # ok | due | overdue | never
    last_checkin_at: int | None
    due_at: int | None
    overdue_by_seconds: int = 0


def checkin_status(
    last_checkin_at: float | None,
    *,
    now: float,
    interval_seconds: float,
    grace_seconds: float = 0,
    member_id: Any = None,
) -> CheckinStatus:
    """Opt-in safety check-in state for one member.

    ``due`` inside the grace window after the interval, ``overdue``
    past interval+grace, ``never`` when no check-in was ever recorded
    (never counts as overdue on its own -- enrolment time is the
    caller's baseline if they want that).  Bookkeeping only: this
    never gates relay or chat.
    """
    interval = _finite_number(interval_seconds)
    grace = _finite_number(grace_seconds)
    if interval is None or interval <= 0:
        raise ValueError("interval_seconds must be positive")
    if grace is None or grace < 0:
        raise ValueError("grace_seconds must be non-negative")
    last = _finite_number(last_checkin_at)
    if last is None:
        return CheckinStatus(member_id, "never", None, None, 0)
    due_at = last + interval
    moment = float(now)
    if moment < due_at:
        status, overdue_by = "ok", 0
    elif moment < due_at + grace:
        status, overdue_by = "due", 0
    else:
        status = "overdue"
        overdue_by = int(moment - (due_at + grace))
    return CheckinStatus(
        member_id=member_id, status=status, last_checkin_at=int(last),
        due_at=int(due_at), overdue_by_seconds=overdue_by)


def overdue_checkins(
    checkins: Mapping[Any, Any] | Iterable[Mapping[str, Any]],
    *,
    now: float,
    interval_seconds: float,
    grace_seconds: float = 0,
) -> list[CheckinStatus]:
    """Overdue members only, most overdue first.

    Accepts ``{member_id: last_checkin_ts}`` or rows of
    ``{member_id, last_checkin_at, interval_seconds?, grace_seconds?,
    enabled?}``; disabled rows are skipped, per-row interval/grace
    override the defaults.
    """
    if isinstance(checkins, Mapping):
        rows = [{"member_id": key, "last_checkin_at": value}
                for key, value in checkins.items()]
    else:
        rows = [row for row in checkins if isinstance(row, Mapping)]
    overdue: list[CheckinStatus] = []
    for row in rows:
        if row.get("enabled") is False:
            continue
        status = checkin_status(
            row.get("last_checkin_at", row.get("last_checkin")),
            now=now,
            interval_seconds=row.get("interval_seconds", interval_seconds),
            grace_seconds=row.get("grace_seconds", grace_seconds),
            member_id=row.get("member_id", row.get("id")))
        if status.status == "overdue":
            overdue.append(status)
    return sorted(overdue, key=lambda s: -s.overdue_by_seconds)


# -------------------------------------------------------------------- outbox

def retry_backoff_seconds(
    attempt: int,
    *,
    base_seconds: float = 30,
    factor: float = 2,
    cap_seconds: float = 3600,
    jitter_key: str | None = None,
) -> float:
    """Delay before retry number ``attempt`` (1 = first retry).

    Exponential ``base * factor**(attempt-1)`` clamped to the cap.
    ``attempt`` <= 0 means no failure yet: due now (0).  Optional
    jitter is deterministic in ``jitter_key`` (e.g. the outbox id):
    +/-25% spread so a gateway outage does not make every queued
    message retry in the same second, while tests and restarts see
    the same schedule for the same entry.
    """
    attempts = int(attempt)
    if attempts <= 0:
        return 0.0
    base = _finite_number(base_seconds)
    growth = _finite_number(factor)
    cap = _finite_number(cap_seconds)
    if base is None or base <= 0 or growth is None or growth < 1 \
            or cap is None or cap <= 0:
        raise ValueError("base/cap must be positive and factor >= 1")
    delay = min(cap, base * growth ** (min(attempts, 64) - 1))
    if jitter_key:
        digest = hashlib.sha256(str(jitter_key).encode("utf-8")).digest()
        fraction = int.from_bytes(digest[:4], "big") / 0xFFFFFFFF
        delay *= 0.75 + 0.5 * fraction
        delay = min(cap, delay)
    return delay


def next_retry_at(
    *,
    now: float,
    attempt: int,
    base_seconds: float = 30,
    factor: float = 2,
    cap_seconds: float = 3600,
    jitter_key: str | None = None,
) -> float:
    return float(now) + retry_backoff_seconds(
        attempt, base_seconds=base_seconds, factor=factor,
        cap_seconds=cap_seconds, jitter_key=jitter_key)


def schedule_outbox_retry(
    entry: Mapping[str, Any],
    *,
    now: float,
    max_attempts: int = 8,
    base_seconds: float = 30,
    factor: float = 2,
    cap_seconds: float = 3600,
) -> dict[str, Any]:
    """New entry dict after a failed send: attempts+1 and next due
    time, or status ``dead`` once ``max_attempts`` is reached so the
    caller can surface it instead of retrying forever.  The input
    entry is not mutated."""
    updated = dict(entry)
    attempts = int(updated.get("attempts") or 0) + 1
    updated["attempts"] = attempts
    updated["last_attempt_at"] = int(now)
    if attempts >= max(1, int(max_attempts)):
        updated["status"] = "dead"
        updated["next_attempt_at"] = None
    else:
        updated["status"] = "pending"
        updated["next_attempt_at"] = next_retry_at(
            now=now, attempt=attempts, base_seconds=base_seconds,
            factor=factor, cap_seconds=cap_seconds,
            jitter_key=str(updated.get("id") or "") or None)
    return updated


_OUTBOX_DONE = frozenset({"sent", "delivered", "dead", "cancelled", "canceled"})


def outbox_due(
    entries: Iterable[Mapping[str, Any]],
    *,
    now: float,
    max_attempts: int = 8,
    limit: int | None = None,
) -> list[dict[str, Any]]:
    """Entries due to (re)send at ``now``, most urgent first.

    Due = status pending/failed (or unset), attempts below
    ``max_attempts``, and next_attempt_at unset or <= now.  Order:
    higher ``priority`` first, then earliest next_attempt_at, then
    earliest created_at.  Sent/dead/cancelled entries never come
    back.  Returned dicts are copies.
    """
    moment = float(now)
    due: list[dict[str, Any]] = []
    for entry in entries or ():
        if not isinstance(entry, Mapping):
            continue
        status = str(entry.get("status") or "pending").lower()
        if status in _OUTBOX_DONE:
            continue
        if int(entry.get("attempts") or 0) >= max(1, int(max_attempts)):
            continue
        next_at = _finite_number(entry.get("next_attempt_at"))
        if next_at is not None and next_at > moment:
            continue
        due.append(dict(entry))
    due.sort(key=lambda e: (
        -(_finite_number(e.get("priority")) or 0),
        _finite_number(e.get("next_attempt_at")) or 0,
        _finite_number(e.get("created_at")) or 0,
        str(e.get("id") or ""),
    ))
    if limit is not None:
        due = due[:max(0, int(limit))]
    return due
