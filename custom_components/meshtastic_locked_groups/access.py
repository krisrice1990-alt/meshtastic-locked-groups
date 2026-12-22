"""Roles and audit log.  Pure Python.

Offline scope: no accounts, no applications, no recovery, no
private-chat requests, no email.  Members exist only as group
members provisioned offline by bundle; head/deputy authority is
scoped to one body and checked server-side on the local setup
page.  Audit records carry who/what/when/source, never message
content and never secrets.
"""

from __future__ import annotations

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
        "view_audit",
    },
    # Deputy is least-privilege help: no provisioning another
    # member's bundle (that carries their secret + the group key),
    # no roles, no rooms.  remove_member here is narrowed by the
    # manager to worker targets only.
    "deputy": {
        "rename", "add_member", "remove_member", "rotate",
        "view_audit",
    },
    "worker": set(),
}

AUDIT_MAX = 5000                # bounded; oldest dropped first


def role_can(role: str | None, action: str) -> bool:
    return action in ROLE_ACTIONS.get(role or "", set())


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


class AccessState:
    """Persisted access state: the audit log, nothing else.

    Legacy keys from the removed internet account surface
    (accounts/applications/tokens/requests/blocks) are ignored on
    load and dropped on the next save.
    """

    def __init__(self) -> None:
        self.audit = AuditLog()

    def to_dict(self) -> dict[str, Any]:
        return {"audit": self.audit.to_dict()}

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "AccessState":
        state = cls()
        state.audit = AuditLog.from_dict(data.get("audit", {}))
        return state
