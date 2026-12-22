"""Settings backup so delete + re-add restores the settings.

Snapshots live in Home Assistant's .storage via the Store helper --
the same place (and protection level) as HA's own config-entry
storage. Nothing is written to /config in plaintext, nothing is
sent anywhere: this integration is offline, Meshtastic only, and
the backup is local .storage only. A snapshot survives config-entry
deletion; meshtastic_locked_groups.clear_settings_backup (or the
clear option in the config flow) removes it.

What is in a snapshot: the config entry's data, options and title
(channel slots, gateway node number, authorized emergency node
numbers, history size, plain-channel relay) plus any entity
registry customizations. Entry data holds no group keys, member
keys, passwords or message content -- those live in the separate
state/history stores, which this backup neither copies nor
deletes. Treat the backup as sensitive anyway: it names your
gateway and which nodes may send emergency warnings. Snapshot
contents are never logged.
"""

from __future__ import annotations

import asyncio
import logging
import time
from typing import Any

from .const import CONF_GATEWAY_NODE_ID, DOMAIN

_LOGGER = logging.getLogger(__name__)

STORE_KEY = f"{DOMAIN}.settings_backup"
STORE_VERSION = 1
MAX_SNAPSHOTS = 10
_HASS_DATA_KEY = f"{DOMAIN}_settings_backup_store"
_LOCK_KEY = f"{DOMAIN}_settings_backup_lock"
_CUSTOM_FIELDS = ("name", "area_id", "disabled_by", "icon")


def snapshot_key(data: dict[str, Any]) -> str:
    """One snapshot per gateway; the single default entry otherwise.

    ``data`` is the effective config ({**entry.data, **entry.options}):
    options override data in this integration, so identity must be
    read from the merged view, not entry.data alone.
    """
    gateway = data.get(CONF_GATEWAY_NODE_ID)
    if gateway is not None:
        return f"gateway:{gateway}"
    return "default"


def _field_value(value: Any) -> Any:
    # Registry disabled_by is an enum; store its plain value.
    return getattr(value, "value", value)


def collect_entity_customizations(
    registry: Any, entry_id: str
) -> dict[str, dict[str, Any]]:
    """unique_id -> user-set registry fields for this entry's entities."""
    customizations: dict[str, dict[str, Any]] = {}
    entities = getattr(registry, "entities", {}) or {}
    for reg_entry in list(entities.values()):
        if getattr(reg_entry, "config_entry_id", None) != entry_id:
            continue
        unique_id = getattr(reg_entry, "unique_id", None)
        if not unique_id:
            continue
        # Record every present entity, nulls included: a cleared
        # customization must stay cleared, not resurrect from an
        # older snapshot on restore.
        customizations[str(unique_id)] = {
            field: _field_value(getattr(reg_entry, field, None))
            for field in _CUSTOM_FIELDS}
    return customizations


def apply_entity_customizations(
    registry: Any,
    entry_id: str,
    customizations: dict[str, Any] | None,
    disabled_by_factory: Any = None,
) -> int:
    """Re-apply saved customizations; never overwrite a current value.

    Only fields that are currently unset are filled in, so a
    customization made after restore always wins. Returns how many
    entities were updated.
    """
    if not customizations:
        return 0
    entities = getattr(registry, "entities", {}) or {}
    updated = 0
    for reg_entry in list(entities.values()):
        if getattr(reg_entry, "config_entry_id", None) != entry_id:
            continue
        saved = customizations.get(str(getattr(reg_entry, "unique_id", "")))
        if not isinstance(saved, dict):
            continue
        changes: dict[str, Any] = {}
        for field in _CUSTOM_FIELDS:
            if field not in saved or saved[field] is None:
                continue
            if _field_value(getattr(reg_entry, field, None)) is not None:
                continue
            value = saved[field]
            if field == "disabled_by" and disabled_by_factory is not None:
                try:
                    value = disabled_by_factory(value)
                except Exception:
                    continue
            changes[field] = value
        if changes:
            try:
                registry.async_update_entity(reg_entry.entity_id, **changes)
                updated += 1
            except Exception:
                _LOGGER.warning(
                    "Could not restore customization for %s",
                    getattr(reg_entry, "entity_id", "?"),
                )
    return updated


def make_snapshot(
    *,
    data: dict[str, Any],
    options: dict[str, Any] | None,
    title: str,
    entity_customizations: dict[str, Any] | None = None,
    saved_at: float | None = None,
) -> dict[str, Any]:
    return {
        "data": dict(data),
        "options": dict(options or {}),
        "title": title,
        "entity_customizations": dict(entity_customizations or {}),
        "saved_at": time.time() if saved_at is None else saved_at,
    }


