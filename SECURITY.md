# Security notes

- Private repo. Dependencies: Home Assistant (Apache-2.0) with
  aiohttp (Apache-2.0), and `cryptography>=42` (Apache-2.0 OR
  BSD-3-Clause). No other dependencies.
- Setup page: no external assets; responses carry no-store,
  nosniff, no-referrer, X-Frame-Options DENY and a restrictive
  Content-Security-Policy. Action endpoint requires the Home
  Assistant login, re-checks roles server-side, caps request
  bodies at 64 KiB. Local management only — never tunnel-expose.
- No message content or secrets in logs, diagnostics, audit
  entries, or admin listings. Passwords never travel or get
  stored; only PBKDF2 verifiers inside HA storage.
- Caps/rate limits: accounts, pending requests, groups, members,
  contacts, plain-channel relay rate, login lockout, signup rate.
- Secrets (signing/X25519 keys, group keys, member/account
  secrets) live only in Home Assistant storage, never in this
  tree; `.gitignore` covers keystores/keys/env files.

Admin/head setup over mesh: `admin_*` MPA1 control ops are
proof-gated by the Public Access account secret (single-use nonce)
but proof alone grants nothing — a server-side role binding created
by claiming a one-time, 15-minute claim code (hash stored only,
issued by the top admin on the local setup page or by an admin/head
for their own body) decides, scoped admin-all / head-own-body /
deputy-reduced, expiring after 90 days and revocable. The binding
is tied to the account secret by hash, so a recreated username
inherits nothing; account deletion removes it. Claim failures lock
claiming (5 tries / 15 minutes); admin ops are rate-limited
(30/minute/account); replies are signed, sealed, and capped to the
24-frame control budget with small paged lists. No reply carries
message content, passwords, verifiers, account secrets, or group
keys — except a provisioning bundle or fresh claim code shown once
to a proof-gated admin/head, refused (not burned) if it cannot fit
the cap. No HA password over mesh; web setup page stays local and
optional; no internet path.

Web setup settings: page on/off (default on) and remote access
(default off) are enforced server-side in http_views before any
page/action is served. Off refuses all web endpoints (mesh setup
unaffected); remote off allows loopback/private/link-local peer
addresses only (explicit CIDRs, not is_private) and never reads
forwarded-for headers, so they cannot be spoofed — only HA's own
trusted-proxy config may rewrite the peer address first. Remote on
still requires HA admin/head auth. Admin-only changes from setup
page, app over mesh, options flow, set_web_setup service
(admin/automation), and switch entities; persisted in entry
options, audited, diagnostics flags only. Switch toggles from a
signed-in non-admin user are refused when HA provides the user
context; automation/system calls are allowed like the service.

Admin break-glass: silent generic management of Public Access chats is refused. An admin may join one only through the dedicated logged action/service with a reason members see; the key rotates before joining (future messages only), a system notice is relayed to the chat, and leaving rotates again.
