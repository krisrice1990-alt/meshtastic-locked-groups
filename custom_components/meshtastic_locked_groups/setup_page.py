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
<p><small>Local setup only. Messages travel over the Meshtastic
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
<p>- Delete your account in the app (Delete my account) and your account and its keys are gone. Messages other people already received stay on their phones.</p>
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
}
async function publicAdmin(action,username){
  if(action==='public_delete'&&!confirm('Delete account '+username+'?'))return;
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
function rejectBody(body){if(confirm('Reject and delete this pending body, its chats and members?'))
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
function endPrivate(tag){if(confirm('End this private chat for both sides?'))
  act('end_private',{group_tag:tag});}
function renameGroup(tag){const n=prompt('New name');if(n)
  act('rename',{group_tag:tag,name:n});}
function deleteRoom(tag){if(confirm('Delete this room? Members are revoked.'))
  act('delete_room',{group_tag:tag});}
function memberAction(tag,role){const id=prompt('Member id number');if(!id)return;
  // Offer only what the server allows this role: deputies remove
  // workers and claim their own bundle; role/reissue are
  // head/admin only, so deputies are not offered dead buttons.
  const opts=(role==='deputy')?'remove (workers only), bundle (your own only)'
    :'remove, role, or bundle';
  const a=prompt('Type: '+opts);if(!a)return;
  if(a==='remove')act('remove_member',{group_tag:tag,member_id:Number(id)});
  else if(a==='bundle'){
    const re=(role!=='deputy')&&confirm('Reissue if already shown? Cancel = first show only');
    act('provision',{group_tag:tag,member_id:Number(id),reissue:re});}
  else if(a==='role'&&role!=='deputy'){const r=prompt('Role: head, deputy, or worker');
    if(r)act('set_role',{group_tag:tag,member_id:Number(id),role:r});}
  else alert('Unknown or not allowed for your role');}
</script></body></html>
"""
