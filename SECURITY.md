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

Admin break-glass: silent generic management of Public Access chats is refused. An admin may join one only through the dedicated logged action/service with a reason members see; the key rotates before joining (future messages only), a system notice is relayed to the chat, and leaving rotates again.
