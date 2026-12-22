"""Settings-backup + delete-asks-twice tests.

backup.py imports only .const at module level (Home Assistant
imports are lazy), so it is behaviour-tested offline with a fake
Store. config_flow/__init__ import HA, so their wiring is checked
in source, like test_wiring.py. The app check only runs in the
one-page tree where app/ sits beside the integration.
"""
import asyncio
import sys
import types
from pathlib import Path

_root = Path(__file__).parents[1]
_pkg_dir = _root / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups import backup  # noqa: E402
from meshtastic_locked_groups.setup_page import SETUP_HTML  # noqa: E402


def _source(name):
    return (_pkg_dir / name).read_text()


class _FakeStore:
    def __init__(self):
        self.data = None
        self.removed = False

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.data = data
        self.removed = False

    async def async_remove(self):
        self.data = None
        self.removed = True


def _hass():
    store = _FakeStore()
    hass = types.SimpleNamespace(
        data={backup._HASS_DATA_KEY: store})
    return hass, store


def _snapshot(gateway=1234, saved_at=1.0, **kw):
    return backup.make_snapshot(
        data={"gateway_node_id": gateway, "transport_channel": 1},
        options={"plain_channel_relay": False},
        title="Meshtastic Locked Groups",
        saved_at=saved_at, **kw)


def test_snapshot_key_is_gateway_identity():
    assert backup.snapshot_key({"gateway_node_id": 42}) == "gateway:42"
    assert backup.snapshot_key({}) == "default"
    assert backup.snapshot_key({"gateway_node_id": None}) == "default"


def test_save_load_clear_round_trip():
    hass, store = _hass()

    async def run():
        await backup.async_save_snapshot(hass, _snapshot())
        loaded = await backup.async_load_snapshots(hass)
        assert set(loaded) == {"gateway:1234"}
        assert loaded["gateway:1234"]["options"] == {
            "plain_channel_relay": False}
        await backup.async_clear_snapshots(hass)
        assert store.removed
        assert await backup.async_load_snapshots(hass) == {}

    asyncio.run(run())


def test_concurrent_saves_do_not_drop_snapshots():
    hass, _store = _hass()

    async def run():
        await asyncio.gather(*(
            backup.async_save_snapshot(
                hass, _snapshot(gateway=n, saved_at=float(n)))
            for n in range(5)))
        loaded = await backup.async_load_snapshots(hass)
        assert set(loaded) == {f"gateway:{n}" for n in range(5)}

    asyncio.run(run())


def test_merge_prunes_oldest_beyond_cap():
    snapshots = {}
    for n in range(backup.MAX_SNAPSHOTS + 3):
        snapshots = backup.merge_snapshot(
            snapshots, _snapshot(gateway=n, saved_at=float(n)))
    assert len(snapshots) == backup.MAX_SNAPSHOTS
    assert "gateway:0" not in snapshots
    assert f"gateway:{backup.MAX_SNAPSHOTS + 2}" in snapshots


def test_customizations_merge_and_never_overwrite_current():
    old = _snapshot(entity_customizations={
        "uid1": {"name": "Old name", "icon": "mdi:radio"}})
    new = _snapshot(saved_at=2.0, entity_customizations={
        "uid1": {"name": "New name"}})
    merged = backup.merge_snapshot(
        backup.merge_snapshot({}, old), new)
    saved = merged["gateway:1234"]["entity_customizations"]["uid1"]
    # Present in newest snapshot = authoritative: a cleared
    # field must not resurrect from the old snapshot.
    assert saved == {"name": "New name"}

    entry = types.SimpleNamespace(
        config_entry_id="e1", unique_id="uid1", entity_id="sensor.x",
        name="Current name", area_id=None, disabled_by=None,
        icon=None)
    registry = types.SimpleNamespace(
        entities={"sensor.x": entry},
        async_update_entity=lambda eid, **kw: [
            setattr(entry, k, v) for k, v in kw.items()])
    updated = backup.apply_entity_customizations(
        registry, "e1", {"uid1": saved})
    assert updated == 0  # cleared stays cleared
    assert entry.name == "Current name"  # never overwritten
    assert entry.icon is None  # cleared field stays cleared


def test_invalid_stored_backup_is_ignored_not_fatal():
    hass, store = _hass()
    store.data = {"snapshots": {"gateway:1": {"data": {}},
                                "junk": "nope"}}
    assert asyncio.run(backup.async_load_snapshots(hass)) == {}
    store.data = "garbage"
    assert asyncio.run(backup.async_load_snapshots(hass)) == {}


