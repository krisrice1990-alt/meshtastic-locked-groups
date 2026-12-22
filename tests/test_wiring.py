"""Regression tests for wiring defects found in the v0.3.0 audit.

config_flow/dispatch/__init__ import Home Assistant, so they cannot be
imported offline; these check the exact defect shapes in source/AST
plus the pure setup page.  Behavioural tests live in test_access.py.
"""
import ast
import sys
import types
from pathlib import Path

_root = Path(__file__).parents[1]
_pkg_dir = _root / "custom_components" / "meshtastic_locked_groups"
_pkg = types.ModuleType("meshtastic_locked_groups")
_pkg.__path__ = [str(_pkg_dir)]
sys.modules.setdefault("meshtastic_locked_groups", _pkg)

from meshtastic_locked_groups.setup_page import SETUP_HTML  # noqa: E402


def _source(name):
    return (_pkg_dir / name).read_text()


def test_config_flow_schema_markers_take_no_stray_positionals():
    # v0.3.0 had vol.Required(CONF_HISTORY_SIZE, <other conf>,
    # default=...) which raises TypeError the
    # moment the config flow builds its schema.
    tree = ast.parse(_source("config_flow.py"))
    for node in ast.walk(tree):
        if (isinstance(node, ast.Call)
                and isinstance(node.func, ast.Attribute)
                and node.func.attr in ("Required", "Optional")):
            assert len(node.args) <= 2, ast.dump(node)



def test_dispatch_exposes_offline_role_actions_only():
    dispatch = _source("dispatch.py")
    for action in ("me", "create_group", "create_room", "rename",
                   "delete_room", "add_member", "remove_member",
                   "set_role", "rotate", "provision", "diagnostics",
                   "audit", "create_private", "end_private",
                   "create_body", "set_body_channel",
                   "set_group_channel", "approve_body",
                   "reject_body", "suspend_body"):
        assert f'action == "{action}"' in dispatch, action
    for gone in ("set_my_contact", "verify_email", "applications",
                 "decide_application", "mfa_requests", "mfa_reset",
                 "private_request", "private_requests",
                 "private_respond", "private_claim", "block",
                 "reset_worker_password"):
        assert f'action == "{gone}"' not in dispatch, gone



def test_relay_does_not_store_history_twice():
    init = _source("__init__.py")
    assert "store_history=False" in init
    # Sealed HA history store stays; no read surface for it.
    assert "_async_append_history" in init
    assert "def history(" not in init



def test_setup_page_wires_admin_head_and_private_actions():
    for action in ("create_group", "create_private", "end_private",
                   "create_body", "set_body_channel",
                   "set_group_channel", "approve_body",
                   "reject_body", "suspend_body",
                   "Waiting for admin approval", "Channel",
                   "remove_member", "set_role", "provision",
                   "rename", "delete_room", "audit", "diagnostics"):
        assert action in SETUP_HTML, action
    for gone in ("decide_application", "set_my_contact",
                 "private_respond", "private_request", "private_claim",
                 "mfa_reset", "mfa_requests", "reset_worker_password",
                 "verify_email", "/apply\"", "/recover\"",
                 "/reset_password\"", "form_token"):
        assert gone not in SETUP_HTML, gone
    # Group/member names are escaped before innerHTML (stored XSS via
    # a group name would otherwise run in an admin's browser).
    assert "esc(g.name)" in SETUP_HTML and "esc(m.name)" in SETUP_HTML
    # Deputies cannot create rooms server-side; the page must not
    # offer it to them.
    assert "g.my_role==='deputy'||me.is_admin){\n      h+='<button onclick=\"act(\\'rotate" in SETUP_HTML
    create_room_block = SETUP_HTML.split("Create room in this body")[0][-200:]
    assert "deputy" not in create_room_block



def test_provision_guards_wired():
    dispatch = _source("dispatch.py")
    init = _source("__init__.py")
    # Provision goes through the shown-once manager gate, with reissue.
    assert "async_provision_bundle" in dispatch
    assert 'reissue=bool(data.get("reissue"))' in dispatch
    assert "provisioning_bundle(member)" not in dispatch
    assert "claim_bundle" in init
    # Deputy removes workers only; deputy add_member gets no bundle.
    assert 'actor_role == "deputy" and member.role != "worker"' in init
    assert "bundle not shown to deputy" in dispatch
    # No contact/email surface at all.
    assert "async_set_my_contact" not in init
    assert "verify_email" not in init



def test_emergency_wired_no_public_endpoints():
    init = _source("__init__.py")
    http = _source("http_views.py")
    # Plain channel routing: verified flag computed, unverified
    # emergency stays an unverified claim on its same slot.
    assert 'record["verified"] = verified' in init
    assert "plain_channel_wire(kind, text, name, verified)" in init
    assert "_async_handle_plain" in init
    # No public forms, no proxy trust, no token endpoints.
    for gone in ("PublicFormView", "FormTokenView", "trust_proxy",
                 "X-Forwarded-For", "/apply\"", "/recover\"",
                 "/reset_password\"", "form_token"):
        assert gone not in http, gone
    assert "requires_auth = True" in http  # action endpoint
    assert "SetupPageView(), ActionView()" in http



