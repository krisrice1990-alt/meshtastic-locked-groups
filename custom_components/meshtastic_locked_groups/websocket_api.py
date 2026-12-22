"""Websocket commands: the app's door into the integration.

The public app logs into Home Assistant with a username and password
before it can connect here.  A logged-in user may list, read, and send
to only the locked groups they are a member of; public and emergency
history are open to any logged-in user.  Listing every group stays
admin-only.  No login, no connection, no groups, no history.
"""

from __future__ import annotations

from typing import TYPE_CHECKING

import voluptuous as vol
from homeassistant.components import websocket_api
from homeassistant.core import HomeAssistant

from .const import DOMAIN
from .dispatch import async_dispatch

if TYPE_CHECKING:
    from . import LockedGroupsManager


def _manager(hass: HomeAssistant) -> LockedGroupsManager | None:
    managers = hass.data.get(DOMAIN, {})
    return next(iter(managers.values()), None)


def async_register_websocket_api(
    hass: HomeAssistant, manager: LockedGroupsManager
) -> None:
    @websocket_api.websocket_command({vol.Required("type"): f"{DOMAIN}/list_groups"})
    @websocket_api.require_admin
    @websocket_api.async_response
    async def list_groups(
        hass_: HomeAssistant,
        connection: websocket_api.ActiveConnection,
        msg: dict,
    ) -> None:
        current = _manager(hass_)
        groups = current.groups.values() if current else []
        connection.send_result(
            msg["id"], {"groups": [g.public_dict() for g in groups]}
        )

    @websocket_api.websocket_command({vol.Required("type"): f"{DOMAIN}/my_groups"})
    @websocket_api.async_response
    async def my_groups(
        hass_: HomeAssistant,
        connection: websocket_api.ActiveConnection,
        msg: dict,
    ) -> None:
        current = _manager(hass_)
        if current is None:
            connection.send_error(msg["id"], "not_loaded", "integration not loaded")
            return
        user_id = connection.user.id if connection.user else None
        result = []
        for group in current.groups_for_user(user_id):
            member = current.member_for_user(group, user_id)
            result.append({
                "group_tag": group.tag_hex,
                "name": group.name,
                "body_id": group.body_id or group.tag_hex,
                "body_name": group.body_name or group.name,
                "kind": group.kind,
                "epoch": group.epoch,
                "member_id": member.member_id if member else None,
                "my_role": member.role if member else None,
            })
        connection.send_result(msg["id"], {"groups": result})

    @websocket_api.websocket_command({
        vol.Required("type"): f"{DOMAIN}/history",
        vol.Required("key"): str,
    })
    @websocket_api.async_response
    async def history(
        hass_: HomeAssistant,
        connection: websocket_api.ActiveConnection,
        msg: dict,
    ) -> None:
        current = _manager(hass_)
        if current is None:
            connection.send_error(msg["id"], "not_loaded", "integration not loaded")
            return
        key = msg["key"]
        user = connection.user
        if key not in ("public", "emergency") and not (user and user.is_admin):
            try:
                group = current.group_by_tag_hex(key)
            except Exception:
                connection.send_error(msg["id"], "unknown_history", "unknown group")
                return
            if current.member_for_user(group, user.id if user else None) is None:
                connection.send_error(
                    msg["id"], "unauthorized", "not a member of this group"
                )
                return
        try:
            records = current.history(key)
        except Exception as err:  # unknown group tag etc.
            connection.send_error(msg["id"], "unknown_history", str(err))
            return
        connection.send_result(msg["id"], {"records": records})

    @websocket_api.websocket_command({
        vol.Required("type"): f"{DOMAIN}/send_group_message",
        vol.Required("group_tag"): str,
        vol.Required("text"): str,
    })
    @websocket_api.async_response
    async def send_group_message(
        hass_: HomeAssistant,
        connection: websocket_api.ActiveConnection,
        msg: dict,
    ) -> None:
        current = _manager(hass_)
        if current is None:
            connection.send_error(msg["id"], "not_loaded", "integration not loaded")
            return
        user = connection.user
        try:
            group = current.group_by_tag_hex(msg["group_tag"])
        except Exception:
            connection.send_error(msg["id"], "unknown_group", "unknown group")
            return
        member = current.member_for_user(group, user.id if user else None)
        if member is None and not (user and user.is_admin):
            connection.send_error(
                msg["id"], "unauthorized", "not a member of this group"
            )
            return
        text = msg["text"].strip()
        if not text:
            connection.send_error(msg["id"], "empty", "message is empty")
            return
        try:
            await current.async_send_group_text(
                group, text,
                sender_member_id=member.member_id if member else 0,
            )
        except Exception as err:
            connection.send_error(msg["id"], "send_failed", str(err))
            return
        connection.send_result(msg["id"], {"sent": True})

    @websocket_api.websocket_command({
        vol.Required("type"): f"{DOMAIN}/action",
        vol.Required("action"): str,
        vol.Optional("data"): dict,
    })
    @websocket_api.async_response
    async def action(
        hass_: HomeAssistant,
        connection: websocket_api.ActiveConnection,
        msg: dict,
    ) -> None:
        """Roles/applications/recovery/private-chat/audit actions.

        Same dispatcher as the setup page; role checks server-side.
        """
        current = _manager(hass_)
        if current is None:
            connection.send_error(msg["id"], "not_loaded", "integration not loaded")
            return
        user = connection.user
        try:
            result = await async_dispatch(
                current, user.id if user else None,
                bool(user and user.is_admin), msg["action"],
                msg.get("data") or {}, source="websocket")
        except Exception as err:
            connection.send_error(msg["id"], "action_failed", str(err))
            return
        connection.send_result(msg["id"], result)

    websocket_api.async_register_command(hass, action)
    websocket_api.async_register_command(hass, list_groups)
    websocket_api.async_register_command(hass, my_groups)
    websocket_api.async_register_command(hass, history)
    websocket_api.async_register_command(hass, send_group_message)
