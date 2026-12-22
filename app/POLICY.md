# Policy

Plain words. This policy covers Public Access, locked groups, the public channel, and the emergency channel, in the app and on the setup web page.

## Privacy

- No selling your data. No ads. No tracking.
- What is stored: your username, a password verifier (never your password), the chats you joined, and sealed message history in Home Assistant.
- Private and locked messages are locked on the mesh. The admin does not read them as part of running the network.
- The public channel is public. Anybody in range with a Meshtastic radio can read it. Do not put private things there.
- Location is off unless you turn it on or attach it to a message. When you attach it, you choose exact, approximate (about 1 km), or area only (about 11 km).
- Delete your account in the app (Delete my account) and your account stops working right away; nobody has to approve it. A backup of the deleted account/chat is kept on the Home Assistant computer (kept 30 days, then auto-purged with its keys and sealed history) so the admin can restore an accidental delete, or purge the backup and its sealed history for good. Messages other people already received stay on their phones.

## Chat rules

- No spam. No harassment. No impersonating other people.
- No fake emergency warnings.
- No flooding the mesh. The mesh is shared and slow; keep messages short and do not send the same thing over and over.
- No illegal use.
- Block anyone who bothers you. Report rule-breaking to the admin.
- The admin can disable or delete accounts that break these rules.

## Admin access

- The admin cannot silently join a private chat.
- If the admin needs to join a private chat, they must type a reason. It is logged, members see that the admin joined and the reason, and the admin only sees messages from then on, not past messages.
- Admin/head setup can be done in the app over the mesh. A Public Access account alone grants no role: the admin/head gives a one-time claim code (expires in 15 minutes, works once), the person claims it in the app, and the role is bound on the server to that account. Head/deputy roles cover their own body only. Bindings expire and can be revoked. No Home Assistant password ever travels over the mesh, and the web setup page stays local and optional.

## Emergency channel

- The emergency channel is not 911. It does not replace calling emergency services.
- Delivery is never guaranteed. A message may be delayed, lost, or never seen.

## Your account

- Your password and recovery code are yours to keep safe. Nobody running this network can see your password.
- If you lose both your password and your recovery code, your account cannot be recovered.

## Honest limits

- Mesh range and delivery are not guaranteed. Radios, hills, weather, and a busy mesh all affect it.
- Even when a message is locked, radio metadata is visible: that a radio sent something, and roughly when. Locked hides the words, not the sending.
- This software is provided as-is, with no warranty.
- Location is shared only when you tap share, and shared location expires. SOS is not 911.
