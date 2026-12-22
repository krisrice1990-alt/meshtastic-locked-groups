"""Switch entities for the web setup page settings.

Automation usable: web setup page on/off (default on) and remote
access (default off, local network only).  State always reflects
the persisted manager setting; toggling goes through the same
admin-checked, audited manager method as the setup page, the app
over mesh, and the set_web_setup service.  A toggle from a signed-in
non-admin HA user is refused when HA gives us the user context;
automation/system calls (no user) are allowed, like the service.
These are the only entities this integration creates: no group
names, members, or messages ever appear in entity states.
"""

from __future__ import annotations

from homeassistant.components.switch import SwitchEntity
from homeassistant.config_entries import ConfigEntry
from homeassistant.core import HomeAssistant
from homeassistant.exceptions import Unauthorized
from homeassistant.helpers.entity_platform import AddEntitiesCallback

from .const import DOMAIN


async def async_setup_entry(
    hass: HomeAssistant,
    entry: ConfigEntry,
    async_add_entities: AddEntitiesCallback,
) -> None:
    manager = hass.data[DOMAIN][entry.entry_id]
    async_add_entities([
        WebSetupSwitch(manager, entry, remote=False),
        WebSetupSwitch(manager, entry, remote=True),
    ])


class WebSetupSwitch(SwitchEntity):
    """One web setup setting as a switch."""

    _attr_has_entity_name = True
    _attr_icon = "mdi:web"

    def __init__(self, manager, entry: ConfigEntry,
                 remote: bool) -> None:
        self._manager = manager
        self._remote = remote
        self._attr_unique_id = (
            f"{entry.entry_id}_web_"
            + ("remote_access" if remote else "setup_enabled"))
        self._attr_name = (
            "Web setup remote access" if remote
            else "Web setup page")

    @property
    def is_on(self) -> bool:
        if self._remote:
            return bool(self._manager.web_remote_access)
        return bool(self._manager.web_setup_enabled)

    async def async_added_to_hass(self) -> None:
        self._manager._web_setting_listeners.append(
            self._settings_changed)

    async def async_will_remove_from_hass(self) -> None:
        listeners = self._manager._web_setting_listeners
        if self._settings_changed in listeners:
            listeners.remove(self._settings_changed)

    def _settings_changed(self) -> None:
        # Changed from setup page / app over mesh / service /
        # options: state reflects the persisted setting.
        if self.hass is not None:
            self.async_write_ha_state()

    async def _async_require_admin_or_system(self) -> str:
        context = getattr(self, "_context", None) or getattr(
            self, "context", None)
        user_id = getattr(context, "user_id", None)
        if user_id is None:
            return "system"  # automation / internal call
        user = await self.hass.auth.async_get_user(user_id)
        if user is None or not user.is_admin:
            raise Unauthorized
        return user_id

    async def _async_set(self, value: bool) -> None:
        actor = await self._async_require_admin_or_system()
        await self._manager.async_set_web_setup(
            actor, True,
            enabled=None if self._remote else value,
            remote=value if self._remote else None,
            source="switch")
        self.async_write_ha_state()

    async def async_turn_on(self, **kwargs) -> None:
        await self._async_set(True)

    async def async_turn_off(self, **kwargs) -> None:
        await self._async_set(False)
