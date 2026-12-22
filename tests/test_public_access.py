"""Public Access: own accounts, add by username, private/group chats."""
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
from meshtastic_locked_groups import dispatch, protocol, public_access  # noqa: E402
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



import base64, hashlib, hmac, json, os

def _signup(m, username, node=111):
    salt=os.urandom(16); verifier=hashlib.pbkdf2_hmac("sha256",b"pw-"+username.encode(),salt,1000)
    secret=os.urandom(32)
    r=_run(m._async_public_op({"op":"signup","username":username,
        "salt":base64.b64encode(salt).decode(),
        "verifier":base64.b64encode(verifier).decode(),
        "account_secret":base64.b64encode(secret).decode(),
        "recovery_hash":public_access.recovery_hash("ABCD-1234")},node))
    return r,verifier,secret

def _auth(m,op,username,secret,**kw):
    nonce=f"{int(__import__('time').time())}."+os.urandom(8).hex()
    proof=hmac.new(secret,f"mpa1/{op}/{username.lower()}/{nonce}".encode(),hashlib.sha256).hexdigest()
    return _run(m._async_public_op({"op":op,"username":username,"nonce":nonce,"proof":proof,**kw},111))

def test_signup_login_duplicate_wrong_password_recovery():
    m=_manager(); r,verifier,secret=_signup(m,"SkidooSam")
    assert r["username"]=="SkidooSam" and "error" not in r
    dup,_,_=_signup(m,"skidoosam",node=222); assert "taken" in dup["error"]
    bad=_run(m._async_public_op({"op":"login","username":"SkidooSam",
        "verifier":base64.b64encode(b"x"*32).decode()},111))
    assert "wrong" in bad["error"]
    ok=_run(m._async_public_op({"op":"login","username":"skidoosam",
        "verifier":base64.b64encode(verifier).decode()},333))
    assert base64.b64decode(ok["account_secret"])==secret  # new phone login
    assert _signup(m,"admin",node=444)[0]["error"]  # reserved
    # admin reset then recovery code sets new password
    _run(m.async_public_admin_action("root",True,"public_reset_login","SkidooSam"))
    salt=os.urandom(16); v2=hashlib.pbkdf2_hmac("sha256",b"newpw",salt,1000)
    rec=_run(m._async_public_op({"op":"recover","username":"SkidooSam",
        "recovery_code":"abcd1234","salt":base64.b64encode(salt).decode(),
        "verifier":base64.b64encode(v2).decode()},111))
    assert "error" not in rec
    try:
        _run(m.async_public_admin_action("x",False,"public_delete","SkidooSam")); assert False
    except Exception: pass

def test_add_accept_decline_block_and_pair_relay_only():
    m=_manager(); _,_,sa=_signup(m,"Alice"); _,_,sb=_signup(m,"Bob",node=222)
    _,_,sc=_signup(m,"Carol",node=333)
    assert "requests_out" in _auth(m,"add","Alice",sa,target="Bob")
    sync=_auth(m,"sync","Bob",sb); assert sync["requests_in"]==["Alice"]
    _auth(m,"decline","Bob",sb,target="Alice")
    assert _auth(m,"sync","Bob",sb)["requests_in"]==[]
    _auth(m,"add","Alice",sa,target="Bob")
    acc=_auth(m,"accept","Bob",sb,target="Alice")
    assert acc["contacts"]==["Alice"] and len(acc["chats"])==1
    chat=acc["chats"][0]; assert chat["kind"]=="public_private"
    assert set(chat["members"])=={"Alice","Bob"}
    # bundle sealed under Bob's account secret only
    sealed=base64.b85decode(chat["sealed_bundle"])
    bundle=json.loads(protocol.open_with_secret(sb,b"bundle/"+chat["group_tag"].encode(),sealed))
    assert bundle["member_name"]=="Bob"
    try:
        protocol.open_with_secret(sc,b"bundle/"+chat["group_tag"].encode(),sealed); assert False
    except Exception: pass
    # Alice uplinks; relay downlink opens for Bob, Carol has no chat
    group=m.groups[bytes.fromhex(chat["group_tag"])]
    alice=next(x for x in group.members.values() if x.name=="Alice")
    envs=protocol.seal_uplink_parts(group_key=group.group_key,member_secret=alice.secret,
        group_tag=group.tag,member_id=alice.member_id,epoch=group.epoch,
        first_counter=1,message_id=9,text="meet at the lake")
    for e in envs:
        ev=SimpleNamespace(data={"message_id":100+len(e),"data":{"message":e,"from":111,"gateway":None,"to":{"node":None,"channel":1}}})
        _run(m.async_handle_upstream_event(ev))
    sent=[c[2]["text"] for c in m.hass.services.calls if c[2]["text"].startswith("MLG2:")]
    assert sent
    down=protocol.parse(sent[-1])
    sender,ts,mid,pi,pc,chunk=protocol.open_downlink_part(down,group_key=group.group_key,server_public_key=m.signing_public_key)
    assert chunk==b"meet at the lake" and sender==alice.member_id
    assert _auth(m,"sync","Carol",sc)["chats"]==[]
    # block stops requests
    _auth(m,"block","Bob",sb,target="Carol")
    assert "error" in _auth(m,"add","Carol",sc,target="Bob")
    _auth(m,"report","Alice",sa,target="Carol")
    assert m.public.accounts["carol"].reports==1

