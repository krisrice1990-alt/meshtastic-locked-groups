"""Public Access accounts.  Pure Python: no Home Assistant imports.

Everybody makes their own account in the app (username + password)
and logs in over the mesh.  The password itself never travels and
is never stored: the app derives a verifier from it (PBKDF2) and
sends that verifier sealed to HA's X25519 key; HA stores the
verifier (password-equivalent inside HA storage, never shown) and
the account secret the app generated.  Login on a new phone works
with username + password: HA checks the verifier and returns the
account secret sealed to the phone's ephemeral key.  A recovery
code shown once at signup can set a new password; there is no
email/internet reset.

Private and group chats here are ordinary locked Groups
(kind public_private / public_group) relayed by the existing
MLG2 path.  Chat keys are delivered to each account sealed under
that account's secret.  No admin surface shows message content.
"""

from __future__ import annotations

import base64
import hashlib
import hmac
import re
import time
from dataclasses import dataclass, field
from typing import Any

MAX_ACCOUNTS = 500
MAX_PENDING_REQUESTS = 20
MAX_GROUPS_CREATED = 20
MAX_GROUP_MEMBERS = 50
MAX_CONTACTS = 200
LOGIN_FAIL_LIMIT = 5
LOGIN_LOCK_SECONDS = 900
RECOVERY_FAIL_LIMIT = 5
RECOVERY_LOCK_SECONDS = 900
REPORTS_PER_HOUR = 10
SIGNUP_PER_NODE_HOUR = 5
# Proof nonces carry their creation time ("<epoch>.<random>") and
# are only accepted inside this window; seen nonces are kept for
# the whole window (pruned by age, never by count), so a captured
# frame cannot be replayed after other ops push it out of a list.
PROOF_NONCE_WINDOW_SECONDS = 7 * 24 * 3600
PROOF_NONCE_FUTURE_SECONDS = 24 * 3600

RESERVED = {
    "admin", "administrator", "system", "server", "homeassistant",
    "meshtastic", "public", "emergency", "support", "root",
    "moderator", "official",
}
_USERNAME = re.compile(r"^[A-Za-z0-9][A-Za-z0-9_.-]{2,23}$")


def _b64(raw: bytes) -> str:
    return base64.b64encode(raw).decode("ascii")


def _unb64(text: Any) -> bytes:
    return base64.b64decode(str(text).encode("ascii"))


def username_key(username: str) -> str:
    return str(username or "").strip().lower()


def valid_username(username: str) -> str | None:
    """Error text, or None when the username is acceptable."""
    name = str(username or "").strip()
    if not _USERNAME.match(name):
        return ("username must be 3-24 characters: letters, numbers, "
                "_ . - and start with a letter or number")
    if username_key(name) in RESERVED:
        return "that username is reserved"
    return None


def recovery_hash(code: str) -> str:
    clean = re.sub(r"[^A-Za-z0-9]", "", str(code or "")).upper()
    return hashlib.sha256(("mpa1/recovery/" + clean).encode()).hexdigest()


