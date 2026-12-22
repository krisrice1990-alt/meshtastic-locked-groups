"""Admin/head setup over the mesh: claim codes and role bindings.

Pure Python.  A Public Access account proof alone grants nothing
here: authority comes only from a server-side binding created by
claiming a one-time, short-lived code that the top admin showed on
the local setup page (or an admin/head issued).  The binding is tied
to the account secret (by hash, so a deleted-and-recreated username
does not inherit it), expires, can be revoked, and every use is
proof-gated, rate-limited, replay-protected by the account nonce,
and audited.  No Home Assistant password ever travels over the mesh.
"""

from __future__ import annotations

import hashlib
import ipaddress
import hmac
import secrets
import time

ROLES = ("admin", "head", "deputy")
# Deputy is reduced help inside its own body only: no provisioning
# bundles, no roles, no rooms, no deletes, no accounts.
DEPUTY_ACTIONS = {
    "admin_whoami", "admin_list", "admin_diagnostics",
    "admin_rename", "admin_add_member", "admin_remove_member",
    "admin_rotate", "admin_unbind",
}
CLAIM_CODE_TTL_SECONDS = 900            # 15 minutes, single use
BINDING_TTL_SECONDS = 90 * 24 * 3600    # re-claim after 90 days
CLAIM_FAIL_LIMIT = 5
CLAIM_LOCK_SECONDS = 900
ADMIN_RATE_LIMIT = 30                   # admin ops per window/account
ADMIN_RATE_WINDOW_SECONDS = 60
ADMIN_PAGE_SIZE = 6
# Same frame budget as catch-up: 24 control frames of 72 sealed
# bytes.  Signed+sealed admin replies must fit inside it.
ADMIN_MAX_SEALED_REPLY_BYTES = 24 * 72
SEAL_OVERHEAD_BYTES = 28                # nonce + AEAD tag

_ALPHABET = "ABCDEFGHJKMNPQRSTUVWXYZ23456789"  # no look-alikes


def new_claim_code() -> str:
    raw = "".join(secrets.choice(_ALPHABET) for _ in range(12))
    return f"{raw[:4]}-{raw[4:8]}-{raw[8:]}"


def normalize_code(code: str) -> str:
    return "".join(c for c in str(code or "").upper()
                   if c in _ALPHABET)


def code_hash(code: str) -> str:
    return hashlib.sha256(
        ("mesh-admin-claim\0" + normalize_code(code)).encode()
    ).hexdigest()


def secret_hash(account_secret: bytes) -> str:
    """Binds a role to this exact account secret, never stored raw
    in the binding and never sent anywhere."""
    return hashlib.sha256(
        b"mesh-admin-bind\0" + account_secret).hexdigest()


def binding_active(binding: dict, account_secret: bytes,
                   now: float | None = None) -> bool:
    moment = time.time() if now is None else now
    return (
        not binding.get("revoked")
        and float(binding.get("expires_at", 0)) > moment
        and hmac.compare_digest(
            str(binding.get("secret_hash", "")),
            secret_hash(account_secret)))


def code_usable(entry: dict, now: float | None = None) -> bool:
    moment = time.time() if now is None else now
    return (not entry.get("used_at") and not entry.get("revoked")
            and float(entry.get("expires_at", 0)) > moment)


def parse_cursor(raw) -> int:
    try:
        cursor = int(raw or 0)
    except (TypeError, ValueError):
        raise ValueError("bad cursor")
    if cursor < 0 or cursor > 100000:
        raise ValueError("bad cursor")
    return cursor


def page(items: list, cursor: int,
         page_size: int = ADMIN_PAGE_SIZE) -> tuple[list, int, bool]:
    """One small page plus the next cursor; cursor is an offset."""
    chunk = items[cursor:cursor + page_size]
    next_cursor = cursor + len(chunk)
    return chunk, next_cursor, next_cursor < len(items)


# Explicit local ranges only.  ipaddress.is_private also matches
# documentation/reserved ranges (192.0.2.0/24, 203.0.113.0/24),
# so it must not decide who may reach the setup page.
_LOCAL_NETWORKS = tuple(ipaddress.ip_network(cidr) for cidr in (
    "127.0.0.0/8",        # loopback
    "10.0.0.0/8",         # private
    "172.16.0.0/12",      # private
    "192.168.0.0/16",     # private
    "169.254.0.0/16",     # link-local
    "::1/128",            # loopback
    "fc00::/7",           # unique local
    "fe80::/10",          # link-local
))


def is_local_address(source) -> bool:
    """True only for loopback/private/link-local peer addresses."""
    try:
        address = ipaddress.ip_address(str(source or "").strip())
    except ValueError:
        return False
    mapped = getattr(address, "ipv4_mapped", None)
    if mapped is not None:
        address = mapped
    return any(address in network for network in _LOCAL_NETWORKS)


def web_access_decision(enabled: bool, remote: bool,
                        source) -> tuple[bool, str]:
    """Server-side gate for every setup page/action request.

    ``source`` is the actual peer address (request.remote).  Caller
    must never pass a forwarded-for header value here: those are
    spoofable unless HA's own trusted-proxy config rewrote the
    peer address before the request reached us.
    """
    if not enabled:
        return False, ("Web setup page is turned off. Admin/head "
                       "setup still works in the app over the mesh, "
                       "and this can be turned back on there, in "
                       "the integration options, or by automation.")
    if not remote and not is_local_address(source):
        return False, ("Web setup page is local network only. "
                       "Remote access is turned off.")
    return True, ""