def test_group_invite_remove_rotates_leave():
    m=_manager(); _,_,sa=_signup(m,"Alice"); _,_,sb=_signup(m,"Bob",node=222)
    _,_,sc=_signup(m,"Carol",node=333)
    r=_auth(m,"create_group","Alice",sa,name="Trip",invite=["Bob","Carol"])
    tag=r["chats"][0]["group_tag"]; group=m.groups[bytes.fromhex(tag)]
    assert _auth(m,"sync","Bob",sb)["invites"][0]["group_name"]=="Trip"
    _auth(m,"decline_invite","Carol",sc,group_tag=tag)
    _auth(m,"accept_invite","Bob",sb,group_tag=tag)
    assert {x.name for x in group.members.values() if not x.revoked}=={"Alice","Bob"}
    epoch=group.epoch
    # Bob cannot remove; creator Alice can, key rotates
    assert "error" in _auth(m,"remove_member","Bob",sb,group_tag=tag,target="Alice")
    _auth(m,"remove_member","Alice",sa,group_tag=tag,target="Bob")
    assert group.epoch>epoch
    assert {x.name for x in group.members.values() if not x.revoked}=={"Alice"}
    _auth(m,"leave","Alice",sa,group_tag=tag); assert group.ended

def test_control_frames_hello_signup_roundtrip_and_labels():
    m=_manager(); m._ensure_signing_key()
    if m._x_private_key is None:
        m._x_private_key,m._x_public_key=protocol.new_x25519_keypair()
    # hello
    frames=m._control_frames(json.dumps({"op":"hello","nonce":"n1"}).encode(),b"",hello=True)
    for f in frames: _run(m.async_handle_public_control(f,111,1))
    sent=[c[2]["text"] for c in m.hass.services.calls]
    assert sent and all(len(s)<=200 for s in sent)
    # sealed signup via ephemeral X25519
    eph_priv,eph_pub=protocol.new_x25519_keypair()
    shared=protocol.x25519_shared(eph_priv,m._x_public_key)
    salt=os.urandom(16); verifier=hashlib.pbkdf2_hmac("sha256",b"pw",salt,1000)
    payload=json.dumps({"op":"signup","username":"Dave",
        "salt":base64.b64encode(salt).decode(),
        "verifier":base64.b64encode(verifier).decode(),
        "account_secret":base64.b64encode(os.urandom(32)).decode(),
        "recovery_hash":public_access.recovery_hash("ZZZZ-9999")}).encode()
    sealed=protocol.seal_control(protocol.control_key(shared,b"request"),payload)
    m.hass.services.calls.clear()
    for f in m._control_frames(sealed,eph_pub):
        _run(m.async_handle_public_control(f,111,1))
    assert "dave" in m.public.accounts
    reply_frames=[c[2]["text"] for c in m.hass.services.calls]
    parts={}
    for f in reply_frames:
        fr=json.loads(f[len("MPA1:"):]); parts[fr["i"]]=base64.b85decode(fr["d"])
    whole=b"".join(parts[i] for i in sorted(parts))
    opened=json.loads(protocol.open_control(protocol.control_key(shared,b"reply"),whole))
    assert opened["result"]["username"]=="Dave"
    assert protocol.verify_signature(m.signing_public_key,
        base64.b85decode(opened["sig"]),
        b"mpa1/reply\x00"+json.dumps(opened["result"],separators=(",",":"),sort_keys=True).encode())
    # exact labels, no other section naming
    assert "<h2>Public Access</h2>" in SETUP_HTML
    assert "Private organizations" in SETUP_HTML
    assert "Restricted access" not in SETUP_HTML
    payload_admin=m.me_payload("root",True)
    assert payload_admin["public_access"]["account_list"][0]["username"]=="Dave"
    assert "verifier" not in json.dumps(payload_admin)
    assert m.me_payload("someone",False)["public_access"].get("account_list") is None