@dataclass
class Account:
    username: str                      # display form, as chosen
    salt: bytes
    verifier: bytes                    # PBKDF2 output, never the password
    account_secret: bytes
    recovery_hash: str = ""
    status: str = "active"             # active | disabled | reset
    created_at: int = field(default_factory=lambda: int(time.time()))
    last_login_at: int = 0
    failed_logins: int = 0
    lock_until: int = 0
    failed_recoveries: int = 0
    recovery_lock_until: int = 0
    reports: int = 0
    report_log: list[int] = field(default_factory=list)
    contacts: list[str] = field(default_factory=list)   # username keys
    blocked: list[str] = field(default_factory=list)
    seen_nonces: list[str] = field(default_factory=list)

    @property
    def key(self) -> str:
        return username_key(self.username)

    def check_proof(self, op: str, nonce: str, proof: str) -> bool:
        nonce = str(nonce or "")
        stamp, dot, random_part = nonce.partition(".")
        if not dot or not random_part or not stamp.isdigit():
            return False
        now = int(time.time())
        created = int(stamp)
        if (created < now - PROOF_NONCE_WINDOW_SECONDS
                or created > now + PROOF_NONCE_FUTURE_SECONDS):
            return False
        # Prune by age only: every nonce inside the window stays
        # remembered, so replay is refused for the whole window.
        cutoff = now - PROOF_NONCE_WINDOW_SECONDS
        self.seen_nonces = [
            n for n in self.seen_nonces
            if n.partition(".")[0].isdigit()
            and int(n.partition(".")[0]) >= cutoff]
        if nonce in self.seen_nonces:
            return False
        expected = hmac.new(
            self.account_secret,
            f"mpa1/{op}/{self.key}/{nonce}".encode(),
            hashlib.sha256).hexdigest()
        if not hmac.compare_digest(expected, str(proof or "")):
            return False
        self.seen_nonces.append(nonce)
        return True

    def public_dict(self) -> dict[str, Any]:
        """Admin listing: no verifier, no secret, no content."""
        return {"username": self.username, "status": self.status,
                "created_at": self.created_at,
                "last_login_at": self.last_login_at,
                "contacts": len(self.contacts),
                "blocked": len(self.blocked),
                "reports": self.reports}

    def to_dict(self) -> dict[str, Any]:
        return {"username": self.username, "salt": _b64(self.salt),
                "verifier": _b64(self.verifier),
                "account_secret": _b64(self.account_secret),
                "recovery_hash": self.recovery_hash,
                "status": self.status, "created_at": self.created_at,
                "last_login_at": self.last_login_at,
                "failed_logins": self.failed_logins,
                "lock_until": self.lock_until,
                "failed_recoveries": self.failed_recoveries,
                "recovery_lock_until": self.recovery_lock_until,
                "reports": self.reports, "report_log": self.report_log,
                "contacts": self.contacts, "blocked": self.blocked,
                "seen_nonces": self.seen_nonces}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "Account":
        return cls(
            username=str(data["username"]), salt=_unb64(data["salt"]),
            verifier=_unb64(data["verifier"]),
            account_secret=_unb64(data["account_secret"]),
            recovery_hash=str(data.get("recovery_hash", "")),
            status=str(data.get("status", "active")),
            created_at=int(data.get("created_at", 0)),
            last_login_at=int(data.get("last_login_at", 0)),
            failed_logins=int(data.get("failed_logins", 0)),
            lock_until=int(data.get("lock_until", 0)),
            failed_recoveries=int(data.get("failed_recoveries", 0)),
            recovery_lock_until=int(data.get("recovery_lock_until", 0)),
            reports=int(data.get("reports", 0)),
            report_log=[int(t) for t in data.get("report_log", [])],
            contacts=[str(c) for c in data.get("contacts", [])],
            blocked=[str(c) for c in data.get("blocked", [])],
            seen_nonces=[str(n) for n in data.get("seen_nonces", [])])


@dataclass
class PublicState:
    accounts: dict[str, Account] = field(default_factory=dict)
    # {from, to, created_at} username keys, pending add requests.
    requests: list[dict[str, Any]] = field(default_factory=list)
    # {group_tag, from, to, created_at} pending group invites.
    invites: list[dict[str, Any]] = field(default_factory=list)
    signup_log: list[dict[str, Any]] = field(default_factory=list)

    def to_dict(self) -> dict[str, Any]:
        return {"accounts": [a.to_dict() for a in self.accounts.values()],
                "requests": self.requests, "invites": self.invites,
                "signup_log": self.signup_log[-200:]}

    @classmethod
    def from_dict(cls, data: dict[str, Any] | None) -> "PublicState":
        state = cls()
        if not data:
            return state
        for item in data.get("accounts", []):
            try:
                account = Account.from_dict(item)
            except Exception:
                continue
            state.accounts[account.key] = account
        state.requests = list(data.get("requests", []))
        state.invites = list(data.get("invites", []))
        state.signup_log = list(data.get("signup_log", []))
        return state
