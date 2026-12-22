"""Admin/head setup over mesh: claim codes, bindings, scope, caps."""
import asyncio
import sys
import types
from pathlib import Path
from types import SimpleNamespace

_root = Path(__file__).parents[1]
_pkg_dir = _root / "custom_components" / "meshtastic_locked_groups"
# Real package __init__ is loaded below, after HA stubs.

# Minimal HA stubs so the manager/dispatch import offline.
_vol = types.ModuleType("voluptuous")
_vol.Schema = lambda x: x
_vol.Required = lambda x, **k: x
_vol.Optional = lambda x, **k: x
_vol.In = lambda x: x
_vol.Coerce = lambda x: x
sys.modules.setdefault("voluptuous", _vol)
_ha = types.ModuleType("homeassistant")
sys.modules.setdefault("homeassistant", _ha)
for _name in ("config_entries", "core", "exceptions", "helpers",
              "helpers.config_validation", "helpers.storage"):
    sys.modules.setdefault(f"homeassistant.{_name}",
                           types.ModuleType(f"homeassistant.{_name}"))
sys.modules["homeassistant.config_entries"].ConfigEntry = object
_core = sys.modules["homeassistant.core"]
_core.Event = object
_core.HomeAssistant = object
_core.ServiceCall = object
_core.SupportsResponse = SimpleNamespace(ONLY="only", NONE="none")
_exc = sys.modules["homeassistant.exceptions"]


class _HAError(Exception):
    pass


class _Unauthorized(Exception):
    pass


_exc.HomeAssistantError = _HAError
_exc.Unauthorized = _Unauthorized
_cv = sys.modules["homeassistant.helpers.config_validation"]
_cv.string = str
_cv.boolean = bool


class _Store:
    def __init__(self, *a):
        self.data = {}

    async def async_load(self):
        return self.data

    async def async_save(self, data):
        self.data = data


sys.modules["homeassistant.helpers.storage"].Store = _Store

import importlib.util  # noqa: E402

_spec = importlib.util.spec_from_file_location(
    "meshtastic_locked_groups", _pkg_dir / "__init__.py",
    submodule_search_locations=[str(_pkg_dir)])
_pkg = importlib.util.module_from_spec(_spec)
sys.modules["meshtastic_locked_groups"] = _pkg
_spec.loader.exec_module(_pkg)
LockedGroupsManager = _pkg.LockedGroupsManager
from meshtastic_locked_groups import dispatch, mesh_admin, protocol  # noqa: E402
from meshtastic_locked_groups.setup_page import SETUP_HTML  # noqa: E402
from meshtastic_locked_groups.models import (  # noqa: E402
    Group, create_group, setup_checks)


class _Services:
    def __init__(self):
        self.calls = []

    async def async_call(self, domain, service, data, blocking=False):
        self.calls.append((domain, service, dict(data)))


def _manager():
    hass = SimpleNamespace(
        services=_Services(),
        bus=SimpleNamespace(async_fire=lambda *a: None))
    entry = SimpleNamespace(
        data={"transport_channel": 1, "transport_channels": [1, 2],
              "public_channel": 0, "emergency_channel": 0,
              "fallback_channels": [3, 4, 5, 6, 7]},
        options={})
    return LockedGroupsManager(hass, entry)


def _run(coro):
    return asyncio.get_event_loop_policy().new_event_loop().run_until_complete(coro)


import base64
import hashlib
import hmac
import json
import os
import time


def _signup(m, username, node=111):
    salt = os.urandom(16)
    verifier = hashlib.pbkdf2_hmac(
        "sha256", b"pw-" + username.encode(), salt, 1000)
    secret = os.urandom(32)
    result = _run(m._async_public_op(
        {"op": "signup", "username": username,
         "salt": base64.b64encode(salt).decode(),
         "verifier": base64.b64encode(verifier).decode(),
         "account_secret": base64.b64encode(secret).decode(),
         "recovery_hash": "x"}, node))
    assert "error" not in result, result
    return secret


def _auth(m, op, username, secret, node=111, nonce=None, **kw):
    nonce = nonce or f"{int(__import__('time').time())}." + os.urandom(8).hex()
    proof = hmac.new(
        secret,
        f"mpa1/{op}/{username.lower()}/{nonce}".encode(),
        hashlib.sha256).hexdigest()
    return _run(m._async_public_op(
        {"op": op, "username": username, "nonce": nonce,
         "proof": proof, **kw}, node))


