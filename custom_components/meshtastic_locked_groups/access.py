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
    # Deputy is least-privilege help: no provisioning another member's
    # bundle (that carries their secret + the group key), no roles, no
    # rooms, no MFA, no worker password resets.  remove_member here is
    # narrowed by the manager to worker targets only.
    "deputy": {
        "rename", "add_member", "remove_member", "rotate",
        "view_audit",
    },
    "worker": set(),
}

RESET_TOKEN_TTL = 3600          # one hour (password + email-verify)
APPLICATION_TTL = 30 * 86400    # pending applications expire in 30 days
APPLICATION_PENDING_MAX = 100   # spam cap on the public form
PRIVATE_REQUEST_TTL = 7 * 86400
MFA_REQUEST_TTL = 7 * 86400     # pending MFA resets expire in 7 days
MFA_PENDING_MAX = 100
FORM_TOKEN_TTL = 900            # public-form token: 15 min, single-use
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


def add_member_contact_verification(
        *, is_admin: bool, username: str = "", email: str = "",
        target_ha_username: str = "") -> tuple[bool, bool]:
    """(username_verified, email_verified) for an add-member contact.

    A head/deputy entry is never recovery-trusted on its own say-so:
    a username counts verified only when it matches the target's
    actual HA login username, and an email counts verified only when
    an admin set it (otherwise it stays pending until the owner
    proves it with the emailed token).  Without this a head could
    plant a verified email they control on a victim's user_id and
    receive the victim's recovery token, or register the victim's
    login username on their own account.
    """
    username_verified = bool(
        username and target_ha_username
        and normalize_lookup(username)
        == normalize_lookup(target_ha_username))
    email_verified = bool(email and is_admin)
    return username_verified, email_verified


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


class PresenceTracker:
    """Ephemeral "I'm here" check-ins, keyed by HA user id.

    Memory only on purpose: nothing persisted, no location, no
    content.  After an HA restart nobody is present, so locked chat
    relays over the mesh again until apps check back in — unknown
    always means relay, never silence.  Presence is private: callers
    may expose counts, never another user's last-seen.
    """

    def __init__(self, fresh_seconds: float = 300) -> None:
        self.fresh_seconds = float(fresh_seconds)
        self._seen: dict[str, float] = {}

    def check_in(self, user_id: str, now: float | None = None) -> None:
        if user_id:
            self._seen[str(user_id)] = time.time() if now is None else now

    def is_fresh(self, user_id: str | None,
                 now: float | None = None) -> bool:
        if not user_id:
            return False
        seen = self._seen.get(str(user_id))
        if seen is None:
            return False
        now = time.time() if now is None else now
        return now - seen < self.fresh_seconds

    def fresh_count(self, now: float | None = None) -> int:
        now = time.time() if now is None else now
        self._seen = {u: t for u, t in self._seen.items()
                      if now - t < self.fresh_seconds}
        return len(self._seen)

    def relay_needed(self, members, sender_member_id: int = 0,
                     now: float | None = None,
                     always_relay: bool = False) -> bool:
        """True if locked chat must go back out over the mesh.

        ``members`` is an iterable of (member_id, user_id, revoked).
        Relay unless every member other than the sender is fresh
        checked in.  A member with no HA user id (radio-only), a
        stale check-in, or no check-in at all counts as needing the
        relay.  No other members = nobody to relay to.
        """
        if always_relay:
            return True
        for member_id, user_id, revoked in members:
            if revoked or member_id == sender_member_id:
                continue
            if not self.is_fresh(user_id, now):
                return True
        return False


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

    def for_bodies(self, body_ids: set[str]) -> list[dict[str, Any]]:
        return [e for e in self.entries if e.get("body_id") in body_ids]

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
    # email is the VERIFIED email only.  An unverified claim sits in
    # pending_email and is never used for lookup or recovery until the
    # owner proves it with the emailed token.  Same for username:
    # only a verified username (matches the target's HA login) is
    # findable, and only a verified email (token-proven, or set by
    # an admin / approved by a main admin) routes recovery.  A
    # head/deputy entry alone verifies neither.  Display name
    # routes nothing.
    email: str = ""
    display_name: str = ""
    username_verified: bool = False
    email_verified: bool = False
    pending_email: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {"user_id": self.user_id, "username": self.username,
                "email": self.email, "display_name": self.display_name,
                "username_verified": self.username_verified,
                "email_verified": self.email_verified,
                "pending_email": self.pending_email}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "Account":
        # Old records have no verified flags: they load unverified and
        # must re-verify before lookup or recovery uses them again.
        # Security first on upgrade.
        email = str(data.get("email", ""))
        email_verified = bool(data.get("email_verified", False))
        pending = str(data.get("pending_email", ""))
        if email and not email_verified and not pending:
            pending, email = email, ""
        return cls(user_id=str(data["user_id"]),
                   username=str(data.get("username", "")),
                   email=email if email_verified else "",
                   display_name=str(data.get("display_name", "")),
                   username_verified=bool(
                       data.get("username_verified", False)),
                   email_verified=email_verified,
                   pending_email=pending)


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
    purpose: str             # "password" | "email_verify"; MFA never by email
    expires_at: int
    used: bool = False
    target: str = ""         # email_verify: the address being proven

    def to_dict(self) -> dict[str, Any]:
        return {"token_hash": self.token_hash, "user_id": self.user_id,
                "purpose": self.purpose, "expires_at": self.expires_at,
                "used": self.used, "target": self.target}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "ResetToken":
        return cls(token_hash=str(data["token_hash"]),
                   user_id=str(data["user_id"]),
                   purpose=str(data.get("purpose", "password")),
                   expires_at=int(data["expires_at"]),
                   used=bool(data.get("used", False)),
                   target=str(data.get("target", "")))