def test_setup_page_deputy_buttons_narrowed():
    assert "memberAction(" in SETUP_HTML and "g.my_role" in SETUP_HTML
    assert "role==='deputy'" in SETUP_HTML
    assert "createPrivate" in SETUP_HTML



def _segment(source, start, end=None):
    body = source.split(start, 1)[1]
    return body.split(end, 1)[0] if end else body


def test_no_account_contact_machinery_left():
    init = _source("__init__.py")
    for gone in ("add_member_contact_verification", "account_conflict",
                 "upsert_account", "async_ha_create_login",
                 "async_ha_set_password", "async_ha_disable_mfa",
                 "async_send_email", "find_account",
                 "async_decide_application", "async_submit_application"):
        assert gone not in init, gone
    # add_member takes no email/username contact at all.
    body = _segment(init, "async def async_add_member",
                    "async def async_provision_bundle")
    assert "email" not in body and "username" not in body


def test_bundle_claim_saved_after_claim_every_path():
    init = _source("__init__.py")
    dispatch = _source("dispatch.py")
    # Every claim_bundle call site must save state after the claim
    # before returning, so shown-once survives a restart.
    for source, name in ((init, "__init__"), (dispatch, "dispatch")):
        pos = 0
        while True:
            idx = source.find(".claim_bundle(", pos)
            if idx < 0:
                break
            window = source[idx:idx + 900]
            assert "async_save_state()" in window, (name, idx)
            pos = idx + 1
    # The three paths the re-audit named, explicitly:
    body = _segment(dispatch, 'action == "add_member"',
                    'action == "remove_member"')
    assert body.index("claim_bundle") < body.index(
        "async_save_state()", body.index("claim_bundle"))
    body = _segment(init, "async def add_member_service",
                    "async def revoke_member_service")
    assert body.index("claim_bundle") < body.index(
        "async_save_state()", body.index("claim_bundle"))
    # create_private returns no bundle; provisioning is the
    # shown-once provision path above, offline.
    body = _segment(init, "async def async_create_private",
                    "async def async_end_private")
    assert "claim_bundle" not in body
    assert "exactly two members" in body



def test_deputy_cannot_add_self():
    init = _source("__init__.py")
    body = _segment(init, "async def _async_add_member_locked",
                    "async def async_provision_bundle")
    assert 'actor_role == "deputy"' in body
    assert "user_id == actor" in body
    assert "raise Unauthorized" in body


def test_verified_emergency_name_bound_to_node():
    init = _source("__init__.py")
    body = _segment(init, "async def _async_handle_plain",
                    "async def _async_handle_transport")
    assert "authorized node" in body
    assert body.index("authorized node") < body.index("from_long_name")



def test_no_internet_surface_relay_always_mesh_only():
    # Kris hard scope: offline, app<->integration over Meshtastic
    # only, no internet, Starlink backup backhaul only.  No
    # websocket module, no presence, no history read, no login.
    assert not (_pkg_dir / "websocket_api.py").exists()
    for name in ("__init__.py", "dispatch.py", "access.py",
                 "const.py", "config_flow.py", "http_views.py",
                 "setup_page.py", "models.py"):
        source = _source(name)
        for gone in ("check_in", "PresenceTracker", "always_relay",
                     "relay_needed", "websocket_api",
                     "async_register_websocket", "my_groups",
                     "loadHistory", "notify_service",
                     "public_base_url", "trust_proxy"):
            assert gone not in source, (name, gone)
    init = _source("__init__.py")
    assert "def history(" not in init
    body = _segment(init, "async def async_send_group_text",
                    "async def async_send_plain")
    assert "seal_downlink_parts" in body
    assert "signing_private_key" in body
    diag = _segment(init, "def diagnostics", "# -- sending")
    assert "signing_private" not in diag
    assert "signing_key_fingerprint" in diag
    assert "setup_checks" in diag
    me = _segment(init, "def me_payload", "def diagnostics")
    assert "signing_private" not in me
    assert "account" not in me
    assert "server_public_key" in me
    assert "signing_private" not in SETUP_HTML
    assert "setupCheck" in SETUP_HTML
    manifest = _source("manifest.json")
    assert "websocket_api" not in manifest
    # Every bundle claim passes the server public key.
    for name in ("__init__.py", "dispatch.py"):
        source = _source(name)
        pos = 0
        while True:
            idx = source.find(".claim_bundle(", pos)
            if idx < 0:
                break
            assert "server_public_key" in source[idx:idx + 300], name
            pos = idx + 1