def _issue(m, role, body_id="", actor="u-admin", is_admin=True,
           head_bodies=()):
    return _run(m.async_issue_claim_code(
        actor, is_admin=is_admin, head_bodies=set(head_bodies),
        role=role, body_id=body_id))


def _claim(m, username, secret, code):
    return _auth(m, "admin_claim", username, secret, code=code)


def _admin(m, username="boss"):
    secret = _signup(m, username)
    code = _issue(m, "admin")["claim_code"]
    result = _claim(m, username, secret, code)
    assert result["mesh_role"] == "admin", result
    return secret


def test_proof_alone_grants_no_admin_and_bad_proof_refused():
    m = _manager()
    secret = _signup(m, "plainuser")
    # Valid account proof, no binding: every admin op refused.
    for op, kw in (("admin_whoami", {}),
                   ("admin_list", {"kind": "accounts"}),
                   ("admin_diagnostics", {}),
                   ("admin_approve_body",
                    {"body_id": "x", "channel_slot": 1})):
        result = _auth(m, op, "plainuser", secret, **kw)
        assert result["code"] == "no_binding", (op, result)
    # Wrong proof never reaches the binding check.
    result = _auth(m, "admin_whoami", "plainuser", os.urandom(32))
    assert result["error"] == "bad proof"
    # Sync tells the app there is no role: no admin entry.
    sync = _auth(m, "sync", "plainuser", secret)
    assert sync["mesh_role"] == ""


def test_claim_single_use_expiry_lockout_and_revoke():
    m = _manager()
    secret = _signup(m, "boss")
    issued = _issue(m, "admin")
    # Stored code is a hash only; setup payload never shows it.
    assert issued["claim_code"] not in json.dumps(m.mesh_claim_codes)
    payload = m.mesh_admin_payload("u-admin", True)
    assert issued["claim_code"] not in json.dumps(payload)
    assert payload["claim_codes"][0]["role"] == "admin"
    result = _claim(m, "boss", secret, issued["claim_code"].lower())
    assert result["mesh_role"] == "admin"
    # Single use: same code again fails for another account.
    other = _signup(m, "second")
    again = _claim(m, "second", other, issued["claim_code"])
    assert again["code"] == "claim_failed"
    # Expired code fails.
    stale = _issue(m, "admin")
    for entry in m.mesh_claim_codes:
        if entry["id"] == stale["code_id"]:
            entry["expires_at"] = int(time.time()) - 1
    third = _signup(m, "third")
    assert _claim(m, "third", third,
                  stale["claim_code"])["code"] == "claim_failed"
    # Lockout after repeated wrong codes, even for a good code.
    for _ in range(mesh_admin.CLAIM_FAIL_LIMIT):
        _claim(m, "third", third, "AAAA-BBBB-CCCC")
    good = _issue(m, "admin")
    locked = _claim(m, "third", third, good["claim_code"])
    assert locked["code"] == "locked"
    # Revoke the binding: admin ops refuse again server-side.
    binding_id = m.mesh_bindings[0]["id"]
    _run(m.async_revoke_mesh_binding(
        "u-admin", is_admin=True, head_bodies=set(),
        binding_id=binding_id))
    refused = _auth(m, "admin_whoami", "boss", secret)
    assert refused["code"] == "no_binding"
    # Audit carries no code and no secret.
    audit = json.dumps(m.access.audit.entries)
    assert issued["claim_code"] not in audit
    assert base64.b64encode(secret).decode() not in audit


