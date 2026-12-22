"""Roles, applications, recovery, private chat, audit.  Pure Python.

No Home Assistant imports: every rule here is offline-testable.  The
manager in ``__init__`` persists this state and enforces these checks
server-side on every command; the setup page and the app only ask.

Security rules baked in:
- Least privilege: head/deputy authority is scoped to one body.
- Tokens are stored hashed, single-use, short-lived.
- Public answers never confirm whether an account/email exists.
- Audit records carry who/what/when/source, never message content
  and never secrets.
"""

from __future__ import annotations

import hashlib
import hmac
import re
import secrets
import time
import uuid
from dataclasses import dataclass, field
from typing import Any

ROLES = ("head", "deputy", "worker")
# What each role may do inside its own body.  HA admins may do all.
ROLE_ACTIONS: dict[str, set[str]] = {
    "head": {
        "create_room", "delete_room", "rename", "add_member",
        "remove_member", "rotate", "provision", "set_role",
        "confirm_mfa_reset", "view_audit", "reset_worker_password",
    },
    "deputy": {
        "rename", "add_member", "remove_member", "rotate",
        "provision", "view_audit",
    },
    "worker": set(),
}

RESET_TOKEN_TTL = 3600          # one hour
APPLICATION_TTL = 30 * 86400    # pending applications expire in 30 days
PRIVATE_REQUEST_TTL = 7 * 86400
AUDIT_MAX = 5000                # bounded; oldest dropped first
GENERIC_RECOVERY = (
    "If that account is registered, recovery instructions are on their way."
)
GENERIC_APPLICATION = (
    "Application received. If it is approved, the head will be contacted."
)

_EMAIL_RE = re.compile(r"^[^@\s]+@[^@\s]+\.[^@\s]+$")
_USERNAME_RE = re.compile(r"^[A-Za-z0-9_.\-]{3,64}$")


def normalize_lookup(value: str) -> str:
    return str(value or "").strip().lower()


def valid_email(value: str) -> bool:
    return bool(_EMAIL_RE.match(str(value or "").strip()))


def valid_username(value: str) -> bool:
    return bool(_USERNAME_RE.match(str(value or "").strip()))


def role_can(role: str | None, action: str) -> bool:
    return action in ROLE_ACTIONS.get(role or "", set())


class RateLimiter:
    """Sliding-window limiter, in memory.  Keys are caller-chosen
    (source address, account, lookup value hash)."""

    def __init__(self) -> None:
        self._hits: dict[str, list[float]] = {}

    def allow(self, key: str, limit: int, window: float,
              now: float | None = None) -> bool:
        now = time.time() if now is None else now
        hits = [t for t in self._hits.get(key, []) if now - t < window]
        if len(hits) >= limit:
            self._hits[key] = hits
            return False
        hits.append(now)
        self._hits[key] = hits
        if len(self._hits) > 10000:  # bound memory under a flood
            self._hits = {k: v for k, v in self._hits.items() if v}
        return True


def _hash_token(token: str) -> str:
    return hashlib.sha256(token.encode("utf-8")).hexdigest()


@dataclass
class AuditLog:
    entries: list[dict[str, Any]] = field(default_factory=list)

    def record(self, *, actor: str, action: str, target: str = "",
               body_id: str = "", source: str = "",
               detail: str = "") -> dict[str, Any]:
        # detail must never contain message text or secrets; callers
        # pass ids and outcomes only.
        entry = {
            "id": uuid.uuid4().hex,
            "ts": int(time.time()),
            "actor": actor,
            "action": action,
            "target": target,
            "body_id": body_id,
            "source": source,
            "detail": detail[:200],
        }
        self.entries.append(entry)
        del self.entries[:-AUDIT_MAX]
        return entry

    def for_body(self, body_id: str) -> list[dict[str, Any]]:
        return [e for e in self.entries if e.get("body_id") == body_id]

    def to_dict(self) -> dict[str, Any]:
        return {"entries": self.entries}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "AuditLog":
        return cls(entries=list(data.get("entries", []))[-AUDIT_MAX:])