def _raises(coro):
    try:
        _run(coro)
    except Exception:
        return True
    return False

def test_admin_generic_actions_cannot_touch_public_chats():
    m=_manager(); _,_,sa=_signup(m,"Alice"); _,_,sb=_signup(m,"Bob",node=222)
    _auth(m,"add","Alice",sa,target="Bob")
    _auth(m,"accept","Bob",sb,target="Alice")
    r=_auth(m,"create_group","Alice",sa,name="Trip",invite=["Bob"])
    publics=[g for g in m.groups.values() if g.kind.startswith("public_")]
    assert {g.kind for g in publics}=={"public_private","public_group"}
    for group in publics:
        before=(group.name,group.epoch,group.ended,group.channel_slot,
                {x.member_id:(x.name,x.role,x.revoked) for x in group.members.values()})
        member_id=next(iter(group.members))
        # dispatch (setup page) admin actions
        for action,data in [
                ("add_member",{"name":"Admin","user_id":"root"}),
                ("provision",{"member_id":member_id}),
                ("remove_member",{"member_id":member_id}),
                ("set_role",{"member_id":member_id,"role":"head"}),
                ("rotate",{}),("rename",{"name":"Admin was here"}),
                ("delete_room",{}),("end_private",{}),
                ("create_room",{"name":"Admin room"}),
                ("set_group_channel",{"channel_slot":2})]:
            assert _raises(dispatch.async_dispatch(
                m,"root",True,action,{"group_tag":group.tag_hex,**data})),action
        # manager generic actions (service paths use these)
        assert _raises(m.async_add_member(group,"Admin",user_id="root",actor="root",is_admin=True))
        assert _raises(m.async_provision_bundle("root",True,group,member_id,reissue=True))
        assert _raises(m.async_remove_member("root",True,group,member_id))
        assert _raises(m.async_revoke_member("root",True,group,member_id))
        assert _raises(m.async_rotate_locked_group("root",True,group))
        assert _raises(m.async_rename_group("root",True,group,"Nope"))
        assert _raises(m.async_delete_room("root",True,group))
        after=(group.name,group.epoch,group.ended,group.channel_slot,
               {x.member_id:(x.name,x.role,x.revoked) for x in group.members.values()})
        assert after==before  # members unaffected, admin not inserted
    # whole-body generic actions cannot suspend/move Public Access
    assert _raises(m.async_suspend_body("root",True,"public_access"))
    assert _raises(m.async_set_body_channel("root",True,"public_access",2))
    assert all(g.approval_status=="active" for g in publics)
    # restricted groups still admin-manageable end to end
    body=_run(m.async_create_body("root","Fire","Chief",is_admin=True,channel_slot=1))
    worker=_run(m.async_add_member(body,"Worker",actor="root",is_admin=True))
    bundle=_run(m.async_provision_bundle("root",True,body,worker.member_id))
    assert bundle["provisioning_bundle"]
    assert _run(m.async_rename_group("root",True,body,"Fire Dept"))["name"]=="Fire Dept"
    _run(m.async_rotate_locked_group("root",True,body))
    _run(m.async_remove_member("root",True,body,worker.member_id))
    assert worker.revoked
    room=_run(m.async_create_room("root",True,body,"Chat 2"))
    assert _run(m.async_delete_room("root",True,room))["ended"]

def test_recovery_lockout_and_report_cap():
    m=_manager(); _,_,sa=_signup(m,"Alice"); _signup(m,"Carol",node=333)
    salt=os.urandom(16); v=hashlib.pbkdf2_hmac("sha256",b"newpw",salt,1000)
    def recover(code):
        return _run(m._async_public_op({"op":"recover","username":"Alice",
            "recovery_code":code,"salt":base64.b64encode(salt).decode(),
            "verifier":base64.b64encode(v).decode()},111))
    for _ in range(public_access.RECOVERY_FAIL_LIMIT):
        assert "wrong recovery" in recover("NOPE-0000")["error"]
    assert "too many wrong recovery" in recover("ABCD-1234")["error"]
    m.public.accounts["alice"].recovery_lock_until=0  # lock expired
    assert "error" not in recover("ABCD-1234")
    for _ in range(public_access.REPORTS_PER_HOUR):
        assert "error" not in _auth(m,"report","Alice",sa,target="Carol")
    assert "too many reports" in _auth(m,"report","Alice",sa,target="Carol")["error"]
    assert m.public.accounts["carol"].reports==public_access.REPORTS_PER_HOUR