def test_head_scope_own_body_only_and_deputy_reduced():
    async def setup():
        m = _manager()
        fire = await m.async_create_body("u-fire", "Fire", "Fay")
        await m.async_approve_body("u-admin", True, fire.body_id, 1)
        ems = await m.async_create_body("u-ems", "EMS", "Eli")
        await m.async_approve_body("u-admin", True, ems.body_id, 2)
        return m, fire, ems
    m, fire, ems = _run(setup())
    head_secret = _signup(m, "fayhead")
    code = _issue(m, "head", fire.body_id)["claim_code"]
    assert _claim(m, "fayhead", head_secret,
                  code)["mesh_role"] == "head"
    # Own body list only.
    bodies = _auth(m, "admin_list", "fayhead", head_secret,
                   kind="bodies")
    assert [b["body_name"] for b in bodies["items"]] == ["Fire"]
    # Other body chats/members/rename refused.
    other = _auth(m, "admin_list", "fayhead", head_secret,
                  kind="chats", body_id=ems.body_id)
    assert other["code"] == "refused"
    renamed = _auth(m, "admin_rename", "fayhead", head_secret,
                    group_tag=ems.tag_hex, name="Hacked")
    assert renamed["code"] == "refused" and ems.name == "EMS"
    # Admin-only actions refused for head.
    for op, kw in (("admin_list", {"kind": "accounts"}),
                   ("admin_list", {"kind": "pending_bodies"}),
                   ("admin_set_body_channel",
                    {"body_id": fire.body_id, "channel_slot": 2}),
                   ("admin_approve_delete", {"request_id": "x"}),
                   ("admin_account_action",
                    {"action": "disable", "target": "fayhead"}),
                   ("admin_set_plain_relay", {"enabled": False})):
        result = _auth(m, op, "fayhead", head_secret, **kw)
        assert result["code"] == "refused", (op, result)
    # Head can add a member and gets the bundle once over mesh.
    added = _auth(m, "admin_add_member", "fayhead", head_secret,
                  group_tag=fire.tag_hex, name="Walt")
    assert added["provisioning_bundle"]["member_name"] == "Walt"
    # Head issues a deputy code for own body, not admin/other body.
    dep_code = _auth(m, "admin_issue_code", "fayhead", head_secret,
                     role="deputy", body_id=fire.body_id)
    assert dep_code["claim_code"]
    assert _auth(m, "admin_issue_code", "fayhead", head_secret,
                 role="admin")["code"] == "refused"
    assert _auth(m, "admin_issue_code", "fayhead", head_secret,
                 role="head", body_id=ems.body_id)["code"] == "refused"
    dep_secret = _signup(m, "deputy1")
    assert _claim(m, "deputy1", dep_secret,
                  dep_code["claim_code"])["mesh_role"] == "deputy"
    # Deputy: rename/add allowed, bundle/role/room/delete refused.
    dep_added = _auth(m, "admin_add_member", "deputy1", dep_secret,
                      group_tag=fire.tag_hex, name="Nia")
    assert dep_added["provisioning_bundle"] is None
    for op, kw in (("admin_provision",
                    {"group_tag": fire.tag_hex, "member_id": 2}),
                   ("admin_set_role",
                    {"group_tag": fire.tag_hex, "member_id": 2,
                     "role": "head"}),
                   ("admin_create_room",
                    {"body_id": fire.body_id, "name": "X"}),
                   ("admin_delete_room", {"group_tag": fire.tag_hex}),
                   ("admin_issue_code", {"role": "deputy"})):
        result = _auth(m, op, "deputy1", dep_secret, **kw)
        assert result["code"] == "refused", (op, result)
    # Deputy removes workers only.
    head_member = next(mm for mm in fire.members.values()
                       if mm.role == "head")
    refused = _auth(m, "admin_remove_member", "deputy1", dep_secret,
                    group_tag=fire.tag_hex,
                    member_id=head_member.member_id)
    assert refused["code"] == "refused"