@dataclass
class Account:
    """Contact/lookup record for one HA user id.  Username/email here
    are what private-chat lookup and recovery use; nothing is listed
    publicly and existence is never confirmed to strangers."""

    user_id: str
    username: str = ""
    email: str = ""
    display_name: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {"user_id": self.user_id, "username": self.username,
                "email": self.email, "display_name": self.display_name}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "Account":
        return cls(user_id=str(data["user_id"]),
                   username=str(data.get("username", "")),
                   email=str(data.get("email", "")),
                   display_name=str(data.get("display_name", "")))


@dataclass
class Application:
    """Self-service group application.  Pending = walled off: no group,
    no members, no access until a main admin approves the whole setup."""

    id: str
    org_name: str
    head_name: str
    head_email: str
    desired_username: str
    proof: str = ""          # official email / letter code, admin-checked
    room_name: str = ""
    status: str = "pending"  # pending | approved | rejected | expired
    created_at: int = field(default_factory=lambda: int(time.time()))
    decided_by: str = ""
    decided_at: int = 0
    group_tag: str = ""

    def public_dict(self) -> dict[str, Any]:
        return {k: getattr(self, k) for k in (
            "id", "org_name", "head_name", "head_email",
            "desired_username", "proof", "room_name", "status",
            "created_at", "decided_by", "decided_at", "group_tag")}

    def to_dict(self) -> dict[str, Any]:
        return self.public_dict()

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "Application":
        return cls(**{k: data.get(k, "" if k not in
                                   ("created_at", "decided_at") else 0)
                      for k in cls.__dataclass_fields__})


@dataclass
class ResetToken:
    token_hash: str
    user_id: str
    purpose: str             # "password" only; MFA never resets by email
    expires_at: int
    used: bool = False

    def to_dict(self) -> dict[str, Any]:
        return {"token_hash": self.token_hash, "user_id": self.user_id,
                "purpose": self.purpose, "expires_at": self.expires_at,
                "used": self.used}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "ResetToken":
        return cls(token_hash=str(data["token_hash"]),
                   user_id=str(data["user_id"]),
                   purpose=str(data.get("purpose", "password")),
                   expires_at=int(data["expires_at"]),
                   used=bool(data.get("used", False)))


@dataclass
class MfaResetRequest:
    """MFA reset needs head confirmation AND admin approval.  No email
    link ever resets MFA."""

    id: str
    user_id: str
    body_id: str = ""
    head_confirmed_by: str = ""
    admin_approved_by: str = ""
    status: str = "pending"  # pending | done | rejected
    created_at: int = field(default_factory=lambda: int(time.time()))

    @property
    def ready(self) -> bool:
        return bool(self.head_confirmed_by and self.admin_approved_by
                    and self.status == "pending")

    def to_dict(self) -> dict[str, Any]:
        return {k: getattr(self, k) for k in self.__dataclass_fields__}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "MfaResetRequest":
        return cls(**{k: data.get(k, 0 if k == "created_at" else "")
                      for k in cls.__dataclass_fields__})


@dataclass
class PrivateRequest:
    id: str
    from_user_id: str
    to_user_id: str
    status: str = "pending"  # pending | accepted | declined | expired
    created_at: int = field(default_factory=lambda: int(time.time()))
    group_tag: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {k: getattr(self, k) for k in self.__dataclass_fields__}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "PrivateRequest":
        return cls(**{k: data.get(k, 0 if k == "created_at" else "")
                      for k in cls.__dataclass_fields__})


