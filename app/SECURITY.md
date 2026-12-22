# Security notes

- No external dependencies. Android platform APIs only.
  App licence: MIT (LICENSE). Map tiles, when online, come from
  OpenStreetMap (ODbL data); no other network service is used by
  the locked/Public Access paths, which are Meshtastic-mesh only.
- Release builds run R8 shrink + obfuscation (`build.sh`,
  `proguard-rules.pro`), `android:debuggable="false"`, backups and
  device transfer excluded (`allowBackup=false` + data-extraction
  rules), so account/locked secrets do not leave the phone.
- Locked book + Public Access account secret are stored AES-GCM
  encrypted with an Android KeyStore key (`LockedStore`).
- Signing key is never generated or stored in this tree;
  `build.sh` requires a keystore outside the repo and passwords
  by environment variable only.
- Permissions are for the radio link: Bluetooth scan/connect
  (node), Wi-Fi/network state + local network (node/HA on LAN),
  location (BLE scan on older Android + optional position attach),
  notifications, foreground service, wake lock, boot receiver.
  Cleartext is allowed for typed local node/Home Assistant
  addresses on the home network; map tiles use HTTPS.
- Honest limit: this is a public repo, so the source is readable.
  Obfuscation only slows reading the built APK; it does not hide
  the design. Security rests on the keys, not on hidden code.