def test_admin_approve_channel_pending_delete_and_accounts():
    async def setup():
        m = _manager()
        body = await m.async_create_body("u-fire", "Fire", "Fay")
        return m, body
    m, body = _run(setup())
    secret = _admin(m)
    pending = _auth(m, "admin_list", "boss", secret,
                    kind="pending_bodies")
    assert pending["items"][0]["body_id"] == body.body_id
    approved = _auth(m, "admin_approve_body", "boss", secret,
                     body_id=body.body_id, channel_slot=2)
    assert approved["status"] == "active"
    assert approved["channel_slot"] == 2
    moved = _auth(m, "admin_set_body_channel", "boss", secret,
                  body_id=body.body_id, channel_slot=1)
    assert moved["channel_slot"] == 1
    # Pending delete queue: head request, admin approves over mesh.
    head_secret = _signup(m, "fayhead")
    code = _issue(m, "head", body.body_id)["claim_code"]
    _claim(m, "fayhead", head_secret, code)
    room = _auth(m, "admin_create_room", "fayhead", head_secret,
                 body_id=body.body_id, name="Room 2")
    asked = _auth(m, "admin_delete_room", "fayhead", head_secret,
                  group_tag=room["group_tag"])
    assert asked["pending_delete"] is True
    queue = _auth(m, "admin_list", "boss", secret,
                  kind="pending_deletes")
    assert queue["total"] == 1
    done = _auth(m, "admin_approve_delete", "boss", secret,
                 request_id=queue["items"][0]["request_id"])
    assert done["approved"] is True
    # Accounts: list counts only, disable/enable/reset/delete/restore.
    victim = _signup(m, "victim")
    accounts = _auth(m, "admin_list", "boss", secret, kind="accounts")
    row = next(a for a in accounts["items"]
               if a["username"] == "victim")
    assert set(row) == {"username", "status", "contacts",
                        "blocked", "reports"}
    assert base64.b64encode(victim).decode() not in json.dumps(accounts)
    disabled = _auth(m, "admin_account_action", "boss", secret,
                     action="disable", target="victim")
    assert disabled["status"] == "disabled"
    assert _auth(m, "sync", "victim", victim)["error"] == "log in first"
    enabled = _auth(m, "admin_account_action", "boss", secret,
                    action="enable", target="victim")
    assert enabled["status"] == "active"
    reset = _auth(m, "admin_account_action", "boss", secret,
                  action="reset_login", target="victim")
    assert reset["status"] == "reset"
    deleted = _auth(m, "admin_account_action", "boss", secret,
                    action="delete", target="victim")
    assert deleted["status"] == "deleted"
    restored = _auth(m, "admin_restore_account", "boss", secret,
                     target="victim")
    assert restored["restored"] is True
    # Admin cannot disable/delete/reset their own account here.
    own = _auth(m, "admin_account_action", "boss", secret,
                action="delete", target="boss")
    assert own["code"] == "refused"
    # Suspend + reactivate, transport + plain relay toggles.
    suspended = _auth(m, "admin_suspend_body", "boss", secret,
                      body_id=body.body_id)
    assert suspended["status"] == "suspended"
    back = _auth(m, "admin_approve_body", "boss", secret,
                 body_id=body.body_id, channel_slot=1)
    assert back["status"] == "active"
    relay = _auth(m, "admin_set_plain_relay", "boss", secret,
                  enabled=False)
    assert relay["plain_channel_relay"] is False
    transport = _auth(m, "admin_set_transport", "boss", secret,
                      transport_channels="1,2")
    assert transport["transport_channels"] == [1, 2]


def test_members_provision_rotate_and_backup_restore_purge():
    async def setup():
        m = _manager()
        body = await m.async_create_body("u-admin", "Fire", "Fay",
                                         is_admin=True, channel_slot=1)
        return m, body
    m, body = _run(setup())
    secret = _admin(m)
    added = _auth(m, "admin_add_member", "boss", secret,
                  group_tag=body.tag_hex, name="Walt", role="worker")
    member_id = added["member_id"]
    assert added["provisioning_bundle"]["member_id"] == member_id
    # Shown once: provision again without reissue refused.
    again = _auth(m, "admin_provision", "boss", secret,
                  group_tag=body.tag_hex, member_id=member_id)
    assert "already shown" in again["error"]
    reissued = _auth(m, "admin_provision", "boss", secret,
                     group_tag=body.tag_hex, member_id=member_id,
                     reissue=True)
    assert reissued["provisioning_bundle"]["member_name"] == "Walt"
    members = _auth(m, "admin_list", "boss", secret, kind="members",
                    group_tag=body.tag_hex)
    assert "secret" not in json.dumps(members).lower()
    roled = _auth(m, "admin_set_role", "boss", secret,
                  group_tag=body.tag_hex, member_id=member_id,
                  role="deputy")
    assert roled["role"] == "deputy"
    epoch = body.epoch
    rotated = _auth(m, "admin_rotate", "boss", secret,
                    group_tag=body.tag_hex)
    assert rotated["epoch"] == epoch + 1
    removed = _auth(m, "admin_remove_member", "boss", secret,
                    group_tag=body.tag_hex, member_id=member_id)
    assert removed["revoked"] == member_id
    renamed = _auth(m, "admin_rename", "boss", secret,
                    group_tag=body.tag_hex, name="Fire HQ")
    assert renamed["name"] == "Fire HQ"
    # Delete body (admin, backed up), restore, delete, purge.
    deleted = _auth(m, "admin_delete_body", "boss", secret,
                    body_id=body.body_id)
    assert deleted["deleted"] is True
    backups = _auth(m, "admin_list", "boss", secret, kind="backups")
    assert backups["total"] == 1
    assert "group_key" not in json.dumps(backups)
    restored = _auth(m, "admin_restore_backup", "boss", secret,
                     backup_id=backups["items"][0]["backup_id"])
    assert restored["restored"] is True
    _auth(m, "admin_delete_body", "boss", secret,
          body_id=body.body_id)
    backups = _auth(m, "admin_list", "boss", secret, kind="backups")
    purged = _auth(m, "admin_purge_backup", "boss", secret,
                   backup_id=backups["items"][0]["backup_id"])
    assert purged["purged"] is True


