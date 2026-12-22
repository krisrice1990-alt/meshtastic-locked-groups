"""Config flow: pick the gateway and its channel slots.

Locked groups are assigned per body to a private transport slot:
several groups share one slot, another set
uses another.  Allowed transport slots are listed here; default
is slot 1 only until the admin adds more.

Public chat and emergency warnings are both public, so they share one
channel slot by default and are sorted into separate blocks by the
EMERGENCY: prefix.  Locked bodies/groups are assigned by the admin
to private transport slots (several share one, another set uses
another); groups are not limited by the radio's eight slots.
Plain text from any Meshtastic app is filed by channel and relayed
back on the same slot (slot 7 = eighth channel); public is filed
public and not relayed back.
"""

from __future__ import annotations

from typing import Any

import voluptuous as vol
from homeassistant import config_entries
from homeassistant.core import callback
from homeassistant.data_entry_flow import FlowResult
from homeassistant.helpers import selector

from .const import (
    CONF_AUTHORIZED_EMERGENCY_NODES,
    CONF_EMERGENCY_CHANNEL,
    CONF_FALLBACK_CHANNELS,
    CONF_GATEWAY_NODE_ID,
    CONF_HISTORY_SIZE,
    CONF_PLAIN_CHANNEL_RELAY,
    CONF_PUBLIC_CHANNEL,
    CONF_TRANSPORT_CHANNEL,
    CONF_TRANSPORT_CHANNELS,
    CONF_WEB_REMOTE_ACCESS,
    CONF_WEB_SETUP_ENABLED,
    DEFAULT_EMERGENCY_CHANNEL,
    DEFAULT_FALLBACK_CHANNELS,
    DEFAULT_HISTORY_SIZE,
    DEFAULT_PLAIN_CHANNEL_RELAY,
    DEFAULT_PUBLIC_CHANNEL,
    DEFAULT_TRANSPORT_CHANNEL,
    DEFAULT_TRANSPORT_CHANNELS,
    DEFAULT_WEB_REMOTE_ACCESS,
    DEFAULT_WEB_SETUP_ENABLED,
    DOMAIN,
)
from .backup import (
    async_clear_snapshots,
    async_load_snapshots,
    snapshot_key,
)
from .models import parse_channel_slots

_CHANNEL = selector.NumberSelector(
    selector.NumberSelectorConfig(min=0, max=7, step=1, mode="box")
)


def _schema(defaults: dict[str, Any]) -> vol.Schema:
    return vol.Schema({
        vol.Optional(
            CONF_GATEWAY_NODE_ID,
            description={"suggested_value": defaults.get(CONF_GATEWAY_NODE_ID)},
        ): selector.NumberSelector(
            selector.NumberSelectorConfig(min=0, mode="box")
        ),
        vol.Required(
            CONF_PUBLIC_CHANNEL,
            default=defaults.get(CONF_PUBLIC_CHANNEL, DEFAULT_PUBLIC_CHANNEL),
        ): _CHANNEL,
        vol.Required(
            CONF_EMERGENCY_CHANNEL,
            default=defaults.get(CONF_EMERGENCY_CHANNEL, DEFAULT_EMERGENCY_CHANNEL),
        ): _CHANNEL,
        vol.Required(
            CONF_TRANSPORT_CHANNEL,
            default=defaults.get(CONF_TRANSPORT_CHANNEL, DEFAULT_TRANSPORT_CHANNEL),
        ): _CHANNEL,
        vol.Optional(
            CONF_TRANSPORT_CHANNELS,
            description={
                "suggested_value": ", ".join(
                    str(n) for n in defaults.get(
                        CONF_TRANSPORT_CHANNELS,
                        DEFAULT_TRANSPORT_CHANNELS))
            },
        ): selector.TextSelector(),
        vol.Optional(
            CONF_FALLBACK_CHANNELS,
            description={
                "suggested_value": ", ".join(
                    str(n)
                    for n in defaults.get(
                        CONF_FALLBACK_CHANNELS, DEFAULT_FALLBACK_CHANNELS
                    )
                )
            },
        ): selector.TextSelector(),
        vol.Optional(
            CONF_AUTHORIZED_EMERGENCY_NODES,
            description={
                "suggested_value": ", ".join(
                    str(n) for n in defaults.get(CONF_AUTHORIZED_EMERGENCY_NODES, [])
                )
            },
        ): selector.TextSelector(),
        vol.Required(
            CONF_PLAIN_CHANNEL_RELAY,
            default=defaults.get(CONF_PLAIN_CHANNEL_RELAY,
                                 DEFAULT_PLAIN_CHANNEL_RELAY),
        ): selector.BooleanSelector(),
        vol.Required(
            CONF_WEB_SETUP_ENABLED,
            default=defaults.get(CONF_WEB_SETUP_ENABLED,
                                 DEFAULT_WEB_SETUP_ENABLED),
        ): selector.BooleanSelector(),
        vol.Required(
            CONF_WEB_REMOTE_ACCESS,
            default=defaults.get(CONF_WEB_REMOTE_ACCESS,
                                 DEFAULT_WEB_REMOTE_ACCESS),
        ): selector.BooleanSelector(),
        vol.Required(
            CONF_HISTORY_SIZE,
            default=defaults.get(CONF_HISTORY_SIZE, DEFAULT_HISTORY_SIZE),
        ): selector.NumberSelector(
            selector.NumberSelectorConfig(min=10, max=10000, step=10, mode="box")
        ),
    })


