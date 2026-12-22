"""One server-side action dispatcher for the local setup page.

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

    if action in ("public_disable", "public_enable",
                  "public_reset_login", "public_delete"):
        return await manager.async_public_admin_action(
            actor, is_admin, action, str(data.get("username", "")))
    if action == "admin_break_glass_join" and group is not None:
        return await manager.async_admin_break_glass_join(
            actor, is_admin, group, str(data.get("reason", "")),
            source=source)
    if action == "admin_break_glass_leave" and group is not None:
        return await manager.async_admin_break_glass_leave(
            actor, is_admin, group, source=source)
    if action == "me":
        return manager.me_payload(user_id, is_admin)
    if action == "create_body":
        # A head sets up their own body and
        # becomes its head; locked out from every other body.
        # Created but NOT live: pending until the top admin
        # approves it and chooses its channel.  Admin-created
        # is active immediately.
        room = await manager.async_create_body(
            actor, str(data.get("name", "")).strip() or "Body",
            str(data.get("member_name", "")), is_admin=is_admin,
            channel_slot=data.get("channel_slot"))
        return {"group_tag": room.tag_hex, "name": room.name,
                "body_id": room.body_id,
                "approval_status": room.approval_status,
                "status_text": (
                    "Waiting for admin approval"
                    if room.approval_status == "pending" else
                    f"Live on Channel "
                    f"{manager.effective_channel_slot(room)}"),
                "channel_slot": manager.effective_channel_slot(room)}
    if action == "approve_body":
        # Top admin only, channel chosen in the same step.
        return await manager.async_approve_body(
            actor, is_admin, str(data.get("body_id", "")),
            data.get("channel_slot"))
    if action == "reject_body":
        return await manager.async_reject_body(
            actor, is_admin, str(data.get("body_id", "")))
    if action == "suspend_body":
        return await manager.async_suspend_body(
            actor, is_admin, str(data.get("body_id", "")))
    if action == "set_transport_channels":
        return await manager.async_set_transport_channels(
            actor, is_admin, data.get("transport_channels"))
    if action == "set_web_setup":
        # Admin only (manager re-checks).  Turning the page off
        # refuses every web endpoint from then on, this one
        # included; turn it back on in the app over mesh, the
        # integration options, the HA service, or the switch.
        return await manager.async_set_web_setup(
            actor, is_admin, enabled=data.get("enabled"),
            remote=data.get("remote"), source=source)
    if action == "set_plain_channel_relay":
        return await manager.async_set_plain_channel_relay(
            actor, is_admin, data.get("enabled", True))
    if action == "set_body_channel":
        # Admin assigns body -> channel.  Heads cannot change
        # any channel, their own included.
        return await manager.async_set_body_channel(
            actor, is_admin, str(data.get("body_id", "")),
            data.get("channel_slot"))
    if action == "set_group_channel" and group is not None:
        return await manager.async_set_group_channel(
            actor, is_admin, group, data.get("channel_slot"))
    if action == "create_group":
        if not is_admin:
            raise Unauthorized
        room = await manager.async_create_group(
            str(data.get("name", "")).strip() or "Group",
            channel_slot=data.get("channel_slot"))
        manager.audit(actor, "create_group", target=room.tag_hex,
                      body_id=room.body_id, source=source)
        await manager.async_save_state()
        return {"group_tag": room.tag_hex, "name": room.name,
                "body_id": room.body_id}
    if action == "create_room" and group is not None:
        room = await manager.async_create_room(
            actor, is_admin, group, str(data.get("name", "")).strip() or "Room")
        return {"group_tag": room.tag_hex, "name": room.name,
                "body_id": room.body_id}
    if action == "rename" and group is not None:
        return await manager.async_rename_group(
            actor, is_admin, group, str(data.get("name", "")),
            source=source)
    if action == "delete_room" and group is not None:
        return await manager.async_delete_room(
            actor, is_admin, group, source=source)
    if action == "add_member" and group is not None:
        manager._require(actor, is_admin, "add_member", group)
        role = str(data.get("role", "worker"))
        if role != "worker":
            manager._require(actor, is_admin, "set_role", group)
        member = await manager.async_add_member(
            group, str(data.get("name", "")).strip() or "Member",
            node_id=data.get("node_id"),
            user_id=str(data.get("user_id", "")) or None, role=role,
            actor=actor, is_admin=is_admin)
        manager.audit(actor, "add_member", target=str(member.member_id),
                      body_id=group.body_id or group.tag_hex, source=source)
        if not manager.is_live(group):
            # Setup while pending is fine; bundles are not issued
            # until the admin approves the body and picks channel.
            await manager.async_save_state()
            return {"member_id": member.member_id,
                    "provisioning_bundle": None,
                    "limit": "waiting for admin approval: no bundle "
                             "until the body is live"}
        if is_admin or manager.role_in_body(
                group.body_id or group.tag_hex, actor) == "head":
            # Bundle shown once, to the head/admin who asked.  Claim
            # first, then save, so shown-once survives a restart.
            bundle = group.claim_bundle(
                member, actor,
                server_public_key=manager.signing_public_key,
                channel_slot=manager.effective_channel_slot(group))
            manager.audit(actor, "provisioning_shown",
                          target=str(member.member_id),
                          body_id=group.body_id or group.tag_hex,
                          source=source)
            await manager.async_save_state()
            return {"member_id": member.member_id,
                    "provisioning_bundle": bundle}
        await manager.async_save_state()
        # Deputy added the member but never sees another member's
        # bundle; a head/admin shows it to the member offline.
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
        sent = await manager.async_rotate_locked_group(
            actor, is_admin, group)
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
    if action == "create_private":
        return await manager.async_create_private(
            actor, is_admin, str(data.get("name", "")),
            list(data.get("members") or []),
            channel_slot=data.get("channel_slot"))
    if action == "end_private" and group is not None:
        return await manager.async_end_private(actor, is_admin, group.tag_hex)
    if action == "delete_body":
        # Admin deletes now; a head only requests it and the
        # admin must approve before anything is deleted.
        return await manager.async_delete_body(
            actor, is_admin, str(data.get("body_id", "")),
            source=source)
    if action == "approve_delete":
        return await manager.async_approve_delete(
            actor, is_admin, str(data.get("request_id", "")))
    if action == "reject_delete":
        return await manager.async_reject_delete(
            actor, is_admin, str(data.get("request_id", "")))
    if action == "cancel_delete_request":
        return await manager.async_cancel_delete_request(
            actor, is_admin, str(data.get("request_id", "")))
    if action == "restore_deleted":
        return await manager.async_restore_deleted(
            actor, is_admin, str(data.get("backup_id", "")))
    if action == "purge_deleted_backup":
        return await manager.async_purge_deleted_backup(
            actor, is_admin, str(data.get("backup_id", "")))
    if action == "issue_claim_code":
        # One-time admin/head claim code for the app over mesh.
        # Admin: any role.  Head: head/deputy for own body only.
        return await manager.async_issue_claim_code(
            actor, is_admin=is_admin,
            head_bodies=manager.bodies_with_role(actor, ("head",)),
            role=str(data.get("role", "")),
            body_id=str(data.get("body_id", "")), source=source)
    if action == "revoke_mesh_binding":
        return await manager.async_revoke_mesh_binding(
            actor, is_admin=is_admin,
            head_bodies=manager.bodies_with_role(actor, ("head",)),
            binding_id=str(data.get("binding_id", "")), source=source)
    if action == "revoke_claim_code":
        return await manager.async_revoke_claim_code(
            actor, is_admin=is_admin,
            head_bodies=manager.bodies_with_role(actor, ("head",)),
            code_id=str(data.get("code_id", "")), source=source)
    if action in ("relay_block", "relay_unblock",
                  "ha_command_admin", "retry_outbox"):
        return await manager.async_admin_feature_action(
            actor, is_admin, action, data)
    raise HomeAssistantError(f"unknown action {action!r}")