@dataclass
class MfaResetRequest:
    """MFA reset needs head confirmation AND admin approval.  No email
    link ever resets MFA."""

    id: str
    user_id: str
    body_id: str = ""
    head_confirmed_by: str = ""
    admin_approved_by: str = ""
    status: str = "pending"  # pending | done | rejected | expired
    created_at: int = field(default_factory=lambda: int(time.time()))

    @property
    def ready(self) -> bool:
        # Two-person rule: confirmer and approver are different people
        # and neither is the person whose MFA is being reset.
        return bool(self.head_confirmed_by and self.admin_approved_by
                    and self.head_confirmed_by != self.admin_approved_by
                    and self.user_id not in (self.head_confirmed_by,
                                             self.admin_approved_by)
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
    status: str = "pending"  # pending|accepted|declined|expired|blocked|ended
    created_at: int = field(default_factory=lambda: int(time.time()))
    group_tag: str = ""

    def to_dict(self) -> dict[str, Any]:
        return {k: getattr(self, k) for k in self.__dataclass_fields__}

    def public_dict(self, actor: str,
                    accounts: dict[str, "Account"]) -> dict[str, Any]:
        """Request as one side sees it: direction + the other person's
        display name/username (never their email).  The app needs both
        to label incoming vs outgoing requests."""
        outgoing = actor == self.from_user_id
        other_id = self.to_user_id if outgoing else self.from_user_id

        def _name(user_id: str) -> tuple[str, str]:
            account = accounts.get(user_id)
            if account is None:
                return "", ""
            return (account.display_name or account.username,
                    account.username)

        display, username = _name(other_id)
        from_display, _ = _name(self.from_user_id)
        to_display, _ = _name(self.to_user_id)
        data = self.to_dict()
        data.update({
            "direction": "outgoing" if outgoing else "incoming",
            "other_user_id": other_id,
            "display_name": display,
            "other_display_name": display,
            "other_username": username,
            # App 1.27 reads plain "username" for the other party;
            # keep both names so either client works.  Never email.
            "username": username,
            "from_display_name": from_display,
            "to_display_name": to_display,
        })
        return data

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
        self._used_form_tokens: dict[str, int] = {}  # sig -> issued
        self.form_secret = secrets.token_hex(32)

    # -- accounts / lookup -------------------------------------------------

    def upsert_account(self, user_id: str, *, username: str = "",
                       email: str = "", display_name: str = "",
                       username_verified: bool = False,
                       email_verified: bool = False) -> Account:
        """Store a contact claim.  Verified flags are the caller's
        proof: target HA-login match for username; emailed token,
        admin-set, or main-admin-approved application for email.  A
        head/deputy add-member entry verifies neither by itself.
        Unverified email goes to pending_email, never email."""
        account = self.accounts.get(user_id) or Account(user_id=user_id)
        if username and not (account.username_verified
                             and not username_verified):
            # An unverified re-entry must not downgrade/replace a
            # verified username (head/deputy denial-of-service).
            account.username = username.strip()[:64]
            account.username_verified = username_verified
            if username_verified:
                # A proven owner displaces unverified squatters.
                for other in self.accounts.values():
                    if (other.user_id != user_id
                            and not other.username_verified
                            and normalize_lookup(other.username)
                            == normalize_lookup(username)):
                        other.username = ""
        if email:
            if email_verified:
                account.email = email.strip()[:200]
                account.email_verified = True
                account.pending_email = ""
                for other in self.accounts.values():
                    if (other.user_id != user_id
                            and normalize_lookup(other.pending_email)
                            == normalize_lookup(email)):
                        other.pending_email = ""
            else:
                account.pending_email = email.strip()[:200]
        if display_name:
            # Display name is a label only; it routes nothing.
            account.display_name = display_name.strip()[:80]
        self.accounts[user_id] = account
        return account

    def find_account(self, lookup: str) -> Account | None:
        """Exact VERIFIED username/email match only.  Unverified claims
        are not findable for private chat and not used for recovery.
        No listing, no partials."""
        needle = normalize_lookup(lookup)
        if not needle:
            return None
        for account in self.accounts.values():
            if account.username_verified and needle == normalize_lookup(
                    account.username):
                return account
            if account.email_verified and needle == normalize_lookup(
                    account.email):
                return account
        return None

    def account_conflict(self, user_id: str, *, username: str = "",
                         email: str = "") -> bool:
        """True if another account holds this as a VERIFIED username/
        email.  Unverified claims hold nothing, so they cannot block
        or steal the real owner's lookup/recovery routing."""
        wanted = {normalize_lookup(v) for v in (username, email) if v}
        if not wanted:
            return False
        for account in self.accounts.values():
            if account.user_id == user_id:
                continue
            held = set()
            if account.username_verified:
                held.add(normalize_lookup(account.username))
            if account.email_verified:
                held.add(normalize_lookup(account.email))
            if wanted & held:
                return True
        return False

    def private_requests_for(self, actor: str) -> list[dict[str, Any]]:
        self.expire_private_requests()
        return [r.public_dict(actor, self.accounts)
                for r in self.private_requests.values()
                if actor in (r.from_user_id, r.to_user_id)]

    def mfa_requests_for(self, actor: str, is_admin: bool,
                         head_body_ids: set[str]) -> list[dict[str, Any]]:
        """Pending MFA resets this caller may see: admins all, heads
        their body, the requester their own.  Without a list, nobody
        could discover a request_id to confirm/approve."""
        self.expire_mfa_requests()
        out = []
        for req in self.mfa_requests.values():
            if req.status != "pending":
                continue
            if not (is_admin or actor == req.user_id
                    or req.body_id in head_body_ids):
                continue
            account = self.accounts.get(req.user_id)
            data = req.to_dict()
            data["display_name"] = (
                (account.display_name or account.username)
                if account else "")
            data["username"] = account.username if account else ""
            out.append(data)
        return out

    # -- bot check (offline, self-hosted) ----------------------------------
    # Honeypot field + signed time-trap: the form carries a token issued
    # when it was rendered; a human takes seconds, a bot posts instantly
    # or fills the hidden field.  No external captcha service.

    def issue_form_token(self, now: float | None = None) -> str:
        issued = int(time.time() if now is None else now)
        # Random nonce: two legitimate submits in the same second
        # must not collide on the single-use check.
        nonce = secrets.token_hex(8)
        sig = hmac.new(self.form_secret.encode(),
                       f"{issued}.{nonce}".encode(),
                       hashlib.sha256).hexdigest()[:32]
        return f"{issued}.{nonce}.{sig}"

    def check_form_token(self, token: str, honeypot: str = "",
                         now: float | None = None) -> bool:
        if honeypot:
            return False
        now = time.time() if now is None else now
        try:
            issued_s, nonce, sig = str(token or "").split(".", 2)
            issued = int(issued_s)
        except ValueError:
            return False
        expected = hmac.new(self.form_secret.encode(),
                            f"{issued}.{nonce}".encode(),
                            hashlib.sha256).hexdigest()[:32]
        if not hmac.compare_digest(sig, expected):
            return False
        if not 3 <= now - issued <= FORM_TOKEN_TTL:
            return False
        # Single-use: a captured/replayed token cannot submit twice.
        self._used_form_tokens = {
            k: v for k, v in self._used_form_tokens.items()
            if now - v <= FORM_TOKEN_TTL}
        if sig in self._used_form_tokens:
            return False
        self._used_form_tokens[sig] = issued
        return True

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

    def application_blocked(self, *, head_email: str,
                            desired_username: str) -> bool:
        """Spam/duplicate gate checked at submit (answer stays generic):
        pending cap, or the desired username / head email already has
        a pending application or a verified account."""
        self.expire_applications()
        pending = [a for a in self.applications.values()
                   if a.status == "pending"]
        if len(pending) >= APPLICATION_PENDING_MAX:
            return True
        wanted = {normalize_lookup(head_email),
                  normalize_lookup(desired_username)}
        for app in pending:
            if wanted & {normalize_lookup(app.head_email),
                         normalize_lookup(app.desired_username)}:
                return True
        return (self.find_account(head_email) is not None
                or self.find_account(desired_username) is not None)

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

    def _issue_token(self, user_id: str, purpose: str, target: str = "",
                     now: int | None = None) -> str:
        now = int(time.time()) if now is None else now
        # One live token per account+purpose: issuing kills older ones
        # of the same purpose only.
        for token in self.reset_tokens:
            if (token.user_id == user_id and token.purpose == purpose
                    and not token.used):
                token.used = True
        raw = secrets.token_urlsafe(32)
        self.reset_tokens.append(ResetToken(
            token_hash=_hash_token(raw), user_id=user_id,
            purpose=purpose, expires_at=now + RESET_TOKEN_TTL,
            target=target))
        self.reset_tokens = [t for t in self.reset_tokens
                             if not t.used or t.expires_at > now][-200:]
        return raw

    def issue_reset_token(self, user_id: str,
                          now: int | None = None) -> str:
        return self._issue_token(user_id, "password", now=now)

    def issue_email_verify_token(self, user_id: str, email: str,
                                 now: int | None = None) -> str:
        return self._issue_token(user_id, "email_verify",
                                 target=normalize_lookup(email), now=now)

    def peek_token(self, raw: str, purpose: str = "password",
                   now: int | None = None) -> ResetToken | None:
        """Live token for this purpose, NOT consumed.  Callers consume
        only after the action it authorizes actually succeeds."""
        now = int(time.time()) if now is None else now
        digest = _hash_token(str(raw or ""))
        for token in self.reset_tokens:
            if hmac.compare_digest(token.token_hash, digest):
                if (token.purpose != purpose or token.used
                        or token.expires_at < now):
                    return None
                return token
        return None

    def consume_token(self, raw: str, purpose: str = "password",
                      now: int | None = None) -> str | None:
        token = self.peek_token(raw, purpose, now=now)
        if token is None:
            return None
        token.used = True
        return token.user_id

    def consume_reset_token(self, raw: str,
                            now: int | None = None) -> str | None:
        """Return user_id once, then the token is dead."""
        return self.consume_token(raw, "password", now=now)

    def verify_email_token(self, raw: str,
                           now: int | None = None) -> str | None:
        """Prove pending_email: token was emailed to that address,
        hashed/single-use/expiring, bound to the address.  On success
        the address becomes the verified email; other pending claims
        on it are cleared.  Returns user_id or None."""
        token = self.peek_token(raw, "email_verify", now=now)
        if token is None:
            return None
        account = self.accounts.get(token.user_id)
        if (account is None or not account.pending_email
                or normalize_lookup(account.pending_email) != token.target
                or self.account_conflict(token.user_id,
                                         email=account.pending_email)):
            return None
        token.used = True
        account.email = account.pending_email
        account.email_verified = True
        account.pending_email = ""
        for other in self.accounts.values():
            if (other.user_id != account.user_id
                    and normalize_lookup(other.pending_email)
                    == normalize_lookup(account.email)):
                other.pending_email = ""
        return account.user_id

    # -- MFA reset requests ----------------------------------------------------

    def expire_mfa_requests(self, now: int | None = None) -> int:
        now = int(time.time()) if now is None else now
        count = 0
        for req in self.mfa_requests.values():
            if (req.status == "pending"
                    and now - req.created_at > MFA_REQUEST_TTL):
                req.status = "expired"
                count += 1
        return count

    def pending_mfa_for(self, user_id: str) -> MfaResetRequest | None:
        self.expire_mfa_requests()
        for req in self.mfa_requests.values():
            if req.user_id == user_id and req.status == "pending":
                return req
        return None

    # -- private chat requests ------------------------------------------------

    def is_blocked(self, user_id: str, other_id: str) -> bool:
        return (other_id in self.blocks.get(user_id, set())
                or user_id in self.blocks.get(other_id, set()))

    def block(self, user_id: str, other_id: str) -> None:
        self.blocks.setdefault(user_id, set()).add(other_id)
        for req in self.private_requests.values():
            if {req.from_user_id, req.to_user_id} != {user_id, other_id}:
                continue
            if req.status == "pending":
                req.status = "declined"
            elif req.status == "accepted":
                req.status = "blocked"  # chat ended by the block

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
            "used_form_tokens": self._used_form_tokens,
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
        state._used_form_tokens = {
            str(k): int(v)
            for k, v in (data.get("used_form_tokens") or {}).items()}
        state.audit = AuditLog.from_dict(data.get("audit", {}))
        if data.get("form_secret"):
            state.form_secret = str(data["form_secret"])
        return state