def _validate(user_input: dict[str, Any]) -> tuple[dict[str, Any], dict[str, str]]:
    errors: dict[str, str] = {}
    channels = [
        int(user_input[CONF_PUBLIC_CHANNEL]),
        int(user_input[CONF_EMERGENCY_CHANNEL]),
        int(user_input[CONF_TRANSPORT_CHANNEL]),
    ]
    # Public and emergency may share a slot (both are public); the
    # private transport channel must be its own slot.
    if channels[2] in (channels[0], channels[1]):
        errors["base"] = "channels_must_differ"
    try:
        transports = parse_channel_slots(
            user_input.get(CONF_TRANSPORT_CHANNELS))
    except ValueError:
        transports = []
        errors[CONF_TRANSPORT_CHANNELS] = "invalid_channel_list"
    if not transports:
        transports = [channels[2]]
    if channels[2] not in transports:
        errors[CONF_TRANSPORT_CHANNELS] = "default_not_allowed"
    if set(transports) & {channels[0], channels[1]}:
        errors[CONF_TRANSPORT_CHANNELS] = "transport_overlaps"
    try:
        fallback = parse_channel_slots(user_input.get(CONF_FALLBACK_CHANNELS))
    except ValueError:
        fallback = []
        errors[CONF_FALLBACK_CHANNELS] = "invalid_channel_list"
    if set(fallback) & ({channels[0], channels[1]} | set(transports)):
        errors[CONF_FALLBACK_CHANNELS] = "fallback_overlaps"
    nodes: list[int] = []
    raw_nodes = str(user_input.get(CONF_AUTHORIZED_EMERGENCY_NODES) or "")
    for part in raw_nodes.replace(";", ",").split(","):
        part = part.strip()
        if not part:
            continue
        try:
            nodes.append(int(part, 0))
        except ValueError:
            errors[CONF_AUTHORIZED_EMERGENCY_NODES] = "invalid_node_list"
    data = {
        CONF_PUBLIC_CHANNEL: channels[0],
        CONF_EMERGENCY_CHANNEL: channels[1],
        CONF_TRANSPORT_CHANNEL: channels[2],
        CONF_TRANSPORT_CHANNELS: transports,
        CONF_FALLBACK_CHANNELS: fallback,
        CONF_AUTHORIZED_EMERGENCY_NODES: nodes,
        CONF_PLAIN_CHANNEL_RELAY: bool(user_input.get(
            CONF_PLAIN_CHANNEL_RELAY, DEFAULT_PLAIN_CHANNEL_RELAY)),
        CONF_WEB_SETUP_ENABLED: bool(user_input.get(
            CONF_WEB_SETUP_ENABLED, DEFAULT_WEB_SETUP_ENABLED)),
        CONF_WEB_REMOTE_ACCESS: bool(user_input.get(
            CONF_WEB_REMOTE_ACCESS, DEFAULT_WEB_REMOTE_ACCESS)),
        CONF_HISTORY_SIZE: int(user_input[CONF_HISTORY_SIZE]),
    }
    if user_input.get(CONF_GATEWAY_NODE_ID) is not None:
        data[CONF_GATEWAY_NODE_ID] = int(user_input[CONF_GATEWAY_NODE_ID])
    return data, errors