def test_diagnostics_counts_only_no_content_or_secrets():
    async def setup():
        m = _manager()
        body = await m.async_create_body("u-admin", "SecretBodyName",
                                         "Fay", is_admin=True,
                                         channel_slot=1)
        return m, body
    m, body = _run(setup())
    secret = _admin(m)
    diag = _auth(m, "admin_diagnostics", "boss", secret)
    text = json.dumps(diag)
    assert "SecretBodyName" not in text
    assert "group_key" not in text and "verifier" not in text
    assert base64.b64encode(secret).decode() not in text
    assert diag["bodies"] == 1 and diag["public_accounts"] == 1
    # Signed+sealed reply fits the 24-frame cap.
    assert m._reply_fits(diag)


def test_paging_caps_rate_limit_and_replay():
    m = _manager()
    secret = _admin(m)
    for i in range(14):
        _signup(m, f"user{i:02d}", node=200 + i)
    page1 = _auth(m, "admin_list", "boss", secret, kind="accounts",
                  cursor=0)
    assert len(page1["items"]) <= mesh_admin.ADMIN_PAGE_SIZE
    assert page1["has_more"] is True
    assert m._reply_fits(page1)
    page2 = _auth(m, "admin_list", "boss", secret, kind="accounts",
                  cursor=page1["next_cursor"])
    names1 = {a["username"] for a in page1["items"]}
    names2 = {a["username"] for a in page2["items"]}
    assert not names1 & names2
    bad = _auth(m, "admin_list", "boss", secret, kind="accounts",
                cursor="nope")
    assert "error" in bad
    # Replay: same nonce+proof twice, second is refused.
    nonce = f"{int(__import__('time').time())}." + os.urandom(8).hex()
    first = _auth(m, "admin_whoami", "boss", secret, nonce=nonce)
    assert first["mesh_role"] == "admin"
    replay = _auth(m, "admin_whoami", "boss", secret, nonce=nonce)
    assert replay["error"] == "bad proof"
    # Rate limit.
    old = mesh_admin.ADMIN_RATE_LIMIT
    mesh_admin.ADMIN_RATE_LIMIT = 3
    try:
        m._mesh_admin_rate.clear()
        results = [_auth(m, "admin_whoami", "boss", secret)
                   for _ in range(5)]
        assert results[-1]["code"] == "rate_limited"
    finally:
        mesh_admin.ADMIN_RATE_LIMIT = old
        m._mesh_admin_rate.clear()


def test_binding_does_not_transfer_to_recreated_username():
    m = _manager()
    secret = _admin(m, "boss")
    # Admin deletes own account via self-delete; binding goes too.
    _auth(m, "delete_account", "boss", secret)
    assert m.mesh_bindings == []
    new_secret = _signup(m, "boss", node=222)
    refused = _auth(m, "admin_whoami", "boss", new_secret)
    assert refused["code"] == "no_binding"


def test_setup_page_claim_code_dispatch_and_wording():
    async def go():
        m = _manager()
        body = await m.async_create_body("u-fire", "Fire", "Fay")
        # Head (HA login) issues deputy for own body only.
        issued = await dispatch.async_dispatch(
            m, "u-fire", False, "issue_claim_code",
            {"role": "deputy", "body_id": body.body_id})
        assert issued["claim_code"]
        for data in ({"role": "admin"},
                     {"role": "head", "body_id": "nope"}):
            try:
                await dispatch.async_dispatch(
                    m, "u-fire", False, "issue_claim_code", data)
                raise AssertionError("should refuse")
            except Exception:
                pass
        me = await dispatch.async_dispatch(m, "u-fire", False, "me", {})
        assert me["mesh_admin"]["claim_codes"]
        assert issued["claim_code"] not in json.dumps(me)
        return m
    _run(go())
    assert "Admin/head setup in the app over mesh" in SETUP_HTML
    assert "issue_claim_code" in SETUP_HTML
    assert "revoke_mesh_binding" in SETUP_HTML
    assert "optional" in SETUP_HTML
    assert "Public Access" in SETUP_HTML
    assert "Private organizations" in SETUP_HTML


