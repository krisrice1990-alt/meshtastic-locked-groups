"""Admin/head setup actions over the mesh (MPA1 control ops).

Every op here arrives already proof-gated by the caller's Public
Access account secret (single-use nonce) inside the sealed, signed
control channel.  Proof alone grants nothing: each op re-checks the
server-side role binding (see mesh_admin.py) and its scope -- admin
all, head/deputy own body only, deputy reduced.  Replies are
signed by the existing control reply path, capped to the existing
24-frame budget, lists are paged small, and no reply carries
message content, passwords, verifiers, account secrets, or group
keys.  The one explicit exception is a provisioning bundle (or a
freshly issued claim code) returned once to a proof-gated
admin/head who asked for it.  The local web setup page stays
optional; nothing here uses the internet.
"""

from __future__ import annotations

import hmac
import json
import time
import uuid
from typing import Any

from homeassistant.exceptions import HomeAssistantError, Unauthorized

from . import access as access_mod
from . import mesh_admin as ma
from . import public_access as public_mod
from .models import create_group


class _Refused(Exception):
    def __init__(self, message: str, code: str = "refused"):
        super().__init__(message)
        self.code = code


def _clean(text: Any, limit: int = 60) -> str:
    return str(text or "").strip()[:limit]


class MeshAdminMixin:
    """Mixed into LockedGroupsManager; uses its state/methods."""

    # -- bindings / claim codes -------------------------------------

    def mesh_binding_for(self, account) -> dict | None:
        for binding in self.mesh_bindings:
            if binding.get("username_key") == account.key and \
                    ma.binding_active(binding, account.account_secret):
                return binding
        return None

    def mesh_role_for(self, account) -> tuple[str, str]:
        binding = self.mesh_binding_for(account)
        if binding is None:
            return "", ""
        return binding["role"], binding.get("body_id", "")

    def _binding_row(self, binding: dict) -> dict:
        # No secret hash, ever.
        return {"binding_id": binding["id"],
                "username": binding.get("username", ""),
                "role": binding["role"],
                "body_id": binding.get("body_id", ""),
                "created_at": binding.get("created_at", 0),
                "expires_at": binding.get("expires_at", 0)}

    def _code_row(self, entry: dict) -> dict:
        # Metadata only: never the code, never its hash.
        return {"code_id": entry["id"], "role": entry["role"],
                "body_id": entry.get("body_id", ""),
                "created_at": entry.get("created_at", 0),
                "expires_at": entry.get("expires_at", 0)}

    def _validate_claim_target(self, role: str, body_id: str) -> str:
        if role not in ma.ROLES:
            raise HomeAssistantError("role must be admin, head, or deputy")
        if role == "admin":
            return ""
        self._require_restricted_body(body_id)
        if not body_id or not self.body_groups(body_id):
            raise HomeAssistantError("unknown body")
        return body_id

    async def async_issue_claim_code(
            self, actor: str, *, is_admin: bool,
            head_bodies: set[str], role: str, body_id: str,
            source: str = "") -> dict:
        """Issue a one-time claim code.  Top admin: any role.  Head:
        head/deputy for their own body only.  Shown once to the
        issuer; only its hash is stored."""
        role = _clean(role, 16).lower()
        body_id = _clean(body_id, 64)
        if not is_admin:
            if role == "admin" or body_id not in head_bodies:
                raise Unauthorized
        body_id = self._validate_claim_target(role, body_id)
        code = ma.new_claim_code()
        now = int(time.time())
        entry = {"id": uuid.uuid4().hex, "code_hash": ma.code_hash(code),
                 "role": role, "body_id": body_id,
                 "issued_by": actor, "created_at": now,
                 "expires_at": now + ma.CLAIM_CODE_TTL_SECONDS,
                 "used_at": 0, "revoked": False}
        self.mesh_claim_codes.append(entry)
        # Drop dead codes so the store stays bounded.
        self.mesh_claim_codes = [
            c for c in self.mesh_claim_codes if ma.code_usable(c)][-100:]
        self.audit(actor, "mesh_claim_code_issued", target=entry["id"],
                   body_id=body_id, source=source, detail=role)
        await self.async_save_state()
        return {"claim_code": code, "code_id": entry["id"],
                "role": role, "body_id": body_id,
                "expires_at": entry["expires_at"],
                "next": "shown once; the person claims it in the app "
                        "over the mesh within 15 minutes"}

    def mesh_admin_payload(self, user_id: str | None,
                           is_admin: bool) -> dict:
        """Setup-page view: bindings + outstanding code metadata,
        scoped to admin (all) or head (own bodies).  No codes, no
        hashes, no secrets."""
        head_bodies = set() if is_admin else \
            self.bodies_with_role(user_id, ("head",))
        if not is_admin and not head_bodies:
            return {"bindings": [], "claim_codes": [],
                    "note": "Web setup is local and optional. "
                            "Admin/head setup also works in the app "
                            "over the mesh with a claim code."}
        bindings = [self._binding_row(b) for b in self.mesh_bindings
                    if not b.get("revoked")
                    and float(b.get("expires_at", 0)) > time.time()
                    and (is_admin
                         or b.get("body_id") in head_bodies)]
        codes = [self._code_row(c) for c in self.mesh_claim_codes
                 if ma.code_usable(c)
                 and (is_admin or c.get("body_id") in head_bodies)]
        return {"bindings": bindings, "claim_codes": codes,
                "head_bodies": sorted(head_bodies),
                "note": "Web setup is local and optional. Admin/head "
                        "setup also works in the app over the mesh: "
                        "issue a one-time claim code here, the "
                        "person claims it in the app, and their "
                        "role is bound server-side to their account."}

    async def async_revoke_mesh_binding(
            self, actor: str, *, is_admin: bool,
            head_bodies: set[str], binding_id: str,
            source: str = "") -> dict:
        binding = next((b for b in self.mesh_bindings
                        if b["id"] == binding_id and not b.get("revoked")),
                       None)
        if binding is None:
            raise HomeAssistantError("unknown binding")
        if not is_admin and binding.get("body_id") not in head_bodies:
            raise Unauthorized
        binding["revoked"] = True
        self.audit(actor, "mesh_binding_revoked", target=binding_id,
                   body_id=binding.get("body_id", ""), source=source,
                   detail=binding["role"])
        await self.async_save_state()
        return {"revoked": True, "binding_id": binding_id,
                "username": binding.get("username", ""),
                "role": binding["role"]}

    async def async_revoke_claim_code(
            self, actor: str, *, is_admin: bool,
            head_bodies: set[str], code_id: str,
            source: str = "") -> dict:
        entry = next((c for c in self.mesh_claim_codes
                      if c["id"] == code_id and ma.code_usable(c)), None)
        if entry is None:
            raise HomeAssistantError("unknown claim code")
        if not is_admin and entry.get("body_id") not in head_bodies:
            raise Unauthorized
        entry["revoked"] = True
        self.audit(actor, "mesh_claim_code_revoked", target=code_id,
                   body_id=entry.get("body_id", ""), source=source,
                   detail=entry["role"])
        await self.async_save_state()
        return {"revoked": True, "code_id": code_id}

    # -- scope checks -------------------------------------------------

    def _require_binding(self, account) -> dict:
        binding = self.mesh_binding_for(account)
        if binding is None:
            raise _Refused(
                "no admin/head role is bound to this account; "
                "claim a one-time code from the admin/head first",
                code="no_binding")
        return binding

    @staticmethod
    def _scope_body(binding: dict, body_id: str) -> None:
        if binding["role"] != "admin" and \
                binding.get("body_id") != body_id:
            raise _Refused("that body is not yours")

    def _scope_group(self, binding: dict, group) -> None:
        self._require_restricted_group(group)
        self._scope_body(binding, group.body_id or group.tag_hex)

    def _group_from(self, binding: dict, request: dict):
        try:
            group = self.groups.get(bytes.fromhex(
                str(request.get("group_tag", ""))))
        except ValueError:
            group = None
        if group is None:
            raise HomeAssistantError("unknown chat")
        self._scope_group(binding, group)
        return group

    @staticmethod
    def _require_admin(binding: dict) -> None:
        if binding["role"] != "admin":
            raise _Refused("admin only")

    @staticmethod
    def _require_head_or_admin(binding: dict) -> None:
        if binding["role"] == "deputy":
            raise _Refused("head or admin only")

    def _mesh_rate_limited(self, account) -> bool:
        now = time.monotonic()
        hits = [t for t in self._mesh_admin_rate.get(account.key, [])
                if now - t < ma.ADMIN_RATE_WINDOW_SECONDS]
        if len(hits) >= ma.ADMIN_RATE_LIMIT:
            self._mesh_admin_rate[account.key] = hits
            return True
        hits.append(now)
        self._mesh_admin_rate[account.key] = hits
        return False

    def _reply_fits(self, result: dict) -> bool:
        sealed = len(self._signed_control_reply(result)) \
            + ma.SEAL_OVERHEAD_BYTES
        return sealed <= ma.ADMIN_MAX_SEALED_REPLY_BYTES

    # -- claim / whoami / unbind --------------------------------------

    async def _mesh_claim(self, account, request: dict) -> dict:
        now = int(time.time())
        failures = self.mesh_claim_failures.get(account.key, {})
        if int(failures.get("lock_until", 0)) > now:
            raise _Refused(
                "too many wrong claim codes; wait and try again",
                code="locked")
        code = str(request.get("code", ""))
        digest = ma.code_hash(code) if ma.normalize_code(code) else ""
        entry = next(
            (c for c in self.mesh_claim_codes
             if ma.code_usable(c, now)
             and digest and hmac.compare_digest(
                 str(c.get("code_hash", "")), digest)), None)
        if entry is None:
            count = int(failures.get("count", 0)) + 1
            lock = now + ma.CLAIM_LOCK_SECONDS \
                if count >= ma.CLAIM_FAIL_LIMIT else 0
            self.mesh_claim_failures[account.key] = {
                "count": 0 if lock else count, "lock_until": lock}
            self.counters["mesh_claim_failures"] = \
                self.counters.get("mesh_claim_failures", 0) + 1
            self.audit(f"mesh:{account.key}", "mesh_claim_failed",
                       target=account.key, source="mesh")
            await self.async_save_state()
            raise _Refused("that claim code is not valid, was "
                           "already used, or has expired",
                           code="claim_failed")
        existing = self.mesh_binding_for(account)
        if existing is not None and (
                existing["role"] != entry["role"]
                or existing.get("body_id", "") != entry["body_id"]):
            raise _Refused(
                "a different role is already bound to this account; "
                "unbind it first", code="already_bound")
        entry["used_at"] = now
        self.mesh_claim_failures.pop(account.key, None)
        if existing is not None:
            existing["expires_at"] = now + ma.BINDING_TTL_SECONDS
            binding = existing
        else:
            binding = {
                "id": uuid.uuid4().hex, "username": account.username,
                "username_key": account.key,
                "secret_hash": ma.secret_hash(account.account_secret),
                "role": entry["role"], "body_id": entry["body_id"],
                "issued_by": entry.get("issued_by", ""),
                "created_at": now,
                "expires_at": now + ma.BINDING_TTL_SECONDS,
                "revoked": False}
            self.mesh_bindings.append(binding)
        self.audit(f"mesh:{account.key}", "mesh_role_claimed",
                   target=binding["id"], body_id=binding["body_id"],
                   source="mesh", detail=binding["role"])
        await self.async_save_state()
        return {"mesh_role": binding["role"],
                "mesh_role_body": binding["body_id"],
                "expires_at": binding["expires_at"],
                "message": f"{binding['role']} role bound to "
                           f"{account.username} over the mesh"}

    # -- lists ----------------------------------------------------------

    def _body_rows(self, binding: dict) -> list[dict]:
        rows = []
        seen = set()
        for group in sorted(self.groups.values(),
                            key=lambda g: g.created_at):
            if group.kind != "group":
                continue
            body_id = group.body_id or group.tag_hex
            if body_id in seen:
                continue
            if binding["role"] != "admin" and \
                    binding.get("body_id") != body_id:
                continue
            seen.add(body_id)
            rooms = self.body_groups(body_id)
            rows.append({
                "body_id": body_id,
                "body_name": _clean(group.body_name or group.name),
                "status": group.approval_status,
                "channel_slot": self.effective_channel_slot(group),
                "chats": sum(1 for g in rooms if not g.ended),
                "members": sum(1 for g in rooms
                               for m in g.members.values()
                               if not m.revoked),
                "main_group_tag": group.tag_hex})
        return rows

    def _chat_rows(self, binding: dict, body_id: str) -> list[dict]:
        rows = []
        for group in sorted(self.groups.values(),
                            key=lambda g: g.created_at):
            if group.kind.startswith("public_"):
                continue
            gid = group.body_id or group.tag_hex
            if binding["role"] != "admin" and \
                    binding.get("body_id") != gid:
                continue
            if body_id and gid != body_id:
                continue
            rows.append({
                "group_tag": group.tag_hex,
                "name": _clean(group.name), "kind": group.kind,
                "body_id": gid,
                "body_name": _clean(group.body_name or group.name),
                "status": group.approval_status,
                "channel_slot": self.effective_channel_slot(group),
                "epoch": group.epoch, "ended": group.ended,
                "members": sum(1 for m in group.members.values()
                               if not m.revoked)})
        return rows

    def _mesh_list(self, binding: dict, request: dict) -> dict:
        kind = _clean(request.get("kind", ""), 32)
        try:
            cursor = ma.parse_cursor(request.get("cursor", 0))
        except ValueError:
            raise HomeAssistantError("bad cursor")
        body_id = _clean(request.get("body_id", ""), 64)
        if kind == "pending_bodies":
            self._require_admin(binding)
            items = [{**r, "body_name": _clean(r["body_name"]),
                      "heads": [_clean(h) for h in r["heads"][:4]]}
                     for r in self.pending_bodies()]
        elif kind == "bodies":
            items = self._body_rows(binding)
        elif kind == "chats":
            if body_id:
                self._scope_body(binding, body_id)
            items = self._chat_rows(binding, body_id)
        elif kind == "members":
            group = self._group_from(binding, request)
            items = [{"member_id": m.member_id,
                      "name": _clean(m.name), "role": m.role,
                      "revoked": m.revoked,
                      "group_tag": group.tag_hex}
                     for m in sorted(group.members.values(),
                                     key=lambda m: m.member_id)]
        elif kind == "accounts":
            self._require_admin(binding)
            # Username/status/counts only.  Never verifier/secret.
            items = [{"username": _clean(a.username),
                      "status": a.status,
                      "contacts": len(a.contacts),
                      "blocked": len(a.blocked),
                      "reports": a.reports}
                     for a in sorted(self.public.accounts.values(),
                                     key=lambda a: a.key)]
        elif kind == "pending_deletes":
            items = []
            for row in self.pending_delete_payload("", True):
                if binding["role"] != "admin" and \
                        row["body_id"] != binding.get("body_id"):
                    continue
                items.append({
                    "request_id": row["request_id"],
                    "kind": row["kind"],
                    "kind_label": row["kind_label"],
                    "target": row["target"],
                    "name": _clean(row["name"]),
                    "body_id": row["body_id"],
                    "requested_at": row["requested_at"]})
        elif kind == "backups":
            items = []
            for row in self.deleted_backup_payload():
                if binding["role"] != "admin" and (
                        row["body_id"] != binding.get("body_id")
                        or row["kind"] == "public_account"):
                    continue
                items.append({**row, "name": _clean(row["name"])})
        elif kind == "bindings":
            items = [self._binding_row(b) for b in self.mesh_bindings
                     if not b.get("revoked")
                     and float(b.get("expires_at", 0)) > time.time()
                     and (binding["role"] == "admin"
                          or b.get("body_id") == binding.get("body_id"))]
        elif kind == "claim_codes":
            self._require_head_or_admin(binding)
            items = [self._code_row(c) for c in self.mesh_claim_codes
                     if ma.code_usable(c)
                     and (binding["role"] == "admin"
                          or c.get("body_id") == binding.get("body_id"))]
        else:
            raise HomeAssistantError(f"unknown list {kind!r}")
        chunk, next_cursor, has_more = ma.page(items, cursor)
        result = {"kind": kind, "items": chunk, "total": len(items),
                  "cursor": cursor, "next_cursor": next_cursor,
                  "has_more": has_more,
                  "body_id": body_id,
                  "group_tag": _clean(request.get("group_tag", ""), 64),
                  "mesh_role": binding["role"],
                  "mesh_role_body": binding.get("body_id", "")}
        # Packet cap binds harder than page size: shrink the page
        # until the signed+sealed reply fits the frame budget.
        while chunk and not self._reply_fits(
                {"op": "admin_list", **result}):
            chunk = chunk[:-1]
            result["items"] = chunk
            result["next_cursor"] = cursor + len(chunk)
            result["has_more"] = result["next_cursor"] < len(items)
        if items and not chunk:
            raise HomeAssistantError(
                "one row is too large for a mesh reply; "
                "use the local setup page")
        return result

    def _mesh_diagnostics(self, binding: dict) -> dict:
        # Counts only: no names, no content, no secrets.
        if binding["role"] == "admin":
            diag = self.diagnostics()
            return {
                "mesh_role": "admin", "mesh_role_body": "",
                "bodies": diag["bodies"], "chats": diag["groups"],
                "private_chats": diag["private_chats"],
                "members": diag["members"], "heads": diag["heads"],
                "public_accounts": diag["public_accounts"],
                "public_private_chats": diag["public_private_chats"],
                "public_group_chats": diag["public_group_chats"],
                "pending_bodies": diag["pending_bodies"],
                "pending_delete_requests":
                    diag["pending_delete_requests"],
                "deleted_backups": diag["deleted_backups"],
                "suspended_bodies": diag["suspended_bodies"],
                "transport_channels": diag["transport_channels"],
                "default_channel_slot": diag["default_channel_slot"],
                "plain_channel_relay": diag["plain_channel_relay"],
                "web_setup_enabled": diag["web_setup_enabled"],
                "web_remote_access": diag["web_remote_access"],
                "gateway_seen": diag["gateway_seen"],
                "counters": diag["counters"],
                "audit_entries": diag["audit_entries"]}
        rooms = self.body_groups(binding.get("body_id", ""))
        return {
            "mesh_role": binding["role"],
            "mesh_role_body": binding.get("body_id", ""),
            "chats": sum(1 for g in rooms if not g.ended),
            "members": sum(1 for g in rooms
                           for m in g.members.values() if not m.revoked),
            "pending_delete_requests": sum(
                1 for r in self.pending_deletes
                if r.get("body_id") == binding.get("body_id")),
            "status": rooms[0].approval_status if rooms else "gone",
            "channel_slot": (self.effective_channel_slot(rooms[0])
                             if rooms else None)}

    # -- main dispatch --------------------------------------------------

    async def _async_mesh_admin_op(self, op: str, request: dict,
                                   account) -> dict:
        try:
            result = await self._mesh_admin_inner(op, request, account)
        except _Refused as err:
            self.counters["mesh_admin_refused"] = \
                self.counters.get("mesh_admin_refused", 0) + 1
            return {"op": op, "error": str(err), "code": err.code}
        except Unauthorized:
            self.counters["mesh_admin_refused"] = \
                self.counters.get("mesh_admin_refused", 0) + 1
            return {"op": op, "error": "not allowed for your role",
                    "code": "refused"}
        except HomeAssistantError as err:
            return {"op": op, "error": str(err) or "not allowed",
                    "code": "error"}
        self.counters["mesh_admin_ops"] = \
            self.counters.get("mesh_admin_ops", 0) + 1
        return {"op": op, **result}

    async def _mesh_admin_inner(self, op: str, request: dict,
                                account) -> dict:
        if op == "admin_claim":
            if self._mesh_rate_limited(account):
                raise _Refused("rate limited; wait and try again",
                               code="rate_limited")
            return await self._mesh_claim(account, request)
        binding = self._require_binding(account)
        if binding["role"] == "deputy" and \
                op not in ma.DEPUTY_ACTIONS:
            raise _Refused("deputy role cannot do that")
        if self._mesh_rate_limited(account):
            raise _Refused("rate limited; wait and try again",
                           code="rate_limited")
        actor = f"mesh:{account.key}"
        role = binding["role"]
        is_admin = role == "admin"
        body_id = _clean(request.get("body_id", ""), 64)

        if op == "admin_whoami":
            return {"mesh_role": role,
                    "mesh_role_body": binding.get("body_id", ""),
                    "username": account.username,
                    "expires_at": binding.get("expires_at", 0),
                    "transport_channels": list(self.transport_channels),
                    "plain_channel_relay": self.plain_channel_relay,
                    "web_setup_enabled": self.web_setup_enabled,
                    "web_remote_access": self.web_remote_access,
                    "message": f"You are {role} over the mesh"
                               + ("" if is_admin else
                                  " for your own body only")}
        if op == "admin_unbind":
            binding["revoked"] = True
            self.audit(actor, "mesh_role_unbound",
                       target=binding["id"],
                       body_id=binding.get("body_id", ""),
                       source="mesh", detail=role)
            await self.async_save_state()
            return {"mesh_role": "", "mesh_role_body": "",
                    "message": "Role unbound from this account"}
        if op == "admin_list":
            return self._mesh_list(binding, request)
        if op == "admin_diagnostics":
            return self._mesh_diagnostics(binding)
        if op == "admin_issue_code":
            self._require_head_or_admin(binding)
            return await self.async_issue_claim_code(
                actor, is_admin=is_admin,
                head_bodies={binding.get("body_id", "")},
                role=str(request.get("role", "")),
                body_id=body_id or binding.get("body_id", ""),
                source="mesh")
        if op == "admin_revoke_binding":
            self._require_head_or_admin(binding)
            return await self.async_revoke_mesh_binding(
                actor, is_admin=is_admin,
                head_bodies={binding.get("body_id", "")},
                binding_id=_clean(request.get("binding_id", ""), 64),
                source="mesh")
        if op == "admin_revoke_code":
            self._require_head_or_admin(binding)
            return await self.async_revoke_claim_code(
                actor, is_admin=is_admin,
                head_bodies={binding.get("body_id", "")},
                code_id=_clean(request.get("code_id", ""), 64),
                source="mesh")

        # Top-admin-only setup actions.
        if op in ("admin_approve_body", "admin_reject_body",
                  "admin_suspend_body", "admin_set_body_channel",
                  "admin_set_transport", "admin_set_plain_relay",
                  "admin_set_web_setup",
                  "admin_approve_delete", "admin_reject_delete",
                  "admin_account_action", "admin_restore_account"):
            self._require_admin(binding)
            if op == "admin_approve_body":
                return await self.async_approve_body(
                    actor, True, body_id, request.get("channel_slot"))
            if op == "admin_reject_body":
                return await self.async_reject_body(actor, True, body_id)
            if op == "admin_suspend_body":
                return await self.async_suspend_body(actor, True, body_id)
            if op == "admin_set_body_channel":
                return await self.async_set_body_channel(
                    actor, True, body_id, request.get("channel_slot"))
            if op == "admin_set_transport":
                return await self.async_set_transport_channels(
                    actor, True, request.get("transport_channels"))
            if op == "admin_set_plain_relay":
                return await self.async_set_plain_channel_relay(
                    actor, True, request.get("enabled", True))
            if op == "admin_set_web_setup":
                return await self.async_set_web_setup(
                    actor, True, enabled=request.get("enabled"),
                    remote=request.get("remote"), source="mesh")
            if op == "admin_approve_delete":
                return await self.async_approve_delete(
                    actor, True,
                    _clean(request.get("request_id", ""), 64))
            if op == "admin_reject_delete":
                return await self.async_reject_delete(
                    actor, True,
                    _clean(request.get("request_id", ""), 64))
            if op == "admin_restore_account":
                username = _clean(request.get("target", ""))
                backup = next(
                    (b for b in self.deleted_backups
                     if b.get("kind") == "public_account"
                     and public_mod.username_key(b.get("name", ""))
                     == public_mod.username_key(username)), None)
                if backup is None:
                    raise HomeAssistantError(
                        "no deleted backup for that username")
                return await self.async_restore_deleted(
                    actor, True, backup["id"])
            action = _clean(request.get("action", ""), 32)
            username = _clean(request.get("target", ""))
            if public_mod.username_key(username) == account.key:
                raise _Refused(
                    "you cannot disable, delete, or reset your own "
                    "account from the admin screen")
            mapping = {"disable": "public_disable",
                       "enable": "public_enable",
                       "delete": "public_delete",
                       "reset_login": "public_reset_login"}
            if action not in mapping:
                raise HomeAssistantError("unknown account action")
            return await self.async_public_admin_action(
                actor, True, mapping[action], username)

        if op == "admin_cancel_delete":
            return await self.async_cancel_delete_request(
                actor, is_admin,
                _clean(request.get("request_id", ""), 64))
        if op in ("admin_restore_backup", "admin_purge_backup"):
            self._require_head_or_admin(binding)
            backup_id = _clean(request.get("backup_id", ""), 64)
            backup = next((b for b in self.deleted_backups
                           if b["id"] == backup_id), None)
            if backup is None:
                raise HomeAssistantError("unknown deleted backup")
            if not is_admin and (
                    backup.get("body_id") != binding.get("body_id")
                    or backup.get("kind") == "public_account"):
                raise _Refused("that backup is not yours")
            if op == "admin_restore_backup":
                return await self.async_restore_deleted(
                    actor, True, backup_id)
            return await self.async_purge_deleted_backup(
                actor, True, backup_id)

        if op == "admin_create_body":
            self._require_head_or_admin(binding)
            room = await self.async_create_body(
                actor, _clean(request.get("name", "")) or "Body",
                account.username, is_admin=is_admin,
                channel_slot=(request.get("channel_slot")
                              if is_admin else None))
            return {"body_id": room.body_id or room.tag_hex,
                    "name": room.name,
                    "status": room.approval_status,
                    "message": ("Body is live" if is_admin else
                                "Body created, waiting for admin "
                                "approval and channel choice")}
        if op == "admin_create_private":
            self._require_head_or_admin(binding)
            names = [_clean(request.get("member_a", "")),
                     _clean(request.get("member_b", ""))]
            if not all(names):
                raise HomeAssistantError(
                    "both private chat members need a name")
            if is_admin:
                return await self.async_create_private(
                    actor, True,
                    _clean(request.get("name", "")) or "Private chat",
                    [{"name": names[0]}, {"name": names[1]}],
                    channel_slot=request.get("channel_slot"))
            base = next((g for g in self.body_groups(
                binding.get("body_id", "")) if g.kind == "group"), None)
            if base is None:
                raise HomeAssistantError("your body is gone")
            group = create_group(
                _clean(request.get("name", "")) or "Private chat",
                body_id=binding["body_id"], body_name="Private chat",
                kind="private", channel_slot=base.channel_slot,
                approval_status=base.approval_status)
            while group.tag in self.groups:
                group = create_group(
                    group.name, body_id=binding["body_id"],
                    body_name="Private chat", kind="private",
                    channel_slot=base.channel_slot,
                    approval_status=base.approval_status)
            self.groups[group.tag] = group
            created = []
            for member_name in names:
                member = group.add_member(member_name)
                created.append({"member_id": member.member_id,
                                "name": member_name})
            self.audit(actor, "private_chat_created",
                       target=group.tag_hex, body_id=binding["body_id"],
                       source="mesh")
            await self.async_save_state()
            return {"group_tag": group.tag_hex, "name": group.name,
                    "members": created,
                    "next": "show each member their bundle once "
                            "with provision"}

        # Chat/member actions, scoped to the binding's body.
        if op == "admin_create_room":
            self._require_head_or_admin(binding)
            if request.get("group_tag"):
                base = self._group_from(binding, request)
            else:
                self._scope_body(binding, body_id)
                base = next((g for g in self.body_groups(body_id)
                             if g.kind == "group"), None)
                if base is None:
                    raise HomeAssistantError("unknown body")
            room = await self.async_create_room(
                actor, True, base,
                _clean(request.get("name", "")) or "Room")
            if not is_admin and self.member_for_user(room, actor) is None:
                room.add_member(account.username, user_id=actor,
                                role="head")
                await self.async_save_state()
            return {"group_tag": room.tag_hex, "name": room.name,
                    "body_id": room.body_id}
        if op == "admin_delete_body":
            self._require_head_or_admin(binding)
            self._scope_body(binding, body_id)
            if is_admin:
                return await self.async_delete_body(
                    actor, True, body_id, source="mesh")
            rooms = self.body_groups(body_id)
            if not rooms:
                raise HomeAssistantError("unknown body")
            return await self._async_request_delete(
                actor, "delete_body", body_id,
                rooms[0].body_name or rooms[0].name, body_id,
                source="mesh")

        group = self._group_from(binding, request)
        gid = group.body_id or group.tag_hex
        if op == "admin_rename":
            return await self.async_rename_group(
                actor, True, group, _clean(request.get("name", ""), 120),
                source="mesh")
        if op == "admin_rotate":
            sent = await self.async_rotate_locked_group(
                actor, True, group)
            self.audit(actor, "rotate", target=group.tag_hex,
                       body_id=gid, source="mesh")
            await self.async_save_state()
            return {"group_tag": group.tag_hex, "epoch": group.epoch,
                    "key_updates_sent": sent}
        if op == "admin_add_member":
            member_role = _clean(request.get("role", "worker"),
                                 16).lower() or "worker"
            if member_role not in access_mod.ROLES:
                raise HomeAssistantError("unknown role")
            if member_role != "worker":
                self._require_head_or_admin(binding)
            if group.approval_status == "suspended" and not is_admin:
                raise HomeAssistantError(
                    "this body is suspended by the admin")
            member = await self.async_add_member(
                group, _clean(request.get("name", "")) or "Member",
                role=member_role, actor=actor, is_admin=True)
            self.audit(actor, "add_member",
                       target=str(member.member_id), body_id=gid,
                       source="mesh")
            result: dict[str, Any] = {
                "member_id": member.member_id,
                "group_tag": group.tag_hex,
                "provisioning_bundle": None}
            if role == "deputy":
                result["limit"] = ("bundle not shown to deputy; a "
                                   "head/admin provisions it")
            elif not self.is_live(group):
                result["limit"] = ("waiting for admin approval: no "
                                   "bundle until the body is live")
            else:
                bundle = group.provisioning_bundle(
                    member, server_public_key=self.signing_public_key,
                    channel_slot=self.effective_channel_slot(group))
                if self._reply_fits({"op": op, **result,
                                     "provisioning_bundle": bundle}):
                    result["provisioning_bundle"] = group.claim_bundle(
                        member, actor,
                        server_public_key=self.signing_public_key,
                        channel_slot=self.effective_channel_slot(group))
                    self.audit(actor, "provisioning_shown",
                               target=str(member.member_id),
                               body_id=gid, source="mesh")
                else:
                    result["limit"] = (
                        "bundle too large for one capped mesh reply; "
                        "it was not shown -- use provision on the "
                        "local setup page")
            await self.async_save_state()
            return result
        if op == "admin_remove_member":
            member_id = int(request.get("member_id", 0) or 0)
            member = group.members.get(member_id)
            if member is None:
                raise HomeAssistantError("unknown member_id")
            if role == "deputy" and member.role != "worker":
                raise _Refused("deputy removes workers only")
            if not is_admin and member.role == "head":
                heads = [m for m in group.members.values()
                         if m.role == "head" and not m.revoked]
                if len(heads) <= 1:
                    raise HomeAssistantError(
                        "cannot remove the last head")
            if group.approval_status == "suspended" and not is_admin:
                raise HomeAssistantError(
                    "this body is suspended by the admin")
            return await self.async_remove_member(
                actor, True, group, member_id)
        if op == "admin_set_role":
            self._require_head_or_admin(binding)
            member_id = int(request.get("member_id", 0) or 0)
            member = group.members.get(member_id)
            new_role = _clean(request.get("role", ""), 16).lower()
            if member is not None and not is_admin \
                    and member.role == "head" and new_role != "head":
                heads = [m for m in group.members.values()
                         if m.role == "head" and not m.revoked]
                if len(heads) <= 1:
                    raise HomeAssistantError(
                        "cannot demote the last head")
            return await self.async_set_role(
                actor, True, group, member_id, new_role)
        if op == "admin_provision":
            self._require_head_or_admin(binding)
            member_id = int(request.get("member_id", 0) or 0)
            member = group.members.get(member_id)
            if member is None or member.revoked:
                raise HomeAssistantError("unknown member_id")
            self._require_live(group)
            # Cap check BEFORE the shown-once claim, so a bundle
            # that cannot fit is not burned.
            bundle = group.provisioning_bundle(
                member, server_public_key=self.signing_public_key,
                channel_slot=self.effective_channel_slot(group))
            if not self._reply_fits(
                    {"op": op, "group_tag": group.tag_hex,
                     "member_id": member_id,
                     "provisioning_bundle": bundle}):
                raise HomeAssistantError(
                    "bundle too large for one capped mesh reply; "
                    "it was not shown -- use the local setup page")
            shown = await self.async_provision_bundle(
                actor, True, group, member_id,
                reissue=bool(request.get("reissue")), source="mesh")
            return {"group_tag": group.tag_hex,
                    "member_id": member_id,
                    "provisioning_bundle":
                        shown["provisioning_bundle"],
                    "message": "Bundle shown once. Give it only to "
                               "that member."}
        if op == "admin_delete_room":
            self._require_head_or_admin(binding)
            if group.ended:
                raise HomeAssistantError("this chat is already deleted")
            if is_admin:
                return await self.async_delete_room(
                    actor, True, group, source="mesh")
            return await self._async_request_delete(
                actor, "delete_room", group.tag_hex, group.name, gid,
                source="mesh")
        if op == "admin_end_private":
            self._require_head_or_admin(binding)
            if group.kind != "private":
                raise HomeAssistantError("not a private chat")
            if group.ended:
                raise HomeAssistantError("this chat is already deleted")
            if is_admin:
                return await self._execute_end_private(actor, group)
            return await self._async_request_delete(
                actor, "end_private", group.tag_hex, group.name, gid,
                source="mesh")
        raise HomeAssistantError(f"unknown admin op {op!r}")
