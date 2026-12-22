"""Meshtastic Locked Groups.

A locked department/group messaging layer on top of the upstream
meshtastic/home-assistant integration.  Upstream owns the radio: it hears
channels, fires ``meshtastic_api_text_message`` events, and sends through
``meshtastic.send_text``.  This integration owns the locking: it opens
app-locked uplinks, sorts each message into its group's locked history,
and relays it back out locked to that group only.

Public chat needs no login.  Locked groups are reached through the app,
which logs into this Home Assistant server with a username and password
before it can connect here; a logged-in user may open only the groups
they are a member of.  Provisioning services stay admin-only.  No
entities are created, so group names and messages never appear in
entity states that every Home Assistant user can see.
"""

from __future__ import annotations

import asyncio
import json
import logging
import time
from typing import Any

import voluptuous as vol
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import Event, HomeAssistant, ServiceCall, SupportsResponse
from homeassistant.exceptions import HomeAssistantError, Unauthorized
from homeassistant.helpers import config_validation as cv
from homeassistant.helpers.storage import Store

from . import access as access_mod
from . import protocol
from .const import (
    CONF_ALWAYS_RELAY,
    CONF_AUTHORIZED_EMERGENCY_NODES,
    CONF_EMERGENCY_CHANNEL,
    CONF_FALLBACK_CHANNELS,
    CONF_GATEWAY_NODE_ID,
    CONF_HISTORY_SIZE,
    CONF_NOTIFY_SERVICE,
    CONF_PUBLIC_BASE_URL,
    CONF_PUBLIC_CHANNEL,
    CONF_TRANSPORT_CHANNEL,
    CONF_TRUST_PROXY,
    DEFAULT_EMERGENCY_CHANNEL,
    DEFAULT_FALLBACK_CHANNELS,
    DEFAULT_HISTORY_SIZE,
    DEFAULT_PUBLIC_CHANNEL,
    DEFAULT_TRANSPORT_CHANNEL,
    DOMAIN,
    EVENT_MESSAGE,
    PRESENCE_CHECK_IN_SECONDS,
    PRESENCE_FRESH_SECONDS,
    STORAGE_VERSION,
    UPSTREAM_SEND_SERVICE,
    UPSTREAM_TEXT_EVENT,
)
from .models import (
    EMERGENCY_PREFIX,
    Group,
    classify_plain,
    create_group,
    fallback_rebroadcast,
    parse_channel_slots,
)

_LOGGER = logging.getLogger(__name__)