def _valid_snapshots(raw: Any) -> dict[str, dict[str, Any]]:
    if not isinstance(raw, dict):
        return {}
    snapshots = raw.get("snapshots")
    if not isinstance(snapshots, dict):
        return {}
    valid = {}
    for key, snapshot in snapshots.items():
        if (
            isinstance(snapshot, dict)
            and isinstance(snapshot.get("data"), dict)
            and snapshot["data"]
        ):
            valid[str(key)] = snapshot
    return valid


def _merge_customizations(
    old: Any, new: Any
) -> dict[str, dict[str, Any]]:
    """Per-entity merge; the newest snapshot wins per entity.

    Replacing wholesale loses customizations for entities that are
    temporarily absent from the registry when a snapshot is taken
    (e.g. snapshot on unload after entities were removed), so old
    fields survive unless the new snapshot sets that same field.
    """
    merged: dict[str, dict[str, Any]] = {}
    if isinstance(old, dict):
        for unique_id, fields in old.items():
            if isinstance(fields, dict):
                merged[str(unique_id)] = dict(fields)
    if isinstance(new, dict):
        for unique_id, fields in new.items():
            if isinstance(fields, dict):
                # Present in the newest snapshot = authoritative,
                # explicit nulls included (cleared stays cleared).
                # Only entities absent from it keep old fields.
                merged[str(unique_id)] = dict(fields)
    return merged


def merge_snapshot(
    snapshots: dict[str, dict[str, Any]], snapshot: dict[str, Any]
) -> dict[str, dict[str, Any]]:
    """Insert/replace one snapshot, prune oldest beyond the cap."""
    merged = dict(snapshots)
    effective = {**snapshot["data"], **(snapshot.get("options") or {})}
    key = snapshot_key(effective)
    previous = merged.get(key)
    if previous is not None:
        snapshot = {
            **snapshot,
            "entity_customizations": _merge_customizations(
                previous.get("entity_customizations"),
                snapshot.get("entity_customizations"),
            ),
        }
    merged[key] = snapshot
    if len(merged) > MAX_SNAPSHOTS:
        ordered = sorted(
            merged.items(), key=lambda item: item[1].get("saved_at", 0)
        )
        merged = dict(ordered[-MAX_SNAPSHOTS:])
    return merged


def _get_store(hass: Any) -> Any:
    store = hass.data.get(_HASS_DATA_KEY)
    if store is None:
        from homeassistant.helpers.storage import Store

        store = Store(hass, STORE_VERSION, STORE_KEY)
        hass.data[_HASS_DATA_KEY] = store
    return store


def _get_lock(hass: Any) -> asyncio.Lock:
    lock = hass.data.get(_LOCK_KEY)
    if lock is None:
        lock = asyncio.Lock()
        hass.data[_LOCK_KEY] = lock
    return lock


async def _async_load_unlocked(hass: Any) -> dict[str, dict[str, Any]]:
    try:
        raw = await _get_store(hass).async_load()
    except Exception:
        _LOGGER.warning("Could not read the settings backup")
        return {}
    return _valid_snapshots(raw)


async def async_load_snapshots(hass: Any) -> dict[str, dict[str, Any]]:
    async with _get_lock(hass):
        return await _async_load_unlocked(hass)


async def async_save_snapshot(hass: Any, snapshot: dict[str, Any]) -> None:
    # Load-merge-save under one lock: setup, update listener and
    # unload can race, and an unlocked merge would drop snapshots.
    async with _get_lock(hass):
        snapshots = merge_snapshot(
            await _async_load_unlocked(hass), snapshot
        )
        await _get_store(hass).async_save({"snapshots": snapshots})


async def async_clear_snapshots(hass: Any) -> None:
    async with _get_lock(hass):
        await _get_store(hass).async_remove()


async def async_snapshot_entry(hass: Any, entry: Any) -> None:
    """Snapshot one config entry; failure never breaks setup/unload."""
    try:
        from homeassistant.helpers import entity_registry as er

        customizations = collect_entity_customizations(
            er.async_get(hass), entry.entry_id
        )
        await async_save_snapshot(
            hass,
            make_snapshot(
                data=dict(entry.data),
                options=dict(entry.options or {}),
                title=entry.title,
                entity_customizations=customizations,
            ),
        )
    except Exception:
        # No exception detail: it must never carry snapshot contents
        # into the log.
        _LOGGER.warning("Could not save the settings backup")


async def async_restore_entity_customizations(hass: Any, entry: Any) -> None:
    """After setup, fill in saved customizations for this entry."""
    try:
        snapshots = await async_load_snapshots(hass)
        effective = {**dict(entry.data), **dict(entry.options or {})}
        snapshot = snapshots.get(snapshot_key(effective))
        if not snapshot:
            return
        from homeassistant.helpers import entity_registry as er

        apply_entity_customizations(
            er.async_get(hass),
            entry.entry_id,
            snapshot.get("entity_customizations"),
            disabled_by_factory=getattr(er, "RegistryEntryDisabler", None),
        )
    except Exception:
        _LOGGER.warning("Could not restore entity customizations")