def test_web_setup_defaults_and_local_only_decision():
    m = _manager()
    assert m.web_setup_enabled is True       # default ON
    assert m.web_remote_access is False      # default OFF
    # Local allowed, public rejected while remote is off.
    for source in ("127.0.0.1", "192.168.1.50", "10.0.0.5",
                   "172.16.3.4", "169.254.1.2", "::1",
                   "fd00::1", "fe80::1", "::ffff:192.168.1.9"):
        allowed, _ = m.web_access_allowed(source)
        assert allowed, source
    for source in ("8.8.8.8", "203.0.113.7", "192.0.2.9",
                   "2001:4860:4860::8888", "", "not-an-ip", None):
        allowed, reason = m.web_access_allowed(source)
        assert not allowed and "local" in reason, source
    # Remote on allows public source (auth still checked later).
    _run(m.async_set_web_setup("u-admin", True, remote=True))
    assert m.web_access_allowed("8.8.8.8")[0] is True
    # Page off refuses everyone, local included.
    _run(m.async_set_web_setup("u-admin", True, enabled=False))
    allowed, reason = m.web_access_allowed("127.0.0.1")
    assert not allowed and "turned off" in reason
    # Diagnostics/me carry flags only.
    assert m.diagnostics()["web_setup_enabled"] is False
    assert m.me_payload("u-admin", True)["web_remote_access"] is True
    # Audit recorded the changes.
    actions = [e["action"] for e in m.access.audit.entries]
    assert actions.count("set_web_setup") == 2


def test_web_setup_non_admin_refused_everywhere():
    m = _manager()
    for actor, is_admin in (("u-head", False), ("", False)):
        try:
            _run(m.async_set_web_setup(actor, is_admin, enabled=False))
            raise AssertionError("should refuse")
        except Exception:
            pass
    assert m.web_setup_enabled is True
    # Setup-page dispatch: head cannot change it.
    try:
        _run(dispatch.async_dispatch(
            m, "u-head", False, "set_web_setup", {"enabled": False}))
        raise AssertionError("should refuse")
    except Exception:
        pass
    # Mesh: head binding cannot, admin binding can (proof-gated).
    async def setup():
        body = await m.async_create_body("u-fire", "Fire", "Fay")
        await m.async_approve_body("u-admin", True, body.body_id, 1)
        return body
    body = _run(setup())
    head_secret = _signup(m, "fayhead")
    _claim(m, "fayhead", head_secret,
           _issue(m, "head", body.body_id)["claim_code"])
    refused = _auth(m, "admin_set_web_setup", "fayhead", head_secret,
                    enabled=False)
    assert refused["code"] == "refused"
    assert m.web_setup_enabled is True
    boss = _admin(m)
    done = _auth(m, "admin_set_web_setup", "boss", boss,
                 enabled=False, remote=True)
    assert done["web_setup_enabled"] is False
    assert done["web_remote_access"] is True
    # Mesh setup still works while the web page is off.
    who = _auth(m, "admin_whoami", "boss", boss)
    assert who["mesh_role"] == "admin"
    assert who["web_setup_enabled"] is False
    back = _auth(m, "admin_set_web_setup", "boss", boss,
                 enabled=True, remote=False)
    assert back["web_setup_enabled"] is True
    assert back["web_remote_access"] is False


def test_web_http_enforcement_and_no_forwarded_trust():
    from pathlib import Path
    src = (_pkg_dir / "http_views.py").read_text()
    # Peer address only; forwarded headers are never read, so a
    # spoofed X-Forwarded-For cannot change the decision.
    assert "request.remote" in src
    assert "request.headers" not in src
    assert "X-Forwarded-For" not in src
    assert "_web_refusal(manager, request)" in src
    assert src.count("_web_refusal(manager, request)") == 2
    # Config/options flow + setup page carry the settings.
    flow = (_pkg_dir / "config_flow.py").read_text()
    assert "CONF_WEB_SETUP_ENABLED" in flow
    assert "CONF_WEB_REMOTE_ACCESS" in flow
    assert "set_web_setup" in SETUP_HTML
    assert "Web setup page settings (admin)" in SETUP_HTML