class AccessState:
    """All access-control state, persisted beside the groups."""

    def __init__(self) -> None:
        self.accounts: dict[str, Account] = {}
        self.applications: dict[str, Application] = {}
        self.reset_tokens: list[ResetToken] = []
        self.mfa_requests: dict[str, MfaResetRequest] = {}
        self.private_requests: dict[str, PrivateRequest] = {}
        self.blocks: dict[str, set[str]] = {}   # user -> blocked users
        self.audit = AuditLog()
        self.form_secret = secrets.token_hex(32)

    # -- accounts / lookup -------------------------------------------------

    def upsert_account(self, user_id: str, *, username: str = "",
                       email: str = "", display_name: str = "") -> Account:
        account = self.accounts.get(user_id) or Account(user_id=user_id)
        if username:
            account.username = username.strip()
        if email:
            account.email = email.strip()
        if display_name:
            account.display_name = display_name.strip()
        self.accounts[user_id] = account
        return account

    def find_account(self, lookup: str) -> Account | None:
        """Exact username/email match only.  No listing, no partials."""
        needle = normalize_lookup(lookup)
        if not needle:
            return None
        for account in self.accounts.values():
            if needle in (normalize_lookup(account.username),
                          normalize_lookup(account.email)):
                return account
        return None

    # -- bot check (offline, self-hosted) ----------------------------------
    # Honeypot field + signed time-trap: the form carries a token issued
    # when it was rendered; a human takes seconds, a bot posts instantly
    # or fills the hidden field.  No external captcha service.

    def issue_form_token(self, now: float | None = None) -> str:
        issued = int(time.time() if now is None else now)
        sig = hmac.new(self.form_secret.encode(), str(issued).encode(),
                       hashlib.sha256).hexdigest()[:32]
        return f"{issued}.{sig}"

    def check_form_token(self, token: str, honeypot: str = "",
                         now: float | None = None) -> bool:
        if honeypot:
            return False
        now = time.time() if now is None else now
        try:
            issued_s, sig = str(token or "").split(".", 1)
            issued = int(issued_s)
        except ValueError:
            return False
        expected = hmac.new(self.form_secret.encode(),
                            str(issued).encode(),
                            hashlib.sha256).hexdigest()[:32]
        if not hmac.compare_digest(sig, expected):
            return False
        return 3 <= now - issued <= 3600

    # -- applications -------------------------------------------------------

    def add_application(self, *, org_name: str, head_name: str,
                        head_email: str, desired_username: str,
                        proof: str = "", room_name: str = "") -> Application:
        app = Application(
            id=uuid.uuid4().hex, org_name=org_name.strip()[:120],
            head_name=head_name.strip()[:120],
            head_email=head_email.strip()[:200],
            desired_username=desired_username.strip()[:64],
            proof=proof.strip()[:500], room_name=room_name.strip()[:120],
        )
        self.applications[app.id] = app
        return app

    def expire_applications(self, now: int | None = None) -> int:
        now = int(time.time()) if now is None else now
        count = 0
        for app in self.applications.values():
            if (app.status == "pending"
                    and now - app.created_at > APPLICATION_TTL):
                app.status = "expired"
                count += 1
        return count

    # -- reset tokens --------------------------------------------------------

    def issue_reset_token(self, user_id: str,
                          now: int | None = None) -> str:
        now = int(time.time()) if now is None else now
        # One live token per account: issuing kills the older ones.
        for token in self.reset_tokens:
            if token.user_id == user_id and not token.used:
                token.used = True
        raw = secrets.token_urlsafe(32)
        self.reset_tokens.append(ResetToken(
            token_hash=_hash_token(raw), user_id=user_id,
            purpose="password", expires_at=now + RESET_TOKEN_TTL))
        self.reset_tokens = [t for t in self.reset_tokens
                             if not t.used or t.expires_at > now][-200:]
        return raw

    def consume_reset_token(self, raw: str,
                            now: int | None = None) -> str | None:
        """Return user_id once, then the token is dead."""
        now = int(time.time()) if now is None else now
        digest = _hash_token(str(raw or ""))
        for token in self.reset_tokens:
            if hmac.compare_digest(token.token_hash, digest):
                if token.used or token.expires_at < now:
                    return None
                token.used = True
                return token.user_id
        return None

    # -- private chat requests ------------------------------------------------

    def is_blocked(self, user_id: str, other_id: str) -> bool:
        return (other_id in self.blocks.get(user_id, set())
                or user_id in self.blocks.get(other_id, set()))

    def block(self, user_id: str, other_id: str) -> None:
        self.blocks.setdefault(user_id, set()).add(other_id)
        for req in self.private_requests.values():
            if (req.status == "pending"
                    and {req.from_user_id, req.to_user_id}
                    == {user_id, other_id}):
                req.status = "declined"

    def add_private_request(self, from_user_id: str,
                            to_user_id: str) -> PrivateRequest | None:
        if from_user_id == to_user_id or self.is_blocked(from_user_id,
                                                         to_user_id):
            return None
        for req in self.private_requests.values():
            if (req.status == "pending"
                    and {req.from_user_id, req.to_user_id}
                    == {from_user_id, to_user_id}):
                return None  # one pending request per pair
        req = PrivateRequest(id=uuid.uuid4().hex,
                             from_user_id=from_user_id, to_user_id=to_user_id)
        self.private_requests[req.id] = req
        return req

    def expire_private_requests(self, now: int | None = None) -> int:
        now = int(time.time()) if now is None else now
        count = 0
        for req in self.private_requests.values():
            if (req.status == "pending"
                    and now - req.created_at > PRIVATE_REQUEST_TTL):
                req.status = "expired"
                count += 1
        return count

    def private_requests_for(self, actor: str) -> list[dict[str, Any]]:
        """Requests the actor is a party to, with direction + other name.

        Keeps every existing field and adds ``direction``
        ("incoming" when the actor is the recipient, else
        "outgoing") plus the other party's ``display_name`` /
        ``username`` so clients need not guess from user ids.
        The other party's email is never included.  Non-parties
        see nothing.
        """
        out: list[dict[str, Any]] = []
        for req in self.private_requests.values():
            if actor not in (req.from_user_id, req.to_user_id):
                continue
            incoming = actor == req.to_user_id
            other_id = req.from_user_id if incoming else req.to_user_id
            account = self.accounts.get(other_id)
            username = account.username if account else ""
            display_name = (account.display_name if account else "") \
                or username
            item = req.to_dict()
            item["direction"] = "incoming" if incoming else "outgoing"
            item["display_name"] = display_name
            item["username"] = username
            out.append(item)
        return out

    # -- persistence -----------------------------------------------------------

    def to_dict(self) -> dict[str, Any]:
        return {
            "accounts": [a.to_dict() for a in self.accounts.values()],
            "applications": [a.to_dict() for a in self.applications.values()],
            "reset_tokens": [t.to_dict() for t in self.reset_tokens],
            "mfa_requests": [r.to_dict() for r in self.mfa_requests.values()],
            "private_requests": [r.to_dict()
                                 for r in self.private_requests.values()],
            "blocks": {k: sorted(v) for k, v in self.blocks.items()},
            "audit": self.audit.to_dict(),
            "form_secret": self.form_secret,
        }

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "AccessState":
        state = cls()
        for item in data.get("accounts", []):
            account = Account.from_dict(item)
            state.accounts[account.user_id] = account
        for item in data.get("applications", []):
            app = Application.from_dict(item)
            state.applications[app.id] = app
        state.reset_tokens = [ResetToken.from_dict(t)
                              for t in data.get("reset_tokens", [])]
        for item in data.get("mfa_requests", []):
            req = MfaResetRequest.from_dict(item)
            state.mfa_requests[req.id] = req
        for item in data.get("private_requests", []):
            req = PrivateRequest.from_dict(item)
            state.private_requests[req.id] = req
        state.blocks = {k: set(v) for k, v in data.get("blocks", {}).items()}
        state.audit = AuditLog.from_dict(data.get("audit", {}))
        if data.get("form_secret"):
            state.form_secret = str(data["form_secret"])
        return state