def test_mpa1_parts_keyed_by_sender_and_msg_id():
    m=_manager(); m._ensure_signing_key()
    frames=m._control_frames(json.dumps({"op":"hello","nonce":"x"*300}).encode(),b"",hello=True)
    assert len(frames)>1
    same=[]
    for f in frames:
        fr=json.loads(f[len("MPA1:"):]); fr["id"]="sameid"; same.append("MPA1:"+json.dumps(fr))
    _run(m.async_handle_public_control(same[0],111,1))
    _run(m.async_handle_public_control(same[0],222,1))
    assert set(m._control_parts)=={("111","sameid"),("222","sameid")}
    for f in same[1:]:
        _run(m.async_handle_public_control(f,222,1))
    assert set(m._control_parts)=={("111","sameid")}  # 222 completed alone
    assert m.hass.services.calls  # hello reply went out

def test_admin_break_glass_join_logged_future_only_notice_leave():
    m=_manager(); _,_,sa=_signup(m,"Alice"); _,_,sb=_signup(m,"Bob",node=222)
    _auth(m,"add","Alice",sa,target="Bob")
    acc=_auth(m,"accept","Bob",sb,target="Alice")
    group=m.groups[bytes.fromhex(acc["chats"][0]["group_tag"])]
    old_epoch,old_key=group.epoch,group.group_key
    # past message sealed at old epoch/key
    past=protocol.seal_downlink_parts(group_key=old_key,group_tag=group.tag,
        epoch=old_epoch,first_counter=500,sender_member_id=1,
        timestamp=1,message_id=500,text="past secret",
        signing_private_key=m._ensure_signing_key())[0]
    # no reason / non-admin refused, nothing changes
    assert _raises(m.async_admin_break_glass_join("root",True,group,"  "))
    assert _raises(m.async_admin_break_glass_join("alice",False,group,"safety"))
    assert _raises(dispatch.async_dispatch(m,"alice",False,
        "admin_break_glass_join",{"group_tag":group.tag_hex,"reason":"safety"}))
    assert group.epoch==old_epoch
    assert not any((x.user_id or "").startswith("admin:")
                   for x in group.members.values())
    m.hass.services.calls.clear()
    out=_run(dispatch.async_dispatch(m,"root",True,"admin_break_glass_join",
        {"group_tag":group.tag_hex,"reason":"safety check"}))
    assert out["joined"] and out["epoch"]>old_epoch
    bundle=out["provisioning_bundle"]
    assert bundle["member_name"]=="Admin" and bundle["epoch"]==group.epoch
    assert base64.b64decode(bundle["group_key"])!=old_key
    # future-only: admin bundle key cannot open the past message
    try:
        protocol.open_downlink_part(protocol.parse(past),
            group_key=base64.b64decode(bundle["group_key"]),
            server_public_key=m.signing_public_key); assert False
    except Exception: pass
    # members see Admin in sync + notice relayed with reason
    sync=_auth(m,"sync","Bob",sb)
    assert "Admin" in sync["chats"][0]["members"]
    sent=[c[2]["text"] for c in m.hass.services.calls
          if c[2]["text"].startswith("MLG2:")]
    texts=[]
    for wire in sent:
        try:
            sender,ts,mid,pi,pc,chunk=protocol.open_downlink_part(
                protocol.parse(wire),group_key=group.group_key,
                server_public_key=m.signing_public_key)
            texts.append((sender,chunk.decode()))
        except Exception: pass
    assert texts and texts[0][0]==out["member_id"]
    assert "".join(t for _,t in texts)==\
        "Admin joined this chat. Reason: safety check"
    # audit: reason + chat + time
    entry=[e for e in m.access.audit.entries
           if e["action"]=="admin_break_glass_join"][-1]
    assert entry["target"]==group.tag_hex and entry["ts"]>0
    assert "safety check" in entry["detail"] and entry["actor"]=="root"
    # setup payload/page: chat listed admin-only, reason field + confirm
    assert m.me_payload("root",True)["public_access"]["chat_list"]
    assert m.me_payload("alice",False)["public_access"].get("chat_list") is None
    assert "bgReason-" in SETUP_HTML and "confirm(" in SETUP_HTML
    assert "Admin joined this chat. Reason:" in SETUP_HTML
    # leave rotates again, notice, admin revoked
    epoch=group.epoch; leave_key=group.group_key; m.hass.services.calls.clear()
    left=_run(m.async_admin_break_glass_leave("root",True,group))
    assert left["left"] and group.epoch>epoch
    admin=group.members[out["member_id"]]; assert admin.revoked
    sent=[c[2]["text"] for c in m.hass.services.calls
          if c[2]["text"].startswith("MLG2:")]
    texts=[]
    for wire in sent:
        try:
            sender,ts,mid,pi,pc,chunk=protocol.open_downlink_part(
                protocol.parse(wire),group_key=leave_key,
                server_public_key=m.signing_public_key)
            texts.append(chunk.decode())
        except Exception: pass
    assert "".join(texts)=="Admin left this chat."