def test_snapshot_entry_failure_never_raises():
    hass, _store = _hass()
    entry = types.SimpleNamespace(
        entry_id="e1", data={"gateway_node_id": 7}, options={},
        title="T")
    # No homeassistant package offline: the entity-registry import
    # inside async_snapshot_entry fails and must be swallowed.
    asyncio.run(backup.async_snapshot_entry(hass, entry))
    asyncio.run(backup.async_restore_entity_customizations(hass, entry))


def test_backup_holds_no_keys_passwords_or_content():
    # The snapshot is entry data/options/title/customizations only;
    # state/history stores (bodies, chats, accounts, keys) are
    # separate and untouched by save/clear.
    snap = _snapshot()
    assert set(snap) == {"data", "options", "title",
                         "entity_customizations", "saved_at"}
    src = _source("backup.py")
    for forbidden in ("signing_private_key", "x25519_private_key",
                      "async_save_state", f"{'{'}DOMAIN{'}'}.state",
                      ".history."):
        assert forbidden not in src, forbidden


def test_config_flow_offers_restore_new_and_clear():
    src = _source("config_flow.py")
    for marker in ("async_step_restore_menu", "async_step_restore",
                   "async_step_clear_backup", "async_step_user_new",
                   "restore_identity_mismatch", "confirm_clear",
                   # Re-read at submit: a backup cleared while the
                   # form sat open must not restore.
                   "Re-read at submit time",
                   "_abort_if_unique_id_configured"):
        assert marker in src, marker
    # Restore only offered while nothing is configured.
    assert "async_entries(DOMAIN)" in src


def test_entry_lifecycle_snapshots_and_clear_service():
    src = _source("__init__.py")
    assert src.count("await async_snapshot_entry(hass, entry)") >= 3
    assert "async_restore_entity_customizations(hass, entry)" in src
    assert '"clear_settings_backup"' in src
    # Clear service is admin-gated like every other service.
    clear = src.split("clear_settings_backup_service")[1]
    assert "_async_require_admin" in clear.split("async def")[0]
    # State store is domain-keyed with no remove-entry wipe, so
    # bodies/chats/accounts survive entry deletion and come back
    # when the settings are restored.
    assert 'f"{DOMAIN}.state"' in src
    assert "async_remove_entry" not in src
    assert "clear_settings_backup:" in _source("services.yaml")


def test_setup_page_delete_or_person_asks_twice():
    assert "function confirmTwice(first,second)" in SETUP_HTML
    assert "This is permanent and cannot be undone." in SETUP_HTML
    for action in ("public_delete", "reject_body", "end_private",
                   "delete_room", "remove_member"):
        assert f"confirmTwice(" in SETUP_HTML
        assert action in SETUP_HTML, action
    # One definition + at least the five delete/person call sites.
    assert SETUP_HTML.count("confirmTwice(") >= 6


def test_versions_bumped():
    import json
    manifest = json.loads(_source("manifest.json"))
    assert manifest["version"] == "0.6.1"


def test_app_delete_asks_twice_when_app_tree_present():
    main = (_root / "app" / "app" / "src" / "main" / "java" / "com"
            / "meshmessenger" / "app" / "MainActivity.java")
    if not main.exists():
        return  # integration-only tree; app checked in one-page
    src = main.read_text()
    assert "private void confirmTwice(" in src
    assert "This is permanent" in src
    # Both app delete surfaces go through the double confirm, and
    # the destructive calls live inside its action.
    assert src.count("confirmTwice(") >= 3
    delete_account = src.split("Delete my account?")[1]
    assert '"delete_account"' in delete_account.split("card.addView")[0]
    remove_group = src.split("Remove this locked group?")[1]
    assert "book.removeGroup(" in remove_group.split(
        "lockedCard.addView(removeButton)")[0]
    manifest = (_root / "app" / "app" / "src" / "main"
                / "AndroidManifest.xml").read_text()
    assert 'android:versionName="1.36"' in manifest
    assert 'android:versionCode="37"' in manifest


def test_cleared_customization_does_not_resurrect():
    entry = types.SimpleNamespace(
        config_entry_id="e1", unique_id="uid1", entity_id="sensor.x",
        name=None, area_id=None, disabled_by=None, icon=None)
    registry = types.SimpleNamespace(entities={"sensor.x": entry})
    collected = backup.collect_entity_customizations(registry, "e1")
    assert collected == {"uid1": {"name": None, "area_id": None,
                                  "disabled_by": None, "icon": None}}
    old = _snapshot(entity_customizations={
        "uid1": {"name": "Old", "icon": "mdi:radio"},
        "uid2": {"name": "Absent entity kept"}})
    new = _snapshot(saved_at=2.0, entity_customizations=collected)
    merged = backup.merge_snapshot(
        backup.merge_snapshot({}, old), new)
    cust = merged["gateway:1234"]["entity_customizations"]
    assert cust["uid1"]["name"] is None
    assert cust["uid2"] == {"name": "Absent entity kept"}
