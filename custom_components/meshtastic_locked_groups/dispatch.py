"""One server-side action dispatcher for the setup page and websocket.

Every action re-checks the caller's role here / in the manager.  The
page and app hold no authority of their own.
"""

from __future__ import annotations

from typing import TYPE_CHECKING, Any

from homeassistant.exceptions import HomeAssistantError, Unauthorized


if TYPE_CHECKING:
    from . import LockedGroupsManager


async def async_dispatch(manager: "LockedGroupsManager", user_id: str | None,
                         is_admin: bool, action: str, data: dict,
                         source: str = "") -> dict[str, Any]:
    actor = user_id or ""
    if not actor and not is_admin:
        raise Unauthorized
    group = None
    if data.get("group_tag"):
        group = manager.group_by_tag_hex(str(data["group_tag"]))

    if action == "check_in":
        # Presence only: "I'm here", no location/content.  Needs a
        # real logged-in user; an admin flag alone is not a person.
        return await manager.async_check_in(actor, source)
    if action == "me":
        return manager.me_payload(user_id, is_admin)
    if action == "set_my_contact":
        # Username must match the HA login; email stays pending until
        # the emailed token is entered (see manager.async_set_my_contact).
        return await manager.async_set_my_contact(actor, data, source)
    if action == "verify_email":
        return await manager.async_verify_email(
            actor, str(data.get("token", "")), source)
    if action == "create_group":
        if not is_admin:
            raise Unauthorized
        room = await manager.async_create_group(
            str(data.get("name", "")).strip() or "Group")
        manager.audit(actor, "create_group", target=room.tag_hex,
                      body_id=room.body_id, source=source)
        await manager.async_save_state()
        return {"group_tag": room.tag_hex, "name": room.name,
                "body_id": room.body_id}
    if action == "reset_worker_password" and group is not None:
        return await manager.async_reset_worker_password(
            actor, is_admin, group, int(data["member_id"]), source)
    if action == "create_room" and group is not None:
        room = await manager.async_create_room(
            actor, is_admin, group, str(data.get("name", "")).strip() or "Room")
        return {"group_tag": room.tag_hex, "name": room.name,
                "body_id": room.body_id}
    if action == "rename" and group is not None:
        manager._require(actor, is_admin, "rename", group)
        group.name = str(data.get("name", "")).strip()[:120] or group.name
        manager.audit(actor, "rename", target=group.tag_hex,
                      body_id=group.body_id or group.tag_hex, source=source)
        await manager.async_save_state()
        return {"name": group.name}
    if action == "delete_room" and group is not None:
        manager._require(actor, is_admin, "delete_room", group)
        for member in group.members.values():
            member.revoked = True
        group.ended = True
        await manager.async_save_state()
        await manager.async_rotate_group(group)
        manager.audit(actor, "delete_room", target=group.tag_hex,
                      body_id=group.body_id or group.tag_hex, source=source)
        await manager.async_save_state()
        return {"ended": True}
    if action == "add_member" and group is not None:
        manager._require(actor, is_admin, "add_member", group)
        role = str(data.get("role", "worker"))
        if role != "worker":
            manager._require(actor, is_admin, "set_role", group)
        member = await manager.async_add_member(
            group, str(data.get("name", "")).strip() or "Member",
            node_id=data.get("node_id"),
            user_id=str(data.get("user_id", "")) or None, role=role,
            email=str(data.get("email", "")),
            username=str(data.get("username", "")),
            actor=actor, is_admin=is_admin)
        manager.audit(actor, "add_member", target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex, source=source)
        if is_admin or manager.role_in_body(
                group.body_id or group.tag_hex, actor) == "head":
            # Bundle shown once, to the head/admin who asked.  Claim
            # first, then save, so shown-once survives a restart.
            bundle = group.claim_bundle(member, actor)
            manager.audit(actor, "provisioning_shown",
                          target=str(member.member_id),
                          body_id=group.body_id or group.tag_hex,
                          source=source)
            await manager.async_save_state()
            return {"member_id": member.member_id,
                    "provisioning_bundle": bundle}
        await manager.async_save_state()
        # Deputy added the member but never sees another member's
        # bundle; the member claims their own, or a head/admin shows it.
        return {"member_id": member.member_id,
                "provisioning_bundle": None,
                "limit": "bundle not shown to deputy; member claims "
                         "their own or a head/admin provisions it"}
    if action == "remove_member" and group is not None:
        return await manager.async_remove_member(
            actor, is_admin, group, int(data["member_id"]))
    if action == "set_role" and group is not None:
        return await manager.async_set_role(
            actor, is_admin, group, int(data["member_id"]),
            str(data.get("role", "worker")))
    if action == "rotate" and group is not None:
        manager._require(actor, is_admin, "rotate", group)
        sent = await manager.async_rotate_group(group)
        manager.audit(actor, "rotate", target=group.tag_hex,
                      body_id=group.body_id or group.tag_hex, source=source)
        await manager.async_save_state()
        return {"epoch": group.epoch, "key_updates_sent": sent}
    if action == "provision" and group is not None:
        # Shown-once; deputy/member own bundle only; reissue is
        # head/admin only and audited (manager enforces all of it).
        return await manager.async_provision_bundle(
            actor, is_admin, group, int(data["member_id"]),
            reissue=bool(data.get("reissue")), source=source)
    if action == "applications":
        if not is_admin:
            raise Unauthorized
        manager.access.expire_applications()
        return {"applications": [a.public_dict() for a in
                                 manager.access.applications.values()
                                 if a.status == "pending"]}
    if action == "decide_application":
        return await manager.async_decide_application(
            actor, is_admin, str(data.get("application_id", "")),
            bool(data.get("approve")), source,
            head_user_id=str(data.get("head_user_id", "")))
    if action == "diagnostics":
        if not is_admin:
            raise Unauthorized
        return manager.diagnostics()
    if action == "audit":
        if is_admin:
            return {"entries": manager.access.audit.entries[-500:]}
        body_id = str(data.get("body_id", ""))
        if body_id:
            if manager.role_in_body(body_id, actor) not in ("head", "deputy"):
                raise Unauthorized
            return {"entries": manager.access.audit.for_body(body_id)[-500:]}
        bodies = manager.bodies_with_role(actor, ("head", "deputy"))
        if not bodies:
            raise Unauthorized
        return {"entries": manager.access.audit.for_bodies(bodies)[-500:]}
    if action == "mfa_requests":
        return {"requests": manager.access.mfa_requests_for(
            actor, is_admin, manager.bodies_with_role(actor, ("head",)))}
    if action == "mfa_reset":
        return await manager.async_mfa_reset(
            actor, is_admin, user_id=str(data.get("user_id", actor)),
            stage=str(data.get("stage", "request")),
            request_id=str(data.get("request_id", "")), source=source)
    if action == "private_request":
        return await manager.async_private_request(
            actor, str(data.get("lookup", "")), source)
    if action == "private_requests":
        return {"requests": manager.access.private_requests_for(actor)}
    if action == "private_respond":
        return await manager.async_private_respond(
            actor, str(data.get("request_id", "")),
            bool(data.get("accept")), source)
    if action == "private_claim" and group is not None:
        return {"provisioning_bundle":
                await manager.async_private_claim_bundle(actor, group.tag_hex)}
    if action == "block":
        return await manager.async_block_user(
            actor, str(data.get("lookup", "")), source)
    if action == "end_private" and group is not None:
        return await manager.async_end_private(actor, is_admin, group.tag_hex)
    raise HomeAssistantError(f"unknown action {action!r}")