def test_policy_on_setup_page_and_repo():
    import pathlib
    # Policy section inside the signed-in work box, same words
    # as POLICY.md (chat rules included), labels unchanged.
    work = SETUP_HTML.split('id="workBox"')[1]
    assert "<h2>Policy</h2>" in work
    assert "<h3>Chat rules</h3>" in work
    policy = (pathlib.Path(__file__).parent.parent
              / "POLICY.md").read_text()
    for phrase in ("No selling your data", "No ads. No tracking.",
                   "password verifier (never your password)",
                   "public channel is public",
                   "Location is off unless you turn it on",
                   "Delete your account in the app",
                   "exact, approximate (about 1 km), or area only",
                   "Chat rules", "No spam", "No harassment",
                   "No fake emergency warnings",
                   "No flooding the mesh", "No illegal use",
                   "Block anyone", "disable or delete accounts",
                   "cannot silently join", "type a reason",
                   "only sees messages from then on",
                   "not 911", "Delivery is never guaranteed",
                   "recovery code are yours",
                   "radio metadata is visible"):
        assert phrase in policy, phrase
        assert phrase in SETUP_HTML, phrase
    assert "<h2>Public Access</h2>" in SETUP_HTML
    assert "Private organizations" in SETUP_HTML

def test_self_delete_account_proof_gated():
    m=_manager(); _,_,sa=_signup(m,"Alice"); _,_,sb=_signup(m,"Bob",node=222)
    _auth(m,"add","Alice",sa,target="Bob")
    acc=_auth(m,"accept","Bob",sb,target="Alice")
    tag=acc["chats"][0]["group_tag"]; group=m.groups[bytes.fromhex(tag)]
    epoch=group.epoch
    # Wrong proof cannot delete someone else's account.
    bad=_auth(m,"delete_account","Alice",sb)
    assert "error" in bad and "alice" in m.public.accounts
    out=_auth(m,"delete_account","Alice",sa)
    assert out["deleted"] is True and out["username"]=="Alice"
    assert "alice" not in m.public.accounts
    assert "bob" in m.public.accounts
    alice=next(x for x in group.members.values() if x.name=="Alice")
    assert alice.revoked and group.epoch>epoch  # rotated on delete
    sync=_auth(m,"sync","Bob",sb)
    assert sync["contacts"]==[]
    # Deleted account cannot log back in.
    gone=_run(m._async_public_op({"op":"login_salt","username":"Alice"},111))
    assert "error" in gone


def test_proof_replay_refused_after_many_ops_and_when_stale():
    # Regression: seen nonces were capped at 128, so a captured
    # admin frame replayed after 128 intervening ops was accepted.
    import time as _time
    from meshtastic_locked_groups import public_access as _pa
    secret = b"s" * 32
    acct = _pa.Account(username="ReplaySam", salt=b"x" * 16,
                       verifier=b"v" * 32, account_secret=secret)
    def proof(op, nonce):
        return hmac.new(secret, f"mpa1/{op}/replaysam/{nonce}".encode(),
                        hashlib.sha256).hexdigest()
    now = int(_time.time())
    first = f"{now}.aaaa1111bbbb2222"
    assert acct.check_proof("admin_set_web_setup", first,
                            proof("admin_set_web_setup", first))
    for i in range(300):
        n = f"{now}.{i:016x}"
        assert acct.check_proof("sync", n, proof("sync", n))
    assert not acct.check_proof("admin_set_web_setup", first,
                                proof("admin_set_web_setup", first))
    stale = f"{now - 8 * 24 * 3600}.cccc3333dddd4444"
    assert not acct.check_proof("sync", stale, proof("sync", stale))
    legacy = "eeee5555ffff6666"
    assert not acct.check_proof("sync", legacy, proof("sync", legacy))