class LockedGroupsManager:
    """Holds groups, keys, and per-group sealed history."""

    def __init__(self, hass: HomeAssistant, entry: ConfigEntry) -> None:
        self.hass = hass
        self.entry = entry
        config = {**entry.data, **entry.options}
        self.gateway_node_id: int | None = config.get(CONF_GATEWAY_NODE_ID)
        self.transport_channel = int(
            config.get(CONF_TRANSPORT_CHANNEL, DEFAULT_TRANSPORT_CHANNEL)
        )
        self.public_channel = int(config.get(CONF_PUBLIC_CHANNEL, DEFAULT_PUBLIC_CHANNEL))
        self.emergency_channel = int(
            config.get(CONF_EMERGENCY_CHANNEL, DEFAULT_EMERGENCY_CHANNEL)
        )
        try:
            self.fallback_channels = set(
                parse_channel_slots(
                    config.get(CONF_FALLBACK_CHANNELS, DEFAULT_FALLBACK_CHANNELS)
                )
            )
        except ValueError:
            self.fallback_channels = set()
        self.authorized_emergency_nodes = {
            int(n) for n in config.get(CONF_AUTHORIZED_EMERGENCY_NODES, [])
        }
        self.history_size = int(config.get(CONF_HISTORY_SIZE, DEFAULT_HISTORY_SIZE))
        self.groups: dict[bytes, Group] = {}
        self._state_store: Store = Store(hass, STORAGE_VERSION, f"{DOMAIN}.state")
        self._history_stores: dict[str, Store] = {}
        self._history: dict[str, list[dict[str, Any]]] = {}
        self.notify_service = str(config.get(CONF_NOTIFY_SERVICE) or "")
        self.public_base_url = str(config.get(CONF_PUBLIC_BASE_URL) or "").rstrip("/")
        self.trust_proxy = bool(config.get(CONF_TRUST_PROXY, False))
        self.always_relay = bool(config.get(CONF_ALWAYS_RELAY, False))
        # Presence check-ins: memory only, never persisted.  Restart
        # = nobody present = relay, the safe side.
        self.presence = access_mod.PresenceTracker(PRESENCE_FRESH_SECONDS)
        self.access = access_mod.AccessState()
        self.limiter = access_mod.RateLimiter()
        self.counters = {"failed_envelopes": 0, "replay_drops": 0,
                         "unknown_group": 0, "stale_epoch": 0,
                         "fallback_rebroadcasts": 0, "locked_accepted": 0,
                         "relay_sent": 0, "relay_skipped_presence": 0,
                         "check_ins": 0}
        self._seen_packet_ids: set[tuple[int, int]] = set()
        # Serializes add-member / application-approval so two
        # concurrent calls cannot both register the same verified
        # contact (check-then-upsert across awaits).
        self._contact_lock = asyncio.Lock()
        self._fallback_rebroadcast_at: dict[Any, float] = {}

    # -- persistence -----------------------------------------------------

    async def async_load(self) -> None:
        state = await self._state_store.async_load() or {}
        for group_data in state.get("groups", []):
            group = Group.from_dict(group_data)
            self.groups[group.tag] = group
        self.access = access_mod.AccessState.from_dict(state.get("access", {}))
        self.counters.update(state.get("counters", {}))
        for group in self.groups.values():
            await self._async_load_history(group.tag_hex)
        await self._async_load_history("public")
        await self._async_load_history("emergency")

    async def async_save_state(self) -> None:
        await self._state_store.async_save({
            "groups": [g.to_dict() for g in self.groups.values()],
            "access": self.access.to_dict(),
            "counters": self.counters,
        })

    def _history_store(self, key: str) -> Store:
        if key not in self._history_stores:
            self._history_stores[key] = Store(
                self.hass, STORAGE_VERSION, f"{DOMAIN}.history.{key}"
            )
        return self._history_stores[key]

    async def _async_load_history(self, key: str) -> None:
        data = await self._history_store(key).async_load() or {}
        self._history[key] = list(data.get("records", []))

    async def _async_append_history(self, key: str, record: dict[str, Any]) -> None:
        records = self._history.setdefault(key, [])
        records.append(record)
        del records[:-self.history_size]
        await self._history_store(key).async_save({"records": records})

    # -- group administration ---------------------------------------------

    async def async_create_group(self, name: str) -> Group:
        group = create_group(name)
        while group.tag in self.groups:  # 4-byte tag collision guard
            group = create_group(name)
        self.groups[group.tag] = group
        await self.async_save_state()
        return group

    def group_by_tag_hex(self, tag_hex: str) -> Group:
        try:
            group = self.groups.get(bytes.fromhex(tag_hex))
        except ValueError:
            group = None
        if group is None:
            raise HomeAssistantError(f"unknown group tag {tag_hex!r}")
        return group

    def member_for_user(self, group: Group, user_id: str | None):
        if not user_id:
            return None
        for member in group.members.values():
            if member.user_id == user_id and not member.revoked:
                return member
        return None

    def groups_for_user(self, user_id: str | None) -> list[Group]:
        return [
            g for g in self.groups.values()
            if self.member_for_user(g, user_id) is not None
        ]

    # -- roles / audit ------------------------------------------------------

    def audit(self, actor: str, action: str, *, target: str = "",
              body_id: str = "", source: str = "", detail: str = "") -> None:
        self.access.audit.record(actor=actor or "system", action=action,
                                 target=target, body_id=body_id,
                                 source=source, detail=detail)

    def role_in_body(self, body_id: str, user_id: str | None) -> str | None:
        """Highest role this login holds in the body, or None."""
        if not user_id:
            return None
        best = None
        for group in self.groups.values():
            if (group.body_id or group.tag_hex) != body_id or group.ended:
                continue
            member = self.member_for_user(group, user_id)
            if member is None:
                continue
            if member.role == "head":
                return "head"
            if member.role == "deputy":
                best = "deputy"
            elif best is None:
                best = "worker"
        return best

    def bodies_with_role(self, user_id: str | None,
                         roles: tuple[str, ...]) -> set[str]:
        bodies = {(g.body_id or g.tag_hex) for g in self.groups.values()}
        return {b for b in bodies
                if self.role_in_body(b, user_id) in roles}

    def can(self, user_id: str | None, is_admin: bool, action: str,
            group: Group) -> bool:
        if is_admin:
            return True
        role = self.role_in_body(group.body_id or group.tag_hex, user_id)
        return access_mod.role_can(role, action)

    def _require(self, user_id: str | None, is_admin: bool, action: str,
                 group: Group) -> None:
        if not self.can(user_id, is_admin, action, group):
            raise Unauthorized

    async def async_add_member(self, group: Group, name: str, *,
                               node_id: int | None = None,
                               user_id: str | None = None,
                               role: str = "worker",
                               email: str = "", username: str = "",
                               actor: str = "", is_admin: bool = False):
        async with self._contact_lock:
            return await self._async_add_member_locked(
                group, name, node_id=node_id, user_id=user_id, role=role,
                email=email, username=username, actor=actor,
                is_admin=is_admin)

    async def _async_add_member_locked(self, group: Group, name: str, *,
                                       node_id: int | None = None,
                                       user_id: str | None = None,
                                       role: str = "worker",
                                       email: str = "", username: str = "",
                                       actor: str = "",
                                       is_admin: bool = False):
        actor_role = self.role_in_body(
            group.body_id or group.tag_hex, actor)
        # A deputy must not add their own user_id to a room in their
        # body: that would hand them the bundle and the room history
        # (incl. the previous epoch) they were never a member of.
        # Head/admin self-add stays allowed.
        if (not is_admin and actor_role == "deputy" and user_id
                and user_id == actor):
            raise Unauthorized
        if user_id and self.access.account_conflict(
                user_id, username=username, email=email):
            raise HomeAssistantError(
                "that username or email is already registered")
        if any(not m.revoked for m in group.members.values()):
            await self.async_rotate_group(group)  # new key sees no past
        member = group.add_member(name, node_id, user_id, role=role)
        if user_id and (email or username):
            # A head/deputy entry is NOT recovery-trusted: username
            # verifies only if it matches the target's actual HA
            # login, email only if an admin set it (else pending
            # token proof).  Otherwise a head could plant a verified
            # email they control on a victim and receive the
            # victim's recovery token.
            target_ha_username = await self.async_ha_username(user_id)
            username_verified, email_verified = (
                access_mod.add_member_contact_verification(
                    is_admin=is_admin, username=username, email=email,
                    target_ha_username=target_ha_username))
            if self.access.account_conflict(
                    user_id, username=username, email=email):
                raise HomeAssistantError(
                    "that username or email is already registered")
            self.access.upsert_account(
                user_id, username=username, email=email,
                display_name=name, username_verified=username_verified,
                email_verified=email_verified)
        await self.async_save_state()
        return member

    async def async_provision_bundle(self, actor: str, is_admin: bool,
                                     group: Group, member_id: int,
                                     reissue: bool = False,
                                     source: str = "") -> dict:
        """Shown-once bundle disclosure, least privilege.

        Admin/head may show any member's bundle once; a repeat needs
        explicit reissue=True and is audited as a reissue.  A deputy
        (or any member) may claim only their OWN bundle, once, and
        cannot reissue.  Nobody gets another member's secret by
        asking twice.
        """
        member = group.members.get(member_id)
        if member is None or member.revoked:
            raise HomeAssistantError("unknown member_id")
        own = bool(actor) and member.user_id == actor
        manager_role = is_admin or self.role_in_body(
            group.body_id or group.tag_hex, actor) == "head"
        if not manager_role and not own:
            raise Unauthorized
        if reissue and not manager_role:
            raise Unauthorized
        bundle = group.claim_bundle(member, actor, reissue=reissue)
        if bundle is None:
            raise HomeAssistantError(
                "bundle already shown; a head or admin must reissue it")
        self.audit(actor, "provisioning_reissued" if reissue
                   else "provisioning_shown",
                   target=str(member.member_id),
                   body_id=group.body_id or group.tag_hex, source=source)
        await self.async_save_state()
        return {"provisioning_bundle": bundle}

    async def async_create_room(self, actor: str, is_admin: bool,
                                base: Group, name: str) -> Group:
        self._require(actor, is_admin, "create_room", base)
        room = create_group(name, body_id=base.body_id or base.tag_hex,
                            body_name=base.body_name or base.name)
        while room.tag in self.groups:
            room = create_group(name, body_id=base.body_id or base.tag_hex,
                                body_name=base.body_name or base.name)
        self.groups[room.tag] = room
        # The head who creates a room is head of it too.
        creator = self.member_for_user(base, actor)
        if creator is not None:
            room.add_member(creator.name, creator.node_id, actor, role="head")
        await self.async_save_state()
        self.audit(actor, "create_room", target=room.tag_hex,
                   body_id=room.body_id)
        await self.async_save_state()
        return room

    async def async_remove_member(self, actor: str, is_admin: bool,
                                  group: Group, member_id: int) -> dict:
        self._require(actor, is_admin, "remove_member", group)
        member = group.members.get(member_id)
        if member is None:
            raise HomeAssistantError("unknown member_id")
        if not is_admin:
            actor_role = self.role_in_body(
                group.body_id or group.tag_hex, actor)
            # Deputy removes workers only: never a head, never another
            # deputy.  Head removes anyone but the last head.
            if actor_role == "deputy" and member.role != "worker":
                raise Unauthorized
            if member.role == "head":
                heads = [m for m in group.members.values()
                         if m.role == "head" and not m.revoked]
                if len(heads) <= 1:
                    raise HomeAssistantError("cannot remove the last head")
        member.revoked = True
        await self.async_save_state()
        sent = await self.async_rotate_group(group)
        self.audit(actor, "remove_member", target=str(member_id),
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        return {"revoked": member_id, "epoch": group.epoch,
                "key_updates_sent": sent}

    async def async_set_role(self, actor: str, is_admin: bool, group: Group,
                             member_id: int, role: str) -> dict:
        self._require(actor, is_admin, "set_role", group)
        if role not in access_mod.ROLES:
            raise HomeAssistantError("unknown role")
        member = group.members.get(member_id)
        if member is None or member.revoked:
            raise HomeAssistantError("unknown member_id")
        if member.role == "head" and role != "head" and not is_admin:
            heads = [m for m in group.members.values()
                     if m.role == "head" and not m.revoked]
            if len(heads) <= 1:
                raise HomeAssistantError("cannot demote the last head")
        member.role = role
        self.audit(actor, "set_role", target=str(member_id),
                   body_id=group.body_id or group.tag_hex, detail=role)
        await self.async_save_state()
        return {"member_id": member_id, "role": role}

    # -- email / HA account machinery ----------------------------------------
    # Home Assistant has no public API for creating a username/password
    # login or resetting one; that lives in its built-in auth provider.
    # The helpers below use it when present and report the exact limit
    # when not, instead of faking success.

    async def async_send_email(self, to: str, subject: str, body: str) -> bool:
        if not self.notify_service or not to:
            _LOGGER.warning("Locked Groups email not sent: no notify "
                            "service configured")
            return False
        domain, _, service = self.notify_service.partition(".")
        if not service:
            return False
        try:
            await self.hass.services.async_call(
                domain, service,
                {"title": subject, "message": body, "target": to},
                blocking=True)
            return True
        except Exception:  # notify platform differences must not leak
            _LOGGER.warning("Locked Groups email send failed")
            return False

    def _ha_auth_provider(self):
        for provider in getattr(self.hass.auth, "auth_providers", []):
            if getattr(provider, "type", "") == "homeassistant":
                return provider
        return None

    async def async_ha_create_login(self, username: str, display_name: str):
        """Return (user_id, temporary_password, limit_note)."""
        import secrets as _secrets

        provider = self._ha_auth_provider()
        data = getattr(provider, "data", None)
        if provider is None or data is None or not hasattr(data, "add_auth"):
            return None, None, ("Home Assistant auth provider API not "
                                "available; admin must create the login "
                                "in Settings > People, then link it.")
        temp_password = _secrets.token_urlsafe(18)
        try:
            data.add_auth(username, temp_password)
            await data.async_save()
            credentials = await provider.async_get_or_create_credentials(
                {"username": username})
            user = await self.hass.auth.async_create_user(display_name)
            await self.hass.auth.async_link_user(user, credentials)
            return user.id, temp_password, ""
        except Exception as err:
            return None, None, f"login creation failed: {type(err).__name__}"

    async def async_ha_set_password(self, user_id: str,
                                    new_password: str) -> tuple[bool, str]:
        provider = self._ha_auth_provider()
        data = getattr(provider, "data", None)
        # The registry username must NEVER aim a password change:
        # only the credential username HA itself holds for this
        # exact user_id.  (A registry claim, verified or not, could
        # name someone else's login.)
        username = await self.async_ha_username(user_id)
        if provider is None or data is None or not username \
                or not hasattr(data, "change_password"):
            return False, ("Home Assistant password API not available for "
                           "this account; an admin must reset it in "
                           "Settings > People.")
        try:
            data.change_password(username, new_password)
            await data.async_save()
            return True, ""
        except Exception as err:
            return False, f"password change failed: {type(err).__name__}"

    async def async_ha_disable_mfa(self, user_id: str) -> tuple[bool, str]:
        user = await self.hass.auth.async_get_user(user_id)
        if user is None:
            return False, "unknown user"
        modules = list(getattr(user, "mfa_modules", {}) or {})
        try:
            for module_id in modules:
                await self.hass.auth.async_disable_user_mfa(user, module_id)
            return True, "" if modules else "no MFA modules were enabled"
        except Exception as err:
            return False, f"MFA disable failed: {type(err).__name__}"

    async def async_ha_username(self, user_id: str) -> str:
        """The actor's actual HA login username, or "" if unknown."""
        try:
            user = await self.hass.auth.async_get_user(user_id)
        except Exception:
            return ""
        for cred in getattr(user, "credentials", []) if user else []:
            if cred.auth_provider_type == "homeassistant":
                return str(cred.data.get("username", ""))
        return ""

    async def async_set_my_contact(self, actor: str, data: dict,
                                   source: str = "") -> dict:
        async with self._contact_lock:
            return await self._async_set_my_contact_locked(
                actor, data, source)

    async def _async_set_my_contact_locked(self, actor: str, data: dict,
                                           source: str = "") -> dict:
        """Self-service contact claim, verified before it routes.

        Username must match the actor's HA login username when known
        (then it is verified); with no known login username it is
        stored unverified and is not findable.  Email is pending
        until the emailed token is entered; pending email is never
        used for private-chat lookup or recovery.  Display name is a
        label only and routes nothing.
        """
        email = str(data.get("email", "")).strip()
        username = str(data.get("username", "")).strip()
        if email and not access_mod.valid_email(email):
            raise HomeAssistantError("invalid email")
        if username and not access_mod.valid_username(username):
            raise HomeAssistantError("invalid username")
        if self.access.account_conflict(actor, username=username,
                                        email=email):
            raise HomeAssistantError(
                "that username or email is already registered")
        ha_username = await self.async_ha_username(actor)
        username_verified = False
        if username:
            if ha_username and access_mod.normalize_lookup(username) \
                    != access_mod.normalize_lookup(ha_username):
                raise HomeAssistantError(
                    "username must match your Home Assistant login")
            username_verified = bool(ha_username)
        existing = self.access.accounts.get(actor)
        already_verified = bool(
            existing and existing.email_verified and email
            and access_mod.normalize_lookup(existing.email)
            == access_mod.normalize_lookup(email))
        account = self.access.upsert_account(
            actor, username=username,
            email="" if already_verified else email,
            display_name=str(data.get("display_name", "")),
            username_verified=username_verified, email_verified=False)
        result: dict[str, Any] = {"account": account.to_dict()}
        if email and not already_verified:
            if not self.limiter.allow(f"verify-email:{actor}", 3, 3600):
                result["email_verification_sent"] = False
                result["limit"] = "too many verification emails; wait"
            else:
                token = self.access.issue_email_verify_token(actor, email)
                link = (f"{self.public_base_url}/api/{DOMAIN}/setup"
                        if self.public_base_url else "the setup page")
                sent = await self.async_send_email(
                    email, "Verify your Locked Groups email",
                    f"Enter this one-time token at {link} within one "
                    f"hour to verify this email for private chat and "
                    f"recovery: {token}. If you did not ask, ignore "
                    f"this email.")
                result["email_verification_sent"] = sent
                if not sent:
                    result["limit"] = ("verification email not sent: no "
                                       "notify service configured")
        self.audit(actor, "contact_updated", source=source)
        await self.async_save_state()
        return result

    async def async_verify_email(self, actor: str, token: str,
                                 source: str = "") -> dict:
        async with self._contact_lock:
            return await self._async_verify_email_locked(
                actor, token, source)

    async def _async_verify_email_locked(self, actor: str, token: str,
                                         source: str = "") -> dict:
        if not self.limiter.allow(f"verify-email-try:{actor}", 10, 3600):
            raise HomeAssistantError("too many attempts; wait")
        peeked = self.access.peek_token(token, "email_verify")
        if peeked is None or peeked.user_id != actor:
            self.audit(actor, "email_verify_failed", source=source)
            await self.async_save_state()
            raise HomeAssistantError("verification token invalid or expired")
        user_id = self.access.verify_email_token(token)
        if user_id is None:
            self.audit(actor, "email_verify_failed", source=source)
            await self.async_save_state()
            raise HomeAssistantError("verification token invalid or expired")
        self.audit(actor, "email_verified", source=source)
        await self.async_save_state()
        account = self.access.accounts.get(actor)
        return {"verified": True,
                "account": account.to_dict() if account else None}

    # -- self-service applications -------------------------------------------

    async def async_submit_application(self, fields: dict, source: str) -> str:
        org = str(fields.get("org_name", "")).strip()
        head_name = str(fields.get("head_name", "")).strip()
        email = str(fields.get("head_email", "")).strip()
        username = str(fields.get("desired_username", "")).strip()
        if not org or not head_name or not access_mod.valid_email(email) \
                or not access_mod.valid_username(username):
            # Same generic answer either way; nothing is confirmed.
            return access_mod.GENERIC_APPLICATION
        if not self.limiter.allow(
                f"apply-email:{access_mod.normalize_lookup(email)}",
                3, 86400):
            return access_mod.GENERIC_APPLICATION
        if self.access.application_blocked(head_email=email,
                                           desired_username=username):
            # Duplicate pending/verified username or email, or the
            # pending cap: generic answer, nothing stored.
            return access_mod.GENERIC_APPLICATION
        app = self.access.add_application(
            org_name=org, head_name=head_name, head_email=email,
            desired_username=username, proof=str(fields.get("proof", "")),
            room_name=str(fields.get("room_name", "")))
        self.audit("applicant", "application_submitted", target=app.id,
                   source=source)
        await self.async_save_state()
        return access_mod.GENERIC_APPLICATION

    async def async_decide_application(self, actor: str, is_admin: bool,
                                       app_id: str, approve: bool,
                                       source: str = "",
                                       head_user_id: str = "") -> dict:
        async with self._contact_lock:
            return await self._async_decide_application_locked(
                actor, is_admin, app_id, approve, source,
                head_user_id=head_user_id)

    async def _async_decide_application_locked(
            self, actor: str, is_admin: bool, app_id: str,
            approve: bool, source: str = "",
            head_user_id: str = "") -> dict:
        # Main admin only: approval is the admin-trusted contact
        # path, so the actor must actually be an admin.
        if not is_admin:
            raise Unauthorized
        self.access.expire_applications()
        app = self.access.applications.get(app_id)
        if app is None or app.status != "pending":
            raise HomeAssistantError("application not pending")
        if not approve:
            app.decided_by, app.decided_at = actor, int(time.time())
            app.status = "rejected"
            self.audit(actor, "application_rejected", target=app.id,
                       source=source)
            await self.async_save_state()
            return {"status": "rejected"}
        # Conflict first: never create a group/login that then cannot
        # be linked because the username/email is already verified
        # to someone else (unless it is the supplied head login).
        holders = [self.access.find_account(app.desired_username),
                   self.access.find_account(app.head_email)]
        if any(h is not None and h.user_id != head_user_id
               for h in holders):
            return {"status": "pending",
                    "limit": "desired username or head email already "
                             "registered to another account"}
        # Login before group: if login creation is unavailable/fails
        # and the admin did not supply an existing head login id, the
        # application stays pending and NO orphan group is created.
        user_id = head_user_id or None
        temp_password = None
        limit = ""
        if user_id:
            user = await self.hass.auth.async_get_user(user_id)
            if user is None:
                return {"status": "pending",
                        "limit": "supplied head user id not found"}
        else:
            user_id, temp_password, limit = await self.async_ha_create_login(
                app.desired_username, app.head_name)
            if not user_id:
                self.audit(actor, "application_approval_blocked",
                           target=app.id, source=source,
                           detail="login_unavailable")
                await self.async_save_state()
                return {"status": "pending",
                        "limit": limit or "login creation failed; create "
                                 "the login in Settings > People and "
                                 "approve again with its user id"}
        group = await self.async_create_group(app.room_name or app.org_name)
        group.body_name = app.org_name
        member = group.add_member(app.head_name, user_id=user_id, role="head")
        app.decided_by, app.decided_at = actor, int(time.time())
        app.status, app.group_tag = "approved", group.tag_hex
        # Approved application is admin-trusted for the email (the
        # main admin checked the application), but the username
        # still verifies only if it matches that login's actual HA
        # username -- a supplied existing head login may differ.
        ha_username = await self.async_ha_username(user_id)
        username_verified, email_verified = (
            access_mod.add_member_contact_verification(
                is_admin=True, username=app.desired_username,
                email=app.head_email, target_ha_username=ha_username))
        if temp_password and not ha_username:
            # Login was just created with exactly this username.
            username_verified = True
        self.access.upsert_account(
            user_id, username=app.desired_username, email=app.head_email,
            display_name=app.head_name,
            username_verified=username_verified,
            email_verified=email_verified)
        bundle = group.claim_bundle(member, actor)
        # Persist shown-once before any await that could be cut by a
        # restart (the email send below).
        await self.async_save_state()
        result: dict[str, Any] = {
            "status": "approved", "group_tag": group.tag_hex,
            "body_id": group.body_id, "head_member_id": member.member_id,
            "head_user_id": user_id,
            # Shown once to the approving admin, for the head only.
            "provisioning_bundle": bundle,
        }
        token = self.access.issue_reset_token(user_id)
        link = (f"{self.public_base_url}/api/{DOMAIN}/setup"
                if self.public_base_url else "the setup page")
        emailed = await self.async_send_email(
            app.head_email, "Your Locked Groups login",
            f"Your group was approved. Username: "
            f"{app.desired_username}. Set your password with this "
            f"one-time token at {link} within one hour: {token}")
        result["set_password_email_sent"] = emailed
        if not emailed and temp_password:
            # No email path: hand the temporary password to the
            # approving admin once, for the head only.
            result["temporary_password"] = temp_password
        if limit:
            result["limit"] = limit
        self.audit(actor, "application_approved", target=app.id,
                   body_id=group.body_id, source=source)
        await self.async_save_state()
        return result

    # -- account recovery ------------------------------------------------------

    async def async_request_password_reset(self, identifier: str,
                                           source: str) -> str:
        account = self.access.find_account(identifier)
        if account and account.email and account.email_verified:
            token = self.access.issue_reset_token(account.user_id)
            link = (f"{self.public_base_url}/api/{DOMAIN}/setup"
                    if self.public_base_url else "the setup page")
            await self.async_send_email(
                account.email, "Locked Groups password reset",
                f"Use this one-time token at {link} within one hour to "
                f"set a new password: {token}. If you did not ask, "
                f"ignore this email.")
            self.audit(account.user_id, "password_reset_requested",
                       source=source)
            await self.async_save_state()
        return access_mod.GENERIC_RECOVERY

    async def async_reset_password(self, token: str, new_password: str,
                                   source: str) -> dict:
        if len(new_password or "") < 10:
            raise HomeAssistantError("password must be at least 10 characters")
        peeked = self.access.peek_token(token, "password")
        if peeked is None:
            self.audit("unknown", "password_reset_failed", source=source)
            await self.async_save_state()
            raise HomeAssistantError("reset token invalid or expired")
        user_id = peeked.user_id
        ok, limit = await self.async_ha_set_password(user_id, new_password)
        if ok:
            # Consume only after the password actually changed; a
            # failed HA call leaves the token usable until expiry.
            self.access.consume_token(token, "password")
        self.audit(user_id, "password_reset_done" if ok
                   else "password_reset_blocked", source=source,
                   detail="" if ok else "ha_api_limit")
        await self.async_save_state()
        return {"reset": ok, "limit": limit}

    async def async_request_username(self, identifier: str,
                                     source: str) -> str:
        account = self.access.find_account(identifier)
        if (account and account.email and account.email_verified
                and account.username and account.username_verified):
            await self.async_send_email(
                account.email, "Your Locked Groups username",
                f"Your username is: {account.username}")
            self.audit(account.user_id, "username_recovery_sent",
                       source=source)
            await self.async_save_state()
        return access_mod.GENERIC_RECOVERY

    async def async_mfa_reset(self, actor: str, is_admin: bool, *,
                              user_id: str, stage: str,
                              request_id: str = "",
                              source: str = "") -> dict:
        """stage: request | head_confirm | admin_approve.

        Two-person rule: the head confirmer and the admin approver
        must be different people, and neither may be the requester.
        One pending request per user; pending requests expire.
        """
        self.access.expire_mfa_requests()
        if stage == "request":
            if actor != user_id and not is_admin:
                raise Unauthorized
            existing = self.access.pending_mfa_for(user_id)
            if existing is not None:
                return {"request_id": existing.id,
                        "status": existing.status}
            pending = sum(1 for r in self.access.mfa_requests.values()
                          if r.status == "pending")
            if pending >= access_mod.MFA_PENDING_MAX:
                raise HomeAssistantError("too many pending MFA requests")
            req = access_mod.MfaResetRequest(
                id=__import__("uuid").uuid4().hex, user_id=user_id)
            for group in self.groups_for_user(user_id):
                req.body_id = group.body_id or group.tag_hex
                break
            self.access.mfa_requests[req.id] = req
            self.audit(actor, "mfa_reset_requested", target=user_id,
                       body_id=req.body_id, source=source)
            await self.async_save_state()
            return {"request_id": req.id, "status": req.status}
        req = self.access.mfa_requests.get(request_id)
        if req is None or req.status != "pending":
            raise HomeAssistantError("MFA request not pending")
        if actor == req.user_id:
            raise Unauthorized
        if stage == "head_confirm":
            role = self.role_in_body(req.body_id, actor)
            if not is_admin and role != "head":
                raise Unauthorized
            if req.head_confirmed_by and req.head_confirmed_by != actor:
                raise HomeAssistantError("already head-confirmed")
            if req.admin_approved_by == actor:
                raise Unauthorized
            req.head_confirmed_by = actor
            self.audit(actor, "mfa_reset_head_confirmed", target=req.user_id,
                       body_id=req.body_id, source=source)
        elif stage == "admin_approve":
            if not is_admin:
                raise Unauthorized
            if req.admin_approved_by and req.admin_approved_by != actor:
                raise HomeAssistantError("already admin-approved")
            if req.head_confirmed_by == actor:
                raise Unauthorized
            req.admin_approved_by = actor
            self.audit(actor, "mfa_reset_admin_approved", target=req.user_id,
                       body_id=req.body_id, source=source)
        else:
            raise HomeAssistantError("unknown stage")
        result: dict[str, Any] = {"request_id": req.id, "status": req.status,
                                  "ready": req.ready}
        if req.ready:
            ok, limit = await self.async_ha_disable_mfa(req.user_id)
            req.status = "done" if ok else "pending"
            result.update({"status": req.status, "mfa_disabled": ok,
                           "limit": limit})
            self.audit(actor, "mfa_reset_done" if ok else "mfa_reset_blocked",
                       target=req.user_id, body_id=req.body_id, source=source)
        await self.async_save_state()
        return result

    async def async_reset_worker_password(self, actor: str, is_admin: bool,
                                          group: Group, member_id: int,
                                          source: str = "") -> dict:
        """Head (or admin) starts a worker password reset.  The one-time
        token is emailed to the worker's contact on file; it is never
        shown to the head, and MFA is untouched."""
        self._require(actor, is_admin, "reset_worker_password", group)
        member = group.members.get(member_id)
        if member is None or member.revoked:
            raise HomeAssistantError("unknown member_id")
        if member.role != "worker" and not is_admin:
            raise Unauthorized
        account = (self.access.accounts.get(member.user_id)
                   if member.user_id else None)
        if account is None or not account.email \
                or not account.email_verified:
            return {"reset_email_sent": False,
                    "limit": "no verified email on file for this member; "
                             "an admin must reset it in Settings > People"}
        token = self.access.issue_reset_token(account.user_id)
        link = (f"{self.public_base_url}/api/{DOMAIN}/setup"
                if self.public_base_url else "the setup page")
        emailed = await self.async_send_email(
            account.email, "Locked Groups password reset",
            f"Use this one-time token at {link} within one hour to set "
            f"a new password: {token}. If you did not ask, ignore this "
            f"email.")
        self.audit(actor, "worker_password_reset_requested",
                   target=str(member_id),
                   body_id=group.body_id or group.tag_hex, source=source,
                   detail="emailed" if emailed else "email_failed")
        await self.async_save_state()
        return {"reset_email_sent": emailed,
                "limit": "" if emailed else
                         "email not sent: no notify service configured"}

    # -- public private chat ---------------------------------------------------

    async def async_private_request(self, actor: str, lookup: str,
                                    source: str = "") -> dict:
        # Limit first, generic answer either way: never confirm the
        # account exists, including through a rate-limit error.
        if not self.limiter.allow(f"privreq:{actor}", 10, 3600):
            raise HomeAssistantError("too many private chat requests")
        account = self.access.find_account(lookup)
        generic = {"status": "request_sent_if_account_exists"}
        if account is None:
            return generic
        req = self.access.add_private_request(actor, account.user_id)
        if req is not None:
            self.audit(actor, "private_chat_requested",
                       target=account.user_id, source=source)
            await self.async_save_state()
        return generic

    async def async_private_respond(self, actor: str, request_id: str,
                                    accept: bool, source: str = "") -> dict:
        self.access.expire_private_requests()
        req = self.access.private_requests.get(request_id)
        if req is None or req.to_user_id != actor or req.status != "pending":
            raise HomeAssistantError("request not pending for you")
        if not accept:
            req.status = "declined"
            self.audit(actor, "private_chat_declined",
                       target=req.from_user_id, source=source)
            await self.async_save_state()
            return {"status": "declined"}
        req.status = "accepted"
        group = create_group("Private chat", kind="private")
        while group.tag in self.groups:
            group = create_group("Private chat", kind="private")
        self.groups[group.tag] = group
        names = {}
        for uid in (req.from_user_id, req.to_user_id):
            account = self.access.accounts.get(uid)
            names[uid] = (account.display_name or account.username
                          if account else "Member")
        mine = group.add_member(names[req.to_user_id], user_id=req.to_user_id)
        group.add_member(names[req.from_user_id], user_id=req.from_user_id)
        req.group_tag = group.tag_hex
        bundle = group.claim_bundle(mine, actor)
        self.audit(actor, "private_chat_accepted", target=req.from_user_id,
                   body_id=group.body_id, source=source)
        self.audit(actor, "provisioning_shown",
                   target=str(mine.member_id), body_id=group.body_id,
                   source=source)
        # Save AFTER the claim so shown-once survives a restart.
        await self.async_save_state()
        return {"status": "accepted", "group_tag": group.tag_hex,
                "provisioning_bundle": bundle}

    async def async_private_claim_bundle(self, actor: str,
                                         group_tag: str) -> dict:
        group = self.group_by_tag_hex(group_tag)
        member = self.member_for_user(group, actor)
        if member is None:
            raise Unauthorized
        bundle = group.claim_bundle(member, actor)
        if bundle is None:
            raise HomeAssistantError(
                "bundle already shown; a head or admin must reissue it")
        self.audit(actor, "provisioning_claimed", target=group_tag,
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        return bundle

    async def async_block_user(self, actor: str, lookup: str,
                               source: str = "") -> dict:
        if not self.limiter.allow(f"block:{actor}", 20, 3600):
            raise HomeAssistantError("too many block actions; wait")
        account = self.access.find_account(lookup)
        if account is not None and account.user_id != actor:
            self.access.block(actor, account.user_id)
            # Blocking also ends any private chat between the pair:
            # revoke both members and rotate, same as end_private.
            for group in list(self.groups.values()):
                if group.kind != "private" or group.ended:
                    continue
                users = {m.user_id for m in group.members.values()
                         if not m.revoked}
                if users == {actor, account.user_id}:
                    for member in group.members.values():
                        member.revoked = True
                    group.ended = True
                    await self.async_rotate_group(group)
            self.audit(actor, "user_blocked", target=account.user_id,
                       source=source)
            await self.async_save_state()
        return {"status": "blocked_if_account_exists"}

    async def async_end_private(self, actor: str, is_admin: bool,
                                group_tag: str) -> dict:
        group = self.group_by_tag_hex(group_tag)
        if group.kind != "private":
            raise HomeAssistantError("not a private chat")
        if not is_admin and self.member_for_user(group, actor) is None:
            raise Unauthorized
        for member in group.members.values():
            member.revoked = True
        group.ended = True
        for req in self.access.private_requests.values():
            if req.group_tag == group_tag and req.status == "accepted":
                req.status = "ended"
        await self.async_save_state()
        await self.async_rotate_group(group)
        self.audit(actor, "private_chat_ended", target=group_tag,
                   body_id=group.body_id or group.tag_hex)
        await self.async_save_state()
        return {"ended": True}

    # -- views for page / app ---------------------------------------------------

    def me_payload(self, user_id: str | None, is_admin: bool) -> dict:
        groups = []
        if is_admin:
            visible = list(self.groups.values())
        else:
            # Members see their chats; heads/deputies also see every
            # room in their body so they can run it, member or not.
            managed = self.bodies_with_role(user_id, ("head", "deputy"))
            visible = [g for g in self.groups.values()
                       if self.member_for_user(g, user_id) is not None
                       or (g.body_id or g.tag_hex) in managed]
        for group in visible:
            member = self.member_for_user(group, user_id)
            body_role = self.role_in_body(
                group.body_id or group.tag_hex, user_id)
            groups.append({
                "group_tag": group.tag_hex, "name": group.name,
                "body_id": group.body_id or group.tag_hex,
                "body_name": group.body_name or group.name,
                "kind": group.kind, "epoch": group.epoch,
                "ended": group.ended,
                "my_role": "admin" if is_admin else
                           (body_role or (member.role if member else None)),
                "member_id": member.member_id if member else None,
                "members": group.public_dict()["members"]
                           if (is_admin or body_role
                               in ("head", "deputy")) else [],
            })
        account = self.access.accounts.get(user_id or "")
        return {"is_admin": is_admin, "groups": groups,
                "account": account.to_dict() if account else None}

    def diagnostics(self) -> dict:
        """Counts and health only.  No message content, no group names
        beyond what an admin already sees in listings."""
        bodies = {(g.body_id or g.tag_hex) for g in self.groups.values()
                  if g.kind == "group"}
        return {
            "groups": sum(1 for g in self.groups.values()
                          if g.kind == "group" and not g.ended),
            "bodies": len(bodies),
            "private_chats": sum(1 for g in self.groups.values()
                                 if g.kind == "private" and not g.ended),
            "members": sum(1 for g in self.groups.values()
                           for m in g.members.values() if not m.revoked),
            "heads": sum(1 for g in self.groups.values()
                         for m in g.members.values()
                         if m.role == "head" and not m.revoked),
            "epochs": {g.tag_hex: g.epoch for g in self.groups.values()},
            "pending_applications": sum(
                1 for a in self.access.applications.values()
                if a.status == "pending"),
            "pending_private_requests": sum(
                1 for r in self.access.private_requests.values()
                if r.status == "pending"),
            "presence_fresh": self.presence.fresh_count(),
            "always_relay": self.always_relay,
            "counters": dict(self.counters),
            "audit_entries": len(self.access.audit.entries),
        }


    # -- presence ----------------------------------------------------------

    async def async_check_in(self, actor: str, source: str = "") -> dict:
        """Record "I'm here" for the logged-in user.  Nothing else.

        No location, no content, no audit entry (that would flood
        the bounded audit log), and the reply carries only the
        timing numbers — never anyone else's presence.
        """
        if not actor:
            raise Unauthorized
        if not self.limiter.allow(f"check-in:{actor}", 120, 3600):
            raise HomeAssistantError("too many check-ins; wait")
        self.presence.check_in(actor)
        self.counters["check_ins"] += 1
        return {"checked_in": True,
                "interval_seconds": PRESENCE_CHECK_IN_SECONDS,
                "fresh_seconds": PRESENCE_FRESH_SECONDS}

    def relay_needed(self, group: Group,
                     sender_member_id: int = 0) -> bool:
        """Locked chat goes back over the mesh only if a member
        other than the sender has not checked in fresh.  Chat only:
        key rotation / provisioning / public / emergency never ask
        this — they always send."""
        return self.presence.relay_needed(
            [(m.member_id, m.user_id, m.revoked)
             for m in group.members.values()],
            sender_member_id=sender_member_id,
            always_relay=self.always_relay)

    # -- sending -----------------------------------------------------------

    async def _async_send_mesh_text(self, text: str, channel: int) -> None:
        data: dict[str, Any] = {"text": text, "channel": str(channel), "ack": False}
        if self.gateway_node_id is not None:
            data["from"] = str(self.gateway_node_id)
        await self.hass.services.async_call(
            *UPSTREAM_SEND_SERVICE, data, blocking=True
        )

    async def async_send_group_text(
        self, group: Group, text: str, sender_member_id: int = 0,
        store_history: bool = True,
    ) -> bool:
        """Store locked chat; relay it over the mesh only if needed.

        Returns True if it went out over the mesh.  When every
        other member is fresh checked in they read it off HA, so
        the second mesh crossing is skipped.  History is stored
        either way (unless the caller already stored the uplink).
        """
        relayed = False
        if self.relay_needed(group, sender_member_id):
            envelope = protocol.seal_downlink(
                group_key=group.group_key, group_tag=group.tag,
                epoch=group.epoch,
                counter=group.next_downlink_counter(),
                sender_member_id=sender_member_id,
                timestamp=int(time.time()), text=text,
            )
            await self.async_save_state()
            await self._async_send_mesh_text(
                envelope, self.transport_channel)
            self.counters["relay_sent"] += 1
            relayed = True
        else:
            self.counters["relay_skipped_presence"] += 1
        if store_history:
            await self._async_store_group_record(
                group, sender_member_id=sender_member_id, text=text,
                direction="out",
            )
        return relayed

    async def async_send_plain(self, channel_kind: str, text: str) -> None:
        channel = (
            self.emergency_channel if channel_kind == "emergency"
            else self.public_channel
        )
        # Emergency warnings carry a plain prefix so the app and this
        # integration can sort them into the emergency block even when
        # public and emergency share one channel slot.
        wire_text = text
        if channel_kind == "emergency" and not text.upper().startswith(
            EMERGENCY_PREFIX
        ):
            wire_text = EMERGENCY_PREFIX + text
        if len(wire_text.encode("utf-8")) > protocol.MAX_TEXT_BYTES:
            raise HomeAssistantError("message over 200 bytes")
        await self._async_send_mesh_text(wire_text, channel)
        await self._async_append_history(channel_kind, {
            "ts": int(time.time()), "from_node": self.gateway_node_id,
            "text": text, "direction": "out", "verified": True,
        })

    async def async_rotate_group(self, group: Group) -> int:
        envelopes = group.rotate_key()
        await self.async_save_state()
        for envelope in envelopes:
            await self._async_send_mesh_text(envelope, self.transport_channel)
        return len(envelopes)

    # -- receiving ---------------------------------------------------------

    async def _async_store_group_record(
        self, group: Group, *, sender_member_id: int, text: str, direction: str,
        from_node: int | None = None, packet_id: int | None = None,
    ) -> None:
        record = {
            "ts": int(time.time()),
            "sender_member_id": sender_member_id,
            "text": text,
            "direction": direction,
            "from_node": from_node,
            "packet_id": packet_id,
        }
        sealed = protocol.seal_history_record(
            group_key=group.group_key, group_tag=group.tag, epoch=group.epoch,
            plaintext=json.dumps(record).encode("utf-8"),
        )
        await self._async_append_history(
            group.tag_hex, {"epoch": group.epoch, "sealed": sealed}
        )

    def history(self, key: str) -> list[dict[str, Any]]:
        """Decoded history for one group tag, or 'public' / 'emergency'."""
        records = self._history.get(key, [])
        if key in ("public", "emergency"):
            return list(records)
        group = self.group_by_tag_hex(key)
        decoded = []
        for record in records:
            epoch = int(record.get("epoch", group.epoch))
            if epoch == group.epoch:
                key_bytes = group.group_key
            elif epoch == group.previous_epoch and group.previous_group_key:
                key_bytes = group.previous_group_key
            else:
                continue  # sealed under a key rotated away twice; unreadable
            try:
                plain = protocol.open_history_record(
                    group_key=key_bytes, group_tag=group.tag, epoch=epoch,
                    sealed=record["sealed"],
                )
            except protocol.ProtocolError:
                continue
            decoded.append(json.loads(plain.decode("utf-8")))
        return decoded

    async def async_handle_upstream_event(self, event: Event) -> None:
        data = event.data.get("data") or {}
        message = data.get("message")
        if not isinstance(message, str):
            return
        to = data.get("to") or {}
        channel = to.get("channel")
        from_node = data.get("from")
        gateway = data.get("gateway")
        if self.gateway_node_id is not None and gateway != self.gateway_node_id:
            return
        packet_id = event.data.get("message_id")
        if isinstance(from_node, int) and isinstance(packet_id, int):
            dedupe_key = (from_node, packet_id)
            if dedupe_key in self._seen_packet_ids:
                return
            self._seen_packet_ids.add(dedupe_key)
            if len(self._seen_packet_ids) > 4096:
                self._seen_packet_ids = set(list(self._seen_packet_ids)[-2048:])

        # A locked envelope is authenticated by its own keys, not by the
        # channel it arrived on, so one sent on the wrong channel by
        # mistake is still picked up and sorted into its group.
        try:
            envelope = protocol.parse(message)
        except protocol.ProtocolError:
            envelope = None
        if envelope is not None:
            await self._async_handle_transport(message, from_node, packet_id)
            return
        if channel == self.transport_channel:
            return  # plain text on the private channel: never filed public
        if channel in (
            self.public_channel, self.emergency_channel
        ) or channel in self.fallback_channels:
            # Public and emergency are both public and may share one
            # slot; the EMERGENCY: prefix sorts them into blocks.  On
            # separate slots the slot decides.  Fallback slots are spare
            # gateway channels (default LongFast first) for a member of
            # the public on the wrong channel by mistake: their message
            # is filed the same way and rebroadcast onto the real public
            # channel so the rest of the network sees it.  Either way an
            # emergency message is verified only from an authorized
            # node, because anyone on a public channel can type the
            # prefix.
            kind, text = classify_plain(message)
            if (
                channel in (self.public_channel, self.emergency_channel)
                and self.public_channel != self.emergency_channel
            ):
                kind = (
                    "emergency" if channel == self.emergency_channel else "public"
                )
            record = {
                "ts": int(time.time()), "from_node": from_node, "text": text,
                "direction": "in", "packet_id": packet_id,
                "source_channel": channel,
            }
            if kind == "emergency":
                # Node numbers alone can be spoofed on the mesh; a
                # verified warning must also carry a valid packet
                # signature from that node.
                record["verified"] = (
                    from_node in self.authorized_emergency_nodes
                    and data.get("xeddsa_signed") is True
                )
            await self._async_append_history(kind, record)
            self._fire_message_event(kind, None, None, packet_id)
            if channel in self.fallback_channels:
                await self._async_rebroadcast_fallback(
                    kind, text, data, bool(record.get("verified")))

    async def _async_rebroadcast_fallback(
        self, kind: str, text: str, data: dict[str, Any],
        verified: bool = False,
    ) -> None:
        """Put a fallback-channel message onto the real public channel.

        An unverified emergency-labelled message is rebroadcast only
        as an unverified claim on the public channel, never as a
        trusted EMERGENCY: warning (see models.fallback_rebroadcast).
        """
        now = time.monotonic()
        last = self._fallback_rebroadcast_at.get(data.get("from"), 0.0)
        if now - last < 10.0:
            return  # one rebroadcast per node per 10s; no amplification
        self._fallback_rebroadcast_at[data.get("from")] = now
        if verified and isinstance(data.get("from"), int):
            # Bind a verified warning to the authorized node number
            # that was actually checked, never to the claimed name
            # in the event data (names are spoofable).
            name = f"authorized node {data['from']}"
        else:
            name = str(
                data.get("from_long_name") or data.get("from_short_name")
                or data.get("from_id") or "public"
            )
        channel_kind, wire = fallback_rebroadcast(kind, text, name, verified)
        while len(wire.encode("utf-8")) > protocol.MAX_TEXT_BYTES:
            wire = wire[:-1]
        channel = (
            self.emergency_channel if channel_kind == "emergency"
            else self.public_channel
        )
        self.counters["fallback_rebroadcasts"] += 1
        await self._async_send_mesh_text(wire, channel)

    async def _async_handle_transport(
        self, message: str, from_node: Any, packet_id: Any
    ) -> None:
        try:
            envelope = protocol.parse(message)
        except protocol.ProtocolError:
            _LOGGER.debug("Dropping malformed locked envelope")
            return
        if envelope is None:
            return  # plain text on the transport channel: not ours, ignore
        if envelope.kind is not protocol.EnvelopeKind.UPLINK:
            return  # downlinks and key updates are ours going out; never relay
        group = self.groups.get(envelope.group_tag)
        if group is None:
            self.counters["unknown_group"] += 1
            _LOGGER.debug("Locked message for unknown group tag; dropped")
            return
        member = group.members.get(envelope.member_id)
        if member is None or member.revoked:
            _LOGGER.warning(
                "Locked message from unknown/revoked member %s in group %s; dropped",
                envelope.member_id, group.tag_hex,
            )
            return
        if envelope.epoch != group.epoch:
            self.counters["stale_epoch"] += 1
            _LOGGER.warning(
                "Locked message at stale epoch %s (group at %s); dropped",
                envelope.epoch, group.epoch,
            )
            return
        try:
            text = protocol.open_uplink(
                envelope, group_key=group.group_key, member_secret=member.secret
            )
        except protocol.ProtocolError:
            self.counters["failed_envelopes"] += 1
            _LOGGER.warning(
                "Locked message failed authentication for member %s; dropped",
                envelope.member_id,
            )
            return
        if not member.check_and_record_counter(envelope.counter):
            self.counters["replay_drops"] += 1
            _LOGGER.debug("Replayed locked message counter; dropped")
            return
        self.counters["locked_accepted"] += 1
        await self.async_save_state()
        await self._async_store_group_record(
            group, sender_member_id=member.member_id, text=text,
            direction="in", from_node=from_node if isinstance(from_node, int) else None,
            packet_id=packet_id if isinstance(packet_id, int) else None,
        )
        self._fire_message_event("group", group.tag_hex, member.member_id, packet_id)
        # Relay back out locked to the group.  This downlink is the copy
        # group members read, with Home Assistant's verified sender id.
        # History already stored once as the incoming record above;
        # storing the relay too would show every mesh message twice.
        await self.async_send_group_text(
            group, text, sender_member_id=member.member_id,
            store_history=False)

    def _fire_message_event(
        self, kind: str, group_tag: str | None, member_id: int | None,
        packet_id: Any,
    ) -> None:
        self.hass.bus.async_fire(EVENT_MESSAGE, {
            "kind": kind,
            "group_tag": group_tag,
            "member_id": member_id,
            "packet_id": packet_id if isinstance(packet_id, int) else None,
        })


async def _async_require_admin(hass: HomeAssistant, call: ServiceCall) -> None:
    """Locked-group services are admin or system (automation) only."""
    user_id = call.context.user_id
    if user_id is None:
        return  # internal/automation call
    user = await hass.auth.async_get_user(user_id)
    if user is None or not user.is_admin:
        raise Unauthorized


def _register_services(hass: HomeAssistant, manager: LockedGroupsManager) -> None:
    async def create_group_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = await manager.async_create_group(call.data["name"])
        manager.audit(call.context.user_id or "system", "create_group",
                      target=group.tag_hex, body_id=group.body_id)
        await manager.async_save_state()
        return {"group_tag": group.tag_hex, "name": group.name, "epoch": group.epoch}

    async def add_member_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        member = await manager.async_add_member(
            group, call.data["name"], node_id=call.data.get("node_id"),
            user_id=call.data.get("user_id"),
            role=call.data.get("role", "worker"),
            email=call.data.get("email", ""),
            username=call.data.get("username", ""),
            actor=call.context.user_id or "system", is_admin=True)
        # The bundle contains secrets.  Shown once, to the admin who
        # asked, for handing to that member in person / by QR.
        bundle = group.claim_bundle(
            member, call.context.user_id or "system")
        manager.audit(call.context.user_id or "system", "add_member",
                      target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex)
        manager.audit(call.context.user_id or "system",
                      "provisioning_shown", target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex)
        # Save AFTER the claim so shown-once survives a restart.
        await manager.async_save_state()
        return bundle

    async def revoke_member_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        member = group.members.get(call.data["member_id"])
        if member is None:
            raise HomeAssistantError("unknown member_id")
        member.revoked = True
        manager.audit(call.context.user_id or "system", "revoke_member",
                      target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex)
        await manager.async_save_state()
        rotated = 0
        if call.data.get("rotate_key", True):
            rotated = await manager.async_rotate_group(group)
        return {"revoked": member.member_id, "epoch": group.epoch,
                "key_updates_sent": rotated}

    async def rotate_key_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        sent = await manager.async_rotate_group(group)
        manager.audit(call.context.user_id or "system", "rotate",
                      target=group.tag_hex,
                      body_id=group.body_id or group.tag_hex)
        await manager.async_save_state()
        return {"epoch": group.epoch, "key_updates_sent": sent}

    async def send_group_service(call: ServiceCall) -> None:
        await _async_require_admin(hass, call)
        group = manager.group_by_tag_hex(call.data["group_tag"])
        try:
            await manager.async_send_group_text(group, call.data["text"])
        except protocol.ProtocolError as err:
            raise HomeAssistantError(str(err)) from err

    async def send_plain_service(call: ServiceCall) -> None:
        await _async_require_admin(hass, call)
        await manager.async_send_plain(call.data["channel_kind"], call.data["text"])

    async def list_groups_service(call: ServiceCall) -> dict[str, Any]:
        await _async_require_admin(hass, call)
        return {"groups": [g.public_dict() for g in manager.groups.values()]}

    services = [
        ("create_group", create_group_service,
         vol.Schema({vol.Required("name"): cv.string}), SupportsResponse.ONLY),
        ("add_member", add_member_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("name"): cv.string,
             vol.Optional("node_id"): vol.Coerce(int),
             vol.Optional("user_id"): cv.string,
             vol.Optional("role", default="worker"):
                 vol.In(["head", "deputy", "worker"]),
             vol.Optional("email"): cv.string,
             vol.Optional("username"): cv.string,
         }), SupportsResponse.ONLY),
        ("revoke_member", revoke_member_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("member_id"): vol.Coerce(int),
             vol.Optional("rotate_key", default=True): cv.boolean,
         }), SupportsResponse.ONLY),
        ("rotate_group_key", rotate_key_service,
         vol.Schema({vol.Required("group_tag"): cv.string}), SupportsResponse.ONLY),
        ("send_group_message", send_group_service,
         vol.Schema({
             vol.Required("group_tag"): cv.string,
             vol.Required("text"): cv.string,
         }), SupportsResponse.NONE),
        ("send_plain_message", send_plain_service,
         vol.Schema({
             vol.Required("channel_kind"): vol.In(["public", "emergency"]),
             vol.Required("text"): cv.string,
         }), SupportsResponse.NONE),
        ("list_groups", list_groups_service, vol.Schema({}), SupportsResponse.ONLY),
    ]
    for name, handler, schema, supports in services:
        hass.services.async_register(
            DOMAIN, name, handler, schema=schema, supports_response=supports
        )


async def async_setup_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    manager = LockedGroupsManager(hass, entry)
    await manager.async_load()
    hass.data.setdefault(DOMAIN, {})[entry.entry_id] = manager

    async def _on_event(event: Event) -> None:
        await manager.async_handle_upstream_event(event)

    entry.async_on_unload(
        hass.bus.async_listen(UPSTREAM_TEXT_EVENT, _on_event)
    )
    _register_services(hass, manager)

    from .websocket_api import async_register_websocket_api

    async_register_websocket_api(hass, manager)
    from .http_views import async_register_http_views

    async_register_http_views(hass, manager)
    entry.async_on_unload(entry.add_update_listener(_async_reload_entry))
    return True


async def _async_reload_entry(hass: HomeAssistant, entry: ConfigEntry) -> None:
    await hass.config_entries.async_reload(entry.entry_id)


async def async_unload_entry(hass: HomeAssistant, entry: ConfigEntry) -> bool:
    hass.data.get(DOMAIN, {}).pop(entry.entry_id, None)
    for service in (
        "create_group", "add_member", "revoke_member", "rotate_group_key",
        "send_group_message", "send_plain_message", "list_groups",
    ):
        hass.services.async_remove(DOMAIN, service)
    return True