def _restore_form_input(merged: dict[str, Any]) -> dict[str, Any]:
    """Snapshot config -> the shape _validate expects from the form.

    Stored lists stay lists for channel slots (parse_channel_slots
    accepts them); authorized nodes are stored as a list but the
    form/validator takes comma-separated text. Missing required
    fields fall back to the same defaults the form shows. This is
    structural validation only -- offline, no mesh or network check
    exists in normal setup either.
    """
    form = dict(merged)
    form.setdefault(CONF_PUBLIC_CHANNEL, DEFAULT_PUBLIC_CHANNEL)
    form.setdefault(CONF_EMERGENCY_CHANNEL, DEFAULT_EMERGENCY_CHANNEL)
    form.setdefault(CONF_TRANSPORT_CHANNEL, DEFAULT_TRANSPORT_CHANNEL)
    form.setdefault(CONF_HISTORY_SIZE, DEFAULT_HISTORY_SIZE)
    nodes = form.get(CONF_AUTHORIZED_EMERGENCY_NODES)
    if isinstance(nodes, (list, tuple)):
        form[CONF_AUTHORIZED_EMERGENCY_NODES] = ", ".join(
            str(n) for n in nodes
        )
    return form


def _validate_snapshot(
    snapshot: dict[str, Any],
) -> tuple[dict[str, Any], dict[str, Any], dict[str, str]]:
    """Validate a snapshot like normal setup.

    Returns (data, options, errors). The effective config
    ({**data, **options}) must validate; when the stored data
    validates on its own the original data/options split is kept,
    otherwise the validated effective config becomes the data.
    """
    data = dict(snapshot.get("data") or {})
    options = dict(snapshot.get("options") or {})
    merged = {**data, **options}
    try:
        validated, errors = _validate(_restore_form_input(merged))
    except (KeyError, TypeError, ValueError):
        return {}, {}, {"base": "restore_invalid"}
    if errors:
        return {}, {}, errors
    try:
        validated_data, data_errors = _validate(_restore_form_input(data))
    except (KeyError, TypeError, ValueError):
        validated_data, data_errors = {}, {"base": "restore_invalid"}
    if not data_errors:
        return validated_data, options, {}
    return validated, {}, {}


class LockedGroupsConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 1

    async def _async_restorable_snapshots(self) -> dict[str, Any]:
        """Saved snapshots, only while nothing is configured.

        This integration is a single entry (unique id = domain), so
        once an entry exists there is nothing to restore into and
        duplicate protection aborts a second add anyway.
        """
        if self.hass.config_entries.async_entries(DOMAIN):
            return {}
        return await async_load_snapshots(self.hass)

    async def async_step_restore_menu(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        return self.async_show_menu(
            step_id="restore_menu",
            menu_options=["restore", "user_new", "clear_backup"],
        )

    async def async_step_user_new(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        return self.async_show_form(
            step_id="user", data_schema=_schema({}), errors={}
        )

    async def async_step_clear_backup(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        # The clear service disappears after an HA restart with no
        # entry set up, so the backup must also be deletable here.
        if user_input is not None:
            if user_input.get("confirm_clear"):
                await async_clear_snapshots(self.hass)
                self._restore_snapshots = {}
                return await self.async_step_user_new()
            return await self.async_step_restore_menu()
        return self.async_show_form(
            step_id="clear_backup",
            data_schema=vol.Schema(
                {vol.Required("confirm_clear", default=False):
                    selector.BooleanSelector()}
            ),
            errors={},
        )

    async def async_step_restore(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        snapshots = getattr(self, "_restore_snapshots", None)
        if snapshots is None:
            snapshots = await self._async_restorable_snapshots()
            self._restore_snapshots = snapshots
        if not snapshots:
            return await self.async_step_user_new()
        errors: dict[str, str] = {}
        if user_input is not None:
            # Re-read at submit time, never restore from the cached
            # copy: if the backup was cleared (or an entry was added)
            # while this form sat open, the saved settings are gone
            # and must not come back.
            snapshots = await self._async_restorable_snapshots()
            self._restore_snapshots = snapshots
            if not snapshots:
                return await self.async_step_user_new()
            choice = str(user_input.get("restore_choice", ""))
            snapshot = snapshots.get(choice)
            if snapshot is not None:
                merged = {
                    **dict(snapshot.get("data") or {}),
                    **dict(snapshot.get("options") or {}),
                }
                if snapshot_key(merged) != choice:
                    # The snapshot does not match the identity it was
                    # saved under: refuse it, fall through to the
                    # prefilled manual form instead of restoring
                    # settings for the wrong gateway.
                    return self.async_show_form(
                        step_id="user",
                        data_schema=_schema(merged),
                        errors={"base": "restore_identity_mismatch"},
                    )
                data, options, errors = _validate_snapshot(snapshot)
                if errors:
                    # Saved settings no longer validate: fall through
                    # to the manual form prefilled, not a dead end.
                    return self.async_show_form(
                        step_id="user",
                        data_schema=_schema(merged),
                        errors=errors,
                    )
                await self.async_set_unique_id(DOMAIN)
                self._abort_if_unique_id_configured()
                return self.async_create_entry(
                    title=snapshot.get("title")
                    or "Meshtastic Locked Groups",
                    data=data,
                    options=options,
                )
            errors["base"] = "unknown"
        options_list = [
            {
                "value": key,
                "label": "{} (gateway {})".format(
                    snapshot.get("title") or "Meshtastic Locked Groups",
                    ({**dict(snapshot.get("data") or {}),
                      **dict(snapshot.get("options") or {})}).get(
                        CONF_GATEWAY_NODE_ID, "any"),
                ),
            }
            for key, snapshot in snapshots.items()
        ]
        return self.async_show_form(
            step_id="restore",
            data_schema=vol.Schema(
                {
                    vol.Required("restore_choice"): selector.SelectSelector(
                        selector.SelectSelectorConfig(
                            options=options_list,
                            mode=selector.SelectSelectorMode.DROPDOWN,
                        )
                    )
                }
            ),
            errors=errors,
        )

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        errors: dict[str, str] = {}
        if user_input is None:
            self._restore_snapshots = (
                await self._async_restorable_snapshots()
            )
            if self._restore_snapshots:
                return await self.async_step_restore_menu()
        if user_input is not None:
            data, errors = _validate(user_input)
            if not errors:
                await self.async_set_unique_id(DOMAIN)
                self._abort_if_unique_id_configured()
                return self.async_create_entry(
                    title="Meshtastic Locked Groups", data=data
                )
        return self.async_show_form(
            step_id="user", data_schema=_schema(user_input or {}), errors=errors
        )

    @staticmethod
    @callback
    def async_get_options_flow(
        config_entry: config_entries.ConfigEntry,
    ) -> config_entries.OptionsFlow:
        return LockedGroupsOptionsFlow(config_entry)


class LockedGroupsOptionsFlow(config_entries.OptionsFlow):
    def __init__(self, config_entry: config_entries.ConfigEntry) -> None:
        self._entry = config_entry

    async def async_step_init(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        errors: dict[str, str] = {}
        if user_input is not None:
            data, errors = _validate(user_input)
            if not errors:
                return self.async_create_entry(title="", data=data)
        defaults = {**self._entry.data, **self._entry.options}
        return self.async_show_form(
            step_id="init", data_schema=_schema(defaults), errors=errors
        )
