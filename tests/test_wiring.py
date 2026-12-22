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
    # v0.3.0 had vol.Required(CONF_HISTORY_SIZE, CONF_NOTIFY_SERVICE,
    # CONF_PUBLIC_BASE_URL, default=...) which raises TypeError the
    # moment the config flow builds its schema.
    tree = ast.parse(_source("config_flow.py"))
    for node in ast.walk(tree):
        if (isinstance(node, ast.Call)
                and isinstance(node.func, ast.Attribute)
                and node.func.attr in ("Required", "Optional")):
            assert len(node.args) <= 2, ast.dump(node)


def test_dispatch_exposes_every_role_action():
    dispatch = _source("dispatch.py")
    for action in ("create_group", "reset_worker_password", "mfa_requests",
                   "private_requests", "decide_application", "audit"):
        assert f'action == "{action}"' in dispatch
    assert "private_requests_for(actor)" in dispatch


def test_relay_does_not_store_history_twice():
    init = _source("__init__.py")
    assert "store_history=False" in init
    # Rate limit runs before the account lookup, so a limit error
    # cannot confirm an account exists.
    body = init.split("async def async_private_request")[1]
    assert body.index("limiter.allow") < body.index("find_account")


def test_setup_page_wires_admin_head_and_private_actions():
    for action in ("create_group", "decide_application", "set_my_contact",
                   "private_respond", "block", "end_private", "mfa_reset",
                   "mfa_requests", "remove_member", "set_role", "provision",
                   "reset_worker_password", "rename", "delete_room", "audit"):
        assert action in SETUP_HTML, action
    # Group/member names are escaped before innerHTML (stored XSS via
    # a group name would otherwise run in an admin's browser).
    assert "esc(g.name)" in SETUP_HTML and "esc(m.name)" in SETUP_HTML
    # Deputies cannot create rooms server-side; the page must not
    # offer it to them.
    assert "g.my_role==='deputy'||me.is_admin){\n      h+='<button onclick=\"act(\\'rotate" in SETUP_HTML
    create_room_block = SETUP_HTML.split("Create room in this body")[0][-200:]
    assert "deputy" not in create_room_block


def test_provision_and_contact_guards_wired():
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
    # Contact verification actions exist and are manager-enforced.
    assert 'action == "verify_email"' in dispatch
    assert "async_set_my_contact" in dispatch
    assert "username must match your Home Assistant login" in init
    assert "verify_email_token" in init


def test_emergency_and_proxy_and_token_order_wired():
    init = _source("__init__.py")
    http = _source("http_views.py")
    config = _source("config_flow.py")
    # Verified flag reaches the rebroadcast; helper marks unverified.
    assert 'bool(record.get("verified"))' in init
    assert "fallback_rebroadcast(kind, text, name, verified)" in init
    # X-Forwarded-For only when trust_proxy configured.
    assert "trust_proxy" in http and "CONF_TRUST_PROXY" in config
    assert 'request.headers.get("X-Forwarded-For"' in http
    # Reset token consumed after password set succeeds.
    body = init.split("async def async_reset_password")[1]
    assert body.index("peek_token") < body.index("async_ha_set_password")
    assert body.index("async_ha_set_password") < body.index("consume_token")
    # Application approval creates login before the group.
    body = init.split("async def async_decide_application")[1]
    assert body.index("async_ha_create_login") < body.index(
        "async_create_group")
    assert "application_blocked" in init
    # MFA two-person guards.
    assert "actor == req.user_id" in init
    assert "head_confirmed_by == actor" in init


def test_setup_page_deputy_buttons_narrowed():
    assert "memberAction(" in SETUP_HTML and "g.my_role" in SETUP_HTML
    assert "role==='deputy'" in SETUP_HTML
    assert "verify_email" in SETUP_HTML
    assert "refreshFormToken" in SETUP_HTML


def _segment(source, start, end=None):
    body = source.split(start, 1)[1]
    return body.split(end, 1)[0] if end else body


def test_head_contact_takeover_chains_closed():
    init = _source("__init__.py")
    # Head/deputy add-member contact uses the verification helper,
    # never the old admin-or-head trusted flag.
    assert "add_member_contact_verification" in init
    assert "trusted = is_admin or" not in init
    assert "username_verified=trusted" not in init
    # Password-set aims only at the credential username for that
    # exact user_id, never the registry username.
    body = _segment(init, "async def async_ha_set_password",
                    "async def async_ha_disable_mfa")
    assert "async_ha_username(user_id)" in body
    assert "account.username" not in body
    assert "accounts.get" not in body
    # Application approval is main-admin only and its username
    # verifies only on HA-login match.
    body = _segment(init, "async def _async_decide_application_locked",
                    "# -- account recovery")
    assert "if not is_admin:" in body
    assert "add_member_contact_verification" in body
    assert "username_verified=True" not in body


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
    body = _segment(init, "async def async_private_respond",
                    "async def async_private_claim_bundle")
    assert body.index("claim_bundle") < body.index(
        "async_save_state()", body.index("claim_bundle"))


def test_deputy_cannot_add_self_and_contact_lock():
    init = _source("__init__.py")
    body = _segment(init, "async def _async_add_member_locked",
                    "async def async_provision_bundle")
    assert 'actor_role == "deputy"' in body
    assert "user_id == actor" in body
    assert "raise Unauthorized" in body
    # Contact registration serialized across add-member, application
    # approval, self-contact and email verification.
    assert init.count("async with self._contact_lock") >= 4


def test_verified_emergency_name_bound_to_node():
    init = _source("__init__.py")
    body = _segment(init, "async def _async_rebroadcast_fallback",
                    "async def _async_handle_transport")
    assert "authorized node" in body
    assert body.index("authorized node") < body.index("from_long_name")


def test_presence_check_in_and_relay_wiring():
    dispatch = _source("dispatch.py")
    init = _source("__init__.py")
    assert 'action == "check_in"' in dispatch
    assert "async_check_in(actor, source)" in dispatch
    # Chat relay is presence-gated in the one send path both the
    # mesh-uplink relay and the websocket send go through.
    body = _segment(init, "async def async_send_group_text",
                    "async def async_send_plain")
    assert "self.relay_needed(group, sender_member_id)" in body
    assert "relay_skipped_presence" in body
    # Control paths never ask presence: rotation always sends,
    # public/emergency always send.
    rotate = _segment(init, "async def async_rotate_group",
                      "# -- receiving")
    assert "relay_needed" not in rotate
    plain = _segment(init, "async def async_send_plain",
                     "async def async_rotate_group")
    assert "relay_needed" not in plain
    # Presence is memory-only and never in member-facing payloads.
    assert "self.presence = access_mod.PresenceTracker" in init
    me = _segment(init, "def me_payload", "def diagnostics")
    assert "presence" not in me and "last_seen" not in me
    # Check-in reply carries timing only, no other user's presence;
    # diagnostics expose a count, not identities.
    check = _segment(init, "async def async_check_in",
                     "def relay_needed")
    assert "interval_seconds" in check and "fresh_seconds" in check
    assert "self.audit" not in check
    assert '"presence_fresh": self.presence.fresh_count()' in init
    # Always-relay config option wired through flow + manager.
    assert "CONF_ALWAYS_RELAY" in _source("config_flow.py")
    assert "self.always_relay" in init
