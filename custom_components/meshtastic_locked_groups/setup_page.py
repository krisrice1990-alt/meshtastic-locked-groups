"""Self-contained setup page.  No external assets, no CDN, no secrets.

Local management only, offline scope: nothing here is an internet
service.  Two sections: Public Access and the locked section
(small label: Private organizations).  The page itself holds
nothing: every action posts to the integration, which re-checks
the logged-in admin/head's role server-side.  Login is the Home
Assistant login (same origin token).  Public Access accounts are
made by people themselves in the app over the mesh; this page
only lists them for the admin (no passwords, no message content).
Locked members are provisioned offline: bundle shown once here,
pasted into the app, mesh only.
"""

from __future__ import annotations

SETUP_HTML = """<!doctype html>
<html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>Public Access / Private organizations setup</title>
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
small{color:#aaa}
</style></head><body><main>
<h1>Setup</h1>
<p><small>Local setup only, and optional: admin/head setup also
works in the app over the mesh. Messages travel over the Meshtastic
mesh only, never the internet. Nothing on this page works without
HA checking your login.</small></p>

<section id="loginBox"><h2>Log in</h2>
<p>Log in to Home Assistant first, then come back to this page.</p>
<button onclick="location.href='/'">Open Home Assistant login</button>
<button onclick="loadMe()">I am logged in — load my setup</button>
<pre id="meOut"></pre></section>

<section id="workBox" hidden><h2>Public Access</h2>
<div id="publicActions"></div>
<h2>Locked groups</h2><p><small>Private organizations</small></p>
<div id="actions"></div>
<h2>Admin/head setup in the app over mesh</h2>
<div id="meshAdmin"></div>
<h2>Web setup page settings (admin)</h2>
<div id="webSettings"></div>
<pre id="workOut"></pre>
<h2>Emoji shortcodes</h2>
<p>Messages travel in short form and show as emoji in the app: :smile: 😀 · :laugh: 😂 · :heart: ❤️ · :thumbsup: 👍 · :fire: 🔥 · :snow: ❄️ · :check: ✅ · :warning: ⚠️ · :pin: 📍 · :home: 🏠 · :car: 🚗 · :sled: 🛷 · :fish: 🐟 · :deer: 🦌 · :rain: 🌧️ · :sun: ☀️. Unknown codes stay text; \\:smile: sends a literal :smile:.</p>
<h2>Policy</h2>
<p>Plain words. This policy covers Public Access, locked groups, the public channel, and the emergency channel, in the app and on the setup web page.</p>
<h3>Privacy</h3>
<p>- No selling your data. No ads. No tracking.</p>
<p>- What is stored: your username, a password verifier (never your password), the chats you joined, and sealed message history in Home Assistant.</p>
<p>- Private and locked messages are locked on the mesh. The admin does not read them as part of running the network.</p>
<p>- The public channel is public. Anybody in range with a Meshtastic radio can read it. Do not put private things there.</p>
<p>- Location is off unless you turn it on or attach it to a message. When you attach it, you choose exact, approximate (about 1 km), or area only (about 11 km).</p>
<p>- Delete your account in the app (Delete my account) and your account stops working right away; nobody has to approve it. A backup of the deleted account/chat is kept on the Home Assistant computer (kept 30 days, then auto-purged with its keys and sealed history) so the admin can restore an accidental delete, or purge the backup and its sealed history for good. Messages other people already received stay on their phones.</p>
<h3>Chat rules</h3>
<p>- No spam. No harassment. No impersonating other people.</p>
<p>- No fake emergency warnings.</p>
<p>- No flooding the mesh. The mesh is shared and slow; keep messages short and do not send the same thing over and over.</p>
<p>- No illegal use.</p>
<p>- Block anyone who bothers you. Report rule-breaking to the admin.</p>
<p>- The admin can disable or delete accounts that break these rules.</p>
<h3>Admin access</h3>
<p>- The admin cannot silently join a private chat.</p>
<p>- If the admin needs to join a private chat, they must type a reason. It is logged, members see that the admin joined and the reason, and the admin only sees messages from then on, not past messages.</p>
<p>- Admin/head setup can be done in the app over the mesh. A Public Access account alone grants no role: the admin/head gives a one-time claim code (expires in 15 minutes, works once), the person claims it in the app, and the role is bound on the server to that account. Head/deputy roles cover their own body only. Bindings expire and can be revoked. No Home Assistant password ever travels over the mesh, and the web setup page stays local and optional.</p>
<h3>Emergency channel</h3>
<p>- The emergency channel is not 911. It does not replace calling emergency services.</p>
<p>- Delivery is never guaranteed. A message may be delayed, lost, or never seen.</p>
<h3>Your account</h3>
<p>- Your password and recovery code are yours to keep safe. Nobody running this network can see your password.</p>
<p>- If you lose both your password and your recovery code, your account cannot be recovered.</p>
<h3>Honest limits</h3>
<p>- Mesh range and delivery are not guaranteed. Radios, hills, weather, and a busy mesh all affect it.</p>
<p>- Even when a message is locked, radio metadata is visible: that a radio sent something, and roughly when. Locked hides the words, not the sending.</p>
<p>- This software is provided as-is, with no warranty.</p>
<p>- Location is shared only when you tap share, and a shared location expires after an hour. SOS is not 911.</p>
</section>
</main>
<script>
const API='/api/meshtastic_locked_groups';
function token(){try{return JSON.parse(localStorage.getItem('hassTokens')).access_token}catch(e){return ''}}
async function post(path,body,auth){
  const h={'Content-Type':'application/json'};
  if(auth)h.Authorization='Bearer '+token();
  const r=await fetch(API+path,{method:'POST',headers:h,body:JSON.stringify(body)});
  return r.json().catch(()=>({error:'bad response'}));
}
function esc(x){return String(x==null?'':x).replace(/[&<>"']/g,
  c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]))}
// Deleting a chat or removing/deleting a person always asks
// TWICE: two separate confirms, the second one clear it is
// permanent. Cancel at either step deletes nothing.
function confirmTwice(first,second){
  if(!confirm(first))return false;
  return confirm(second+'\\n\\nThis is permanent and cannot be undone.');}
function show(id,data){document.getElementById(id).textContent=
  typeof data==='string'?data:JSON.stringify(data,null,2)}
async function act(action,extra){
  show('workOut',await post('/action',Object.assign({action:action},extra||{}),true));
  loadMe(false);
}
async function loadMe(scroll=true){
  const me=await post('/action',{action:'me'},true);
  show('meOut',me);
  if(me.error)return;
  window._plainRelay=me.plain_channel_relay;
  window._isAdmin=!!me.is_admin;
  document.getElementById('workBox').hidden=false;
  let ph='';
  const pa=me.public_access||{};
  ph+='<p><small>'+(pa.accounts||0)+' account(s) · '+(pa.private_chats||0)+' private chat(s) · '+(pa.group_chats||0)+' group chat(s)<br>Public channel slot '+pa.public_channel_slot+' · Emergency channel slot '+pa.emergency_channel_slot+' · Transport slot '+pa.transport_channel_slot+'</small></p>';
  if(me.is_admin){
    (pa.account_list||[]).forEach(a=>{
      ph+='<p><b>'+esc(a.username)+'</b> ('+esc(a.status)+')<br><small>Created '+new Date(a.created_at*1000).toLocaleDateString()+' · '+a.contacts+' contact(s) · '+a.reports+' report(s)</small></p>';
      ph+='<button onclick="publicAdmin(\\'public_disable\\',\\''+esc(a.username)+'\\')">Disable</button>';
      ph+='<button onclick="publicAdmin(\\'public_enable\\',\\''+esc(a.username)+'\\')">Enable</button>';
      ph+='<button onclick="publicAdmin(\\'public_reset_login\\',\\''+esc(a.username)+'\\')">Reset login</button>';
      ph+='<button onclick="publicAdmin(\\'public_delete\\',\\''+esc(a.username)+'\\')">Delete account</button>';
    });
    (pa.chat_list||[]).forEach(c=>{
      ph+='<p><b>'+esc(c.name)+'</b> ('+esc(c.kind)+')<br><small>Members: '+esc((c.members||[]).join(', '))+'</small></p>';
      if(c.admin_joined){
        ph+='<p><small>Admin joined this chat.</small></p>';
        ph+='<button onclick="breakGlassLeave(\\''+c.group_tag+'\\')">Leave chat (admin)</button>';
      }else{
        ph+='<input id="bgReason-'+c.group_tag+'" placeholder="Reason members will see" size="40">';
        ph+='<button onclick="breakGlassJoin(\\''+c.group_tag+'\\')">Join chat (admin, logged)</button>';
      }
    });
  }
  document.getElementById('publicActions').innerHTML=ph;
  let h='';
  if(me.is_admin&&(me.pending_bodies||[]).length){
    h+='<h3>Waiting for your approval</h3>';
    me.pending_bodies.forEach(b=>{
      h+='<p><b>'+esc(b.body_name)+'</b> — Waiting for admin approval<br><small>Head: '+esc((b.heads||[]).join(', '))+' · '+b.chats+' chat(s), '+b.members+' member(s). Not live: no messages or bundles until you approve and choose its channel.</small></p>';
      h+='<button onclick="approveBody(\\''+b.body_id+'\\')">Approve and choose channel</button>';
      h+='<button onclick="rejectBody(\\''+b.body_id+'\\')">Reject and delete</button>';
    });
  }
  if(me.is_admin&&(me.pending_deletes||[]).length){
    h+='<h3>⚠ '+me.pending_deletes.length+' delete request(s) waiting for your approval</h3>';
    h+='<p><small>Nothing is deleted until you approve. Rejecting leaves the body/chat exactly as it was.</small></p>';
    me.pending_deletes.forEach(r=>{
      h+='<p><b>Delete '+esc(r.kind_label)+': '+esc(r.name)+'</b><br><small>Requested by '+esc(r.requested_by)+' · '+new Date(r.requested_at*1000).toLocaleString()+'</small></p>';
      h+='<button onclick="approveDelete(\\''+r.request_id+'\\')">Approve delete</button>';
      h+='<button onclick="rejectDelete(\\''+r.request_id+'\\')">Reject — keep it</button>';
    });
  }
  if(!me.is_admin&&(me.pending_deletes||[]).length){
    h+='<h3>Your delete request(s) waiting for admin approval</h3>';
    me.pending_deletes.forEach(r=>{
      h+='<p><b>Delete '+esc(r.kind_label)+': '+esc(r.name)+'</b><br><small>Waiting for admin approval. Nothing is deleted yet.</small></p>';
      h+='<button onclick="cancelDelete(\\''+r.request_id+'\\')">Cancel my delete request</button>';
    });
  }
  if(me.is_admin&&(me.deleted_backups||[]).length){
    h+='<h3>Deleted backups — kept 30 days (restore an accidental delete)</h3>';
    me.deleted_backups.forEach(b=>{
      h+='<p><b>'+esc(b.name)+'</b> ('+b.chats+' chat(s))<br><small>Deleted '+new Date(b.deleted_at*1000).toLocaleString()+' · kept 30 days, auto-purged '+new Date(b.expires_at*1000).toLocaleString()+'</small></p>';
      h+='<button onclick="restoreDeleted(\\''+b.backup_id+'\\')">Restore this deleted backup</button>';
      h+='<button onclick="purgeBackup(\\''+b.backup_id+'\\')">Delete this backup for good</button>';
    });
  }
  const seenBodies={};
  (me.groups||[]).forEach(g=>{
    h+='<p><b>'+esc(g.name)+'</b> ('+esc(g.kind)+', epoch '+g.epoch+', you: '+esc(g.my_role)+')<br><small>Body: '+esc(g.body_name)+' — '+esc(g.status_text||('Channel '+g.channel_slot))+'</small></p>';
    (g.members||[]).forEach(m=>{h+='<small>#'+m.member_id+' '+esc(m.name)+
      ' ('+esc(m.role)+(m.revoked?', revoked':'')+')</small><br>'});
    if(g.my_role==='head'||g.my_role==='deputy'||me.is_admin){
      h+='<button onclick="act(\\'rotate\\',{group_tag:\\''+g.group_tag+'\\'})">Rotate lock</button>';
      h+='<button onclick="addMember(\\''+g.group_tag+'\\')">Add member</button>';
      h+='<button onclick="memberAction(\\''+g.group_tag+'\\',\\''+(me.is_admin?'admin':g.my_role)+'\\')">Member action</button>';
      h+='<button onclick="renameGroup(\\''+g.group_tag+'\\')">Rename</button>';
      h+='<button onclick="act(\\'audit\\',{body_id:\\''+g.body_id+'\\'})">Body audit log</button>';
    }
    if(me.is_admin&&g.approval_status==='active'){
      h+='<button onclick="setBodyChannel(\\''+g.body_id+'\\')">Assign this body to a channel (admin)</button>';
      h+='<button onclick="suspendBody(\\''+g.body_id+'\\')">Suspend this body (admin)</button>';
      if(g.kind==='private')h+='<button onclick="setGroupChannel(\\''+g.group_tag+'\\')">Assign this private chat to a channel (admin)</button>';
    }
    if(me.is_admin&&g.approval_status==='suspended'){
      h+='<button onclick="approveBody(\\''+g.body_id+'\\')">Reactivate and choose channel (admin)</button>';
    }
    if(g.my_role==='head'||me.is_admin){
      h+='<button onclick="createRoom(\\''+g.group_tag+'\\')">Create room in this body</button>';
      h+='<button onclick="deleteRoom(\\''+g.group_tag+'\\')">Delete room</button>';
      if(!seenBodies[g.body_id]){seenBodies[g.body_id]=1;
        h+='<button onclick="deleteBody(\\''+g.body_id+'\\')">Delete this whole body / setup</button>';}
    }
    if(g.kind==='private'){
      h+='<button onclick="endPrivate(\\''+g.group_tag+'\\')">End private chat</button>';
    }
  });
  h+='<button onclick="createBody()">Set up my body</button>';
  if(me.is_admin){
    h+='<button onclick="createGroup()">Create group / body</button>';
    h+='<button onclick="setupCheck()">Setup check / diagnostics</button>';
    h+='<button onclick="setTransportChannels()">Allowed transport channels (admin)</button>';
    h+='<button onclick="togglePlainRelay()">Plain channel relay: '+(me.plain_channel_relay===false?'OFF':'ON')+' — tap to turn '+(me.plain_channel_relay===false?'on':'off')+' (admin)</button>';
    h+='<button onclick="act(\\'audit\\')">Audit log</button>';
  }
  if(me.is_admin||(me.groups||[]).some(g=>g.my_role==='head')){
    h+='<button onclick="createPrivate()">Create private chat (two people, bundles shown after)</button>';
  }
  document.getElementById('actions').innerHTML=h;
  const ma=me.mesh_admin||{};
  let mh='<p><small>'+esc(ma.note||'Web setup is local and optional. Admin/head setup also works in the app over the mesh with a one-time claim code.')+'</small></p>';
  (ma.bindings||[]).forEach(b=>{
    mh+='<p><b>'+esc(b.username)+'</b> — '+esc(b.role)+(b.body_id?' (own body only)':'')+'<br><small>Bound until '+new Date(b.expires_at*1000).toLocaleDateString()+'</small></p>';
    mh+='<button onclick="revokeBinding(\\''+b.binding_id+'\\')">Revoke this role binding</button>';
  });
  (ma.claim_codes||[]).forEach(c=>{
    mh+='<p><small>Outstanding '+esc(c.role)+' claim code, expires '+new Date(c.expires_at*1000).toLocaleTimeString()+'</small></p>';
    mh+='<button onclick="revokeCode(\\''+c.code_id+'\\')">Revoke this claim code</button>';
  });
  if(me.is_admin||(ma.head_bodies||[]).length){
    mh+='<button onclick="issueClaimCode()">Issue one-time claim code (shown once)</button>';
  }
  document.getElementById('meshAdmin').innerHTML=mh;
  window._webEnabled=me.web_setup_enabled!==false;
  window._webRemote=!!me.web_remote_access;
  let wh='';
  if(me.is_admin){
    wh+='<p><small>Web setup page: '+(window._webEnabled?'ON':'OFF')+' · Remote/internet access: '+(window._webRemote?'ON':'OFF (local network only)')+'<br>Off refuses every web setup endpoint; admin/head setup in the app over the mesh keeps working. Turn it back on in the app, integration options, set_web_setup service, or switch entity. Remote on still needs the HA admin/head login.</small></p>';
    wh+='<button onclick="toggleWebSetup()">Web setup page: '+(window._webEnabled?'ON — tap to turn OFF':'OFF — tap to turn ON')+'</button>';
    wh+='<button onclick="toggleWebRemote()">Remote access: '+(window._webRemote?'ON — tap to turn OFF (local only)':'OFF — tap to allow remote')+'</button>';
  }else{
    wh+='<p><small>Admin only. Web setup page is '+(window._webEnabled?'on':'off')+'; remote access is '+(window._webRemote?'on':'off (local network only)')+'.</small></p>';
  }
  document.getElementById('webSettings').innerHTML=wh;
}
function toggleWebSetup(){
  if(window._webEnabled&&!confirm('Turn the web setup page OFF? Every web setup endpoint will refuse from then on, this page included. Admin/head setup in the app over the mesh keeps working, and you can turn it back on there, in integration options, with the set_web_setup service, or with its switch.'))return;
  act('set_web_setup',{enabled:!window._webEnabled});
}
function toggleWebRemote(){
  if(!window._webRemote&&!confirm('Allow remote/internet access to the web setup page? It will still require the HA admin/head login. Local network only is safer.'))return;
  act('set_web_setup',{remote:!window._webRemote});
}
function issueClaimCode(){
  const role=prompt(window._isAdmin?'Role: admin, head, or deputy':'Role: head or deputy (your own body)');
  if(!role)return;
  let body='';
  if(role!=='admin'){body=prompt('Body id (from the body list above)');if(!body)return;}
  act('issue_claim_code',{role:role,body_id:body});
  alert('The claim code is shown once in the result box below. Give it only to that person; they claim it in the app over the mesh within 15 minutes. A Public Access account alone grants no role.');
}
function revokeBinding(id){if(confirmTwice(
  'Revoke this admin/head role binding?',
  'Revoke it for good? That account loses admin/head setup over the mesh right away.'))
  act('revoke_mesh_binding',{binding_id:id});}
function revokeCode(id){if(confirm('Revoke this claim code? It will stop working right away.'))
  act('revoke_claim_code',{code_id:id});}
async function publicAdmin(action,username){
  if(action==='public_delete'&&!confirmTwice(
    'Delete account '+username+'?',
    'Delete account '+username+' for good? Their account and keys are gone.'))return;
  if(action==='public_reset_login'&&!confirm('Reset login for '+username+'? They set a new password with their recovery code.'))return;
  act(action,{username:username});}
async function breakGlassJoin(tag){
  const reason=(document.getElementById('bgReason-'+tag)||{}).value||'';
  if(!reason.trim()){alert('Type a reason first. Members will see it.');return;}
  if(!confirm('Join this chat as Admin? Members will see: Admin joined this chat. Reason: '+reason+' You will only see messages from now on, not past messages. This is logged.'))return;
  act('admin_break_glass_join',{group_tag:tag,reason:reason});}
async function breakGlassLeave(tag){
  if(!confirm('Leave this chat? Members will see: Admin left this chat.'))return;
  act('admin_break_glass_leave',{group_tag:tag});}
async function setupCheck(){
  const d=await post('/action',{action:'diagnostics'},true);
  if(d.error){show('workOut',d);return}
  const NL=String.fromCharCode(10);
  let out='Setup check'+NL;
  (d.setup_checks||[]).forEach(c=>{
    out+='['+c.status.toUpperCase()+'] '+c.name+': '+c.detail+NL;});
  out+=NL+'Counters: '+JSON.stringify(d.counters||{});
  show('workOut',out);
}
function addMember(tag){const n=prompt('Member name');if(!n)return;
  const u=prompt('Their Home Assistant user id (optional, head/deputy setup login link only)')||'';
  act('add_member',{group_tag:tag,name:n,user_id:u});}
function createRoom(tag){const n=prompt('Room name');if(n)
  act('create_room',{group_tag:tag,name:n});}
function createGroup(){const n=prompt('Group / body name');if(!n)return;
  const c=prompt('Channel slot (blank = default)');
  act('create_group',c?{name:n,channel_slot:Number(c)}:{name:n});}
function createBody(){const n=prompt('Your body name');if(!n)return;
  const m=prompt('Your name as head');if(!m)return;
  act('create_body',{name:n,member_name:m});
  alert('Created, but NOT live yet. Set up your chats and members, then wait: the admin must approve your body and choose its channel before any bundles or messages work.');}
function approveBody(body){const c=prompt('Approve this body and choose its channel slot. It goes live on that channel.');if(c)
  act('approve_body',{body_id:body,channel_slot:Number(c)});}
function rejectBody(body){if(confirmTwice(
  'Reject and delete this pending body, its chats and members?',
  'Delete this body, all its chats and all its members for good?'))
  act('reject_body',{body_id:body});}
function suspendBody(body){if(confirm('Suspend this body? Relay and bundles stop until you reactivate it.'))
  act('suspend_body',{body_id:body});}
function togglePlainRelay(){act('set_plain_channel_relay',{enabled:!(window._plainRelay!==false)});}
function setTransportChannels(){const c=prompt('Allowed private transport channel slots, comma-separated, e.g. 1,2. Set each channel up on the gateway/member radios by hand.');if(c)
  act('set_transport_channels',{transport_channels:c});}
function setBodyChannel(body){const c=prompt('Channel slot for this whole body (all its chats ride it). Members then need a fresh bundle and that channel in that slot on their node.');if(c)
  act('set_body_channel',{body_id:body,channel_slot:Number(c)});}
function setGroupChannel(tag){const c=prompt('Channel slot for this private chat');if(c)
  act('set_group_channel',{group_tag:tag,channel_slot:Number(c)});}
function createPrivate(){
  const a=prompt('First person name');if(!a)return;
  const b=prompt('Second person name');if(!b)return;
  const ua=prompt('First person HA user id (optional)')||'';
  const ub=prompt('Second person HA user id (optional)')||'';
  act('create_private',{name:'Private chat',members:[
    {name:a,user_id:ua},{name:b,user_id:ub}]});
  alert('Created. Then use Member action > bundle on the private chat to show each person their bundle once, offline.');}
function endPrivate(tag){if(confirmTwice(
  'End this private chat for both sides?',
  window._isAdmin?'End this private chat for good? Both sides lose it. (A backup is kept so the admin can restore an accidental delete.)':'Ask the admin to end this private chat? Nothing ends until the admin approves.'))
  act('end_private',{group_tag:tag});}
function deleteBody(body){if(confirmTwice(
  'Delete this whole body / setup, all its chats and members?',
  window._isAdmin?'Delete this body for good? Every chat and member in it is gone. (A backup is kept so you can restore an accidental delete.)':'Ask the admin to delete your body / setup? Nothing is deleted until the admin approves, and the admin is notified.'))
  act('delete_body',{body_id:body});}
function approveDelete(id){if(confirmTwice(
  'Approve this delete request?',
  'Delete it for good now? (A backup is kept so you can restore an accidental delete.)'))
  act('approve_delete',{request_id:id});}
function rejectDelete(id){if(confirm('Reject this delete request? Nothing is deleted; the body/chat stays exactly as it was.'))
  act('reject_delete',{request_id:id});}
function cancelDelete(id){if(confirm('Cancel your delete request?'))
  act('cancel_delete_request',{request_id:id});}
function restoreDeleted(id){if(confirm('Restore this deleted backup? Its account/chats, members and keys come back as they were before the delete.'))
  act('restore_deleted',{backup_id:id});}
function purgeBackup(id){if(confirmTwice(
  'Delete this deleted-item backup?',
  'Delete the backup for good, sealed history included? After this it cannot be restored.'))
  act('purge_deleted_backup',{backup_id:id});}
function renameGroup(tag){const n=prompt('New name');if(n)
  act('rename',{group_tag:tag,name:n});}
function deleteRoom(tag){if(confirmTwice(
  'Delete this room? Members are revoked.',
  window._isAdmin?'Delete this room for good? Every member is revoked and the chat is gone. (A backup is kept so the admin can restore an accidental delete.)':'Ask the admin to delete this room? Nothing is deleted until the admin approves, and the admin is notified.'))
  act('delete_room',{group_tag:tag});}
function memberAction(tag,role){const id=prompt('Member id number');if(!id)return;
  // Offer only what the server allows this role: deputies remove
  // workers and claim their own bundle; role/reissue are
  // head/admin only, so deputies are not offered dead buttons.
  const opts=(role==='deputy')?'remove (workers only), bundle (your own only)'
    :'remove, role, or bundle';
  const a=prompt('Type: '+opts);if(!a)return;
  if(a==='remove'){if(confirmTwice(
    'Remove member #'+id+' from this chat?',
    'Remove member #'+id+' for good? Their key is revoked and they cannot read or send in this chat.'))
    act('remove_member',{group_tag:tag,member_id:Number(id)});}
  else if(a==='bundle'){
    const re=(role!=='deputy')&&confirm('Reissue if already shown? Cancel = first show only');
    act('provision',{group_tag:tag,member_id:Number(id),reissue:re});}
  else if(a==='role'&&role!=='deputy'){const r=prompt('Role: head, deputy, or worker');
    if(r)act('set_role',{group_tag:tag,member_id:Number(id),role:r});}
  else alert('Unknown or not allowed for your role');}
</script></body></html>
"""