def test_set_web_setup_service_admin_and_automation():
    m = _manager()
    registered = {}

    class _Svc:
        async def async_call(self, *a, **k):
            pass

        def async_register(self, domain, name, handler, schema=None,
                           supports_response=None):
            registered[name] = handler

    async def _get_user(user_id):
        return SimpleNamespace(is_admin=(user_id == "u-admin"))

    m.hass.services = _Svc()
    m.hass.auth = SimpleNamespace(async_get_user=_get_user)
    _pkg._register_services(m.hass, m)
    assert "set_web_setup" in registered
    handler = registered["set_web_setup"]

    def call(user_id, data):
        return SimpleNamespace(
            data=data, service="set_web_setup",
            context=SimpleNamespace(user_id=user_id))

    # Automation/system (no user) can toggle.
    result = _run(handler(call(None, {"enabled": False})))
    assert result["web_setup_enabled"] is False
    # Admin user can toggle back + remote.
    result = _run(handler(call(
        "u-admin", {"enabled": True, "remote": True})))
    assert result == {"web_setup_enabled": True,
                      "web_remote_access": True}
    # Non-admin user refused, setting unchanged.
    try:
        _run(handler(call("u-head", {"enabled": False})))
        raise AssertionError("should refuse")
    except Exception:
        pass
    assert m.web_setup_enabled is True
    # services.yaml + translations describe it.
    yaml_text = (_pkg_dir / "services.yaml").read_text()
    assert "set_web_setup:" in yaml_text
    translations = (_pkg_dir / "translations" / "en.json").read_text()
    assert "set_web_setup" in translations
    assert "web_setup_enabled" in translations
    assert "web_remote_access" in translations


def test_web_setup_switch_entities():
    # Stub the HA switch platform, then load switch.py for real.
    import importlib.util as _ilu
    for name in ("homeassistant.components",
                 "homeassistant.components.switch",
                 "homeassistant.helpers",
                 "homeassistant.helpers.entity_platform"):
        sys.modules.setdefault(name, types.ModuleType(name))

    class _Switch:
        hass = None

        def async_write_ha_state(self):
            self.writes = getattr(self, "writes", 0) + 1

    sys.modules["homeassistant.components.switch"].SwitchEntity = _Switch
    sys.modules["homeassistant.helpers.entity_platform"] \
        .AddEntitiesCallback = object
    spec = _ilu.spec_from_file_location(
        "meshtastic_locked_groups.switch", _pkg_dir / "switch.py")
    switch_mod = _ilu.module_from_spec(spec)
    spec.loader.exec_module(switch_mod)

    m = _manager()
    entry = SimpleNamespace(entry_id="e1")
    page = switch_mod.WebSetupSwitch(m, entry, remote=False)
    remote = switch_mod.WebSetupSwitch(m, entry, remote=True)
    assert page.is_on is True and remote.is_on is False
    assert page._attr_unique_id == "e1_web_setup_enabled"
    # Automation toggle (no user context) enforces + audits.
    _run(page.async_turn_off())
    assert page.is_on is False and m.web_setup_enabled is False
    assert m.web_access_allowed("127.0.0.1")[0] is False
    _run(remote.async_turn_on())
    assert remote.is_on is True and m.web_remote_access is True
    # State reflects changes from other surfaces via listener.
    _run(page.async_added_to_hass())
    page.hass = SimpleNamespace()
    _run(m.async_set_web_setup("u-admin", True, enabled=True))
    assert page.is_on is True and getattr(page, "writes", 0) >= 1
    # Non-admin user context refused.
    async def _get_user(user_id):
        return SimpleNamespace(is_admin=False)

    page.hass = SimpleNamespace(
        auth=SimpleNamespace(async_get_user=_get_user))
    page._context = SimpleNamespace(user_id="u-head")
    try:
        _run(page.async_turn_off())
        raise AssertionError("should refuse")
    except Exception:
        pass
    assert m.web_setup_enabled is True
    actions = [e["action"] for e in m.access.audit.entries]
    assert actions.count("set_web_setup") >= 3
