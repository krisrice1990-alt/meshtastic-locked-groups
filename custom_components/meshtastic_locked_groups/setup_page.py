"""Self-contained setup page.  No external assets, no CDN, no secrets.

The page itself holds nothing: every action posts to the integration,
which re-checks the logged-in user's role server-side.  Login is the
Home Assistant login (same origin token); public forms (apply,
forgot password/username) need no login and answer generically.
"""

from __future__ import annotations

SETUP_HTML = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Locked Groups setup</title>
<style>
body{font-family:system-ui,sans-serif;margin:0;background:#111;color:#eee}
main{max-width:760px;margin:0 auto;padding:20px}
section{background:#1c1c1c;border:1px solid #333;border-radius:10px;
padding:16px;margin:14px 0}
input,textarea,select,button{display:block;width:100%;margin:6px 0;
padding:10px;border-radius:8px;border:1px solid #444;background:#222;
color:#eee;box-sizing:border-box}
button{background:#2456a6;border:0;cursor:pointer}
pre{white-space:pre-wrap;word-break:break-word;background:#000;padding:10px;
border-radius:8px;max-height:320px;overflow:auto}
.hp{position:absolute;left:-9999px}
small{color:#aaa}
</style></head><body><main>
<h1>Locked Groups setup</h1>
<p><small>Heads run their own group here. Workers get chats in the app.
Nothing on this page works without the server checking your login.</small></p>

<section id="loginBox"><h2>Log in</h2>
<p>Log in to Home Assistant first, then come back to this page.</p>
<button onclick="location.href='/'">Open Home Assistant login</button>
<button onclick="loadMe()">I am logged in — load my setup</button>
<pre id="meOut"></pre></section>

<section><h2>Apply for a group</h2>
<input id="org" placeholder="Organization / club / department">
<input id="headName" placeholder="Head name">
<input id="headEmail" placeholder="Head email">
<input id="username" placeholder="Desired username">
<input id="room" placeholder="First chat room name (optional)">
<textarea id="proof" placeholder="Proof: official email or letter code"></textarea>
<input class="hp" id="website" tabindex="-1" autocomplete="off">
<button onclick="apply()">Send application</button>
<pre id="applyOut"></pre></section>

<section><h2>Forgot password / username</h2>
<input id="recoverId" placeholder="Email or username">
<button onclick="recover('password')">Email me a password reset link</button>
<button onclick="recover('username')">Email me my username</button>
<input id="resetToken" placeholder="Reset token from email">
<input id="newPassword" type="password" placeholder="New password">
<button onclick="resetPassword()">Set new password</button>
<pre id="recoverOut"></pre></section>

<section id="workBox" hidden><h2>My setup</h2>
<div id="actions"></div>
<pre id="workOut"></pre></section>
</main>
<script>
const API='/api/meshtastic_locked_groups';
let formToken='';
function refreshFormToken(){fetch(API+'/form_token').then(r=>r.json())
  .then(d=>formToken=d.token||'')}
refreshFormToken();
function token(){try{return JSON.parse(localStorage.getItem('hassTokens')).access_token}catch(e){return ''}}
async function post(path,body,auth){
  const h={'Content-Type':'application/json'};
  if(auth)h.Authorization='Bearer '+token();
  const r=await fetch(API+path,{method:'POST',headers:h,body:JSON.stringify(body)});
  return r.json().catch(()=>({error:'bad response'}));
}
function esc(x){return String(x==null?'':x).replace(/[&<>"']/g,
  c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
function show(id,data){document.getElementById(id).textContent=
  typeof data==='string'?data:JSON.stringify(data,null,2)}
async function apply(){
  show('applyOut',await post('/apply',{org_name:org.value,head_name:headName.value,
   head_email:headEmail.value,desired_username:username.value,room_name:room.value,
   proof:proof.value,website:website.value,form_token:formToken}));
  refreshFormToken();
}
async function recover(kind){
  show('recoverOut',await post('/recover',{kind:kind,identifier:recoverId.value,
   website:website.value,form_token:formToken}));
  refreshFormToken();
}
async function resetPassword(){
  show('recoverOut',await post('/reset_password',
   {token:resetToken.value,new_password:newPassword.value}));
}
async function act(action,extra){
  show('workOut',await post('/action',Object.assign({action:action},extra||{}),true));
  loadMe(false);
}
async function loadMe(scroll=true){
  const me=await post('/action',{action:'me'},true);
  show('meOut',me);
  if(me.error)return;
  document.getElementById('workBox').hidden=false;
  let h='';
  (me.groups||[]).forEach(g=>{
    h+='<p><b>'+esc(g.name)+'</b> ('+esc(g.kind)+', epoch '+g.epoch+', you: '+esc(g.my_role)+')</p>';
    (g.members||[]).forEach(m=>{h+='<small>#'+m.member_id+' '+esc(m.name)+
      ' ('+esc(m.role)+(m.revoked?', revoked':'')+')</small><br>'});
    if(g.my_role==='head'||g.my_role==='deputy'||me.is_admin){
      h+='<button onclick="act(\\'rotate\\',{group_tag:\\''+g.group_tag+'\\'})">Rotate lock</button>';
      h+='<button onclick="addMember(\\''+g.group_tag+'\\')">Add member</button>';
      h+='<button onclick="memberAction(\\''+g.group_tag+'\\',\\''+(me.is_admin?'admin':g.my_role)+'\\')">Member action</button>';
      h+='<button onclick="renameGroup(\\''+g.group_tag+'\\')">Rename</button>';
      h+='<button onclick="act(\\'audit\\',{body_id:\\''+g.body_id+'\\'})">Body audit log</button>';
    }
    if(g.my_role==='head'||me.is_admin){
      h+='<button onclick="createRoom(\\''+g.group_tag+'\\')">Create room in this body</button>';
      h+='<button onclick="deleteRoom(\\''+g.group_tag+'\\')">Delete room</button>';
    }
    if(g.kind==='private'){
      h+='<button onclick="act(\\'private_claim\\',{group_tag:\\''+g.group_tag+'\\'})">Get my private chat bundle</button>';
      h+='<button onclick="endPrivate(\\''+g.group_tag+'\\')">End private chat</button>';
    }
  });
  if(me.is_admin){
    h+='<button onclick="createGroup()">Create group / body</button>';
    h+='<button onclick="act(\\'applications\\')">Pending applications</button>';
    h+='<button onclick="decideApp()">Approve / reject application</button>';
    h+='<button onclick="act(\\'diagnostics\\')">Diagnostics</button>';
    h+='<button onclick="act(\\'audit\\')">Audit log</button>';
  }
  h+='<button onclick="setContact()">Set my username / email (username must match HA login; email needs verification)</button>';
  h+='<button onclick="verifyEmail()">Enter email verification token</button>';
  h+='<button onclick="act(\\'private_requests\\')">Private chat requests</button>';
  h+='<button onclick="privateReq()">Request private chat</button>';
  h+='<button onclick="privateRespond()">Accept / decline private request</button>';
  h+='<button onclick="blockUser()">Block user</button>';
  h+='<button onclick="act(\\'mfa_requests\\')">MFA reset requests</button>';
  h+='<button onclick="mfaAction()">MFA reset: request / head confirm / admin approve</button>';
  document.getElementById('actions').innerHTML=h;
}
function addMember(tag){const n=prompt('Member name');if(!n)return;
  const u=prompt('Their Home Assistant user id (optional)')||'';
  const e=prompt('Their email (optional)')||'';
  act('add_member',{group_tag:tag,name:n,user_id:u,email:e});}
function createRoom(tag){const n=prompt('Room name');if(n)
  act('create_room',{group_tag:tag,name:n});}
function privateReq(){const n=prompt('Username or email');if(n)
  act('private_request',{lookup:n});}
function createGroup(){const n=prompt('Group / body name');if(n)
  act('create_group',{name:n});}
function decideApp(){const id=prompt('Application id (from Pending applications)');
  if(!id)return;const a=confirm('Approve this application? Cancel = reject');
  const u=a?(prompt('Existing head HA user id (blank = create login)')||''):'';
  act('decide_application',{application_id:id,approve:a,head_user_id:u});}
function setContact(){const u=prompt('Username (must match your HA login)');if(u===null)return;
  const e=prompt('Email (a verification token will be emailed)');if(e===null)return;
  const d=prompt('Display name')||'';
  act('set_my_contact',{username:u,email:e,display_name:d});}
function verifyEmail(){const t=prompt('Verification token from email');if(t)
  act('verify_email',{token:t});}
function privateRespond(){const id=prompt('Request id (from Private chat requests)');
  if(!id)return;const a=confirm('Accept? Cancel = decline');
  act('private_respond',{request_id:id,accept:a});}
function blockUser(){const n=prompt('Username or email to block');if(n)
  act('block',{lookup:n});}
function endPrivate(tag){if(confirm('End this private chat for both sides?'))
  act('end_private',{group_tag:tag});}
function renameGroup(tag){const n=prompt('New name');if(n)
  act('rename',{group_tag:tag,name:n});}
function deleteRoom(tag){if(confirm('Delete this room? Members are revoked.'))
  act('delete_room',{group_tag:tag});}
function memberAction(tag,role){const id=prompt('Member id number');if(!id)return;
  // Offer only what the server allows this role: deputies remove
  // workers and claim their own bundle; role/reset/reissue are
  // head/admin only, so deputies are not offered dead buttons.
  const opts=(role==='deputy')?'remove (workers only), bundle (your own only)'
    :'remove, role, bundle, or reset';
  const a=prompt('Type: '+opts);if(!a)return;
  if(a==='remove')act('remove_member',{group_tag:tag,member_id:Number(id)});
  else if(a==='bundle'){
    const re=(role!=='deputy')&&confirm('Reissue if already shown? Cancel = first show only');
    act('provision',{group_tag:tag,member_id:Number(id),reissue:re});}
  else if(a==='reset'&&role!=='deputy')act('reset_worker_password',{group_tag:tag,member_id:Number(id)});
  else if(a==='role'&&role!=='deputy'){const r=prompt('Role: head, deputy, or worker');
    if(r)act('set_role',{group_tag:tag,member_id:Number(id),role:r});}
  else alert('Unknown or not allowed for your role');}
function mfaAction(){const stage=prompt('Type: request, head_confirm, or admin_approve');
  if(!stage)return;
  if(stage==='request')act('mfa_reset',{stage:'request'});
  else{const id=prompt('MFA request id (from MFA reset requests)');
    if(id)act('mfa_reset',{stage:stage,request_id:id});}}
</script></body></html>
"""
