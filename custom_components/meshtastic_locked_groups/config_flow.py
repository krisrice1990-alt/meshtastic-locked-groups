"""Config flow: pick the gateway and its channel slots.

Locked groups are assigned per body to a private transport slot:
several groups share one slot, another set (fire/rescue/ambulance)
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
    DEFAULT_EMERGENCY_CHANNEL,
    DEFAULT_FALLBACK_CHANNELS,
    DEFAULT_HISTORY_SIZE,
    DEFAULT_PLAIN_CHANNEL_RELAY,
    DEFAULT_PUBLIC_CHANNEL,
    DEFAULT_TRANSPORT_CHANNEL,
    DEFAULT_TRANSPORT_CHANNELS,
    DOMAIN,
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
        CONF_HISTORY_SIZE: int(user_input[CONF_HISTORY_SIZE]),
    }
    if user_input.get(CONF_GATEWAY_NODE_ID) is not None:
        data[CONF_GATEWAY_NODE_ID] = int(user_input[CONF_GATEWAY_NODE_ID])
    return data, errors


class LockedGroupsConfigFlow(config_entries.ConfigFlow, domain=DOMAIN):
    VERSION = 1

    async def async_step_user(
        self, user_input: dict[str, Any] | None = None
    ) -> FlowResult:
        errors: dict[str, str] = {}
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
