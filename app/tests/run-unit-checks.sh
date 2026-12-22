#!/bin/bash
# Pure-JVM unit checks for Logic/Proto (no Android, no device).
set -e
cd "$(dirname "$0")/.."
source ~/Android/env.sh >/dev/null 2>&1 || true
OUT=$(mktemp -d)
trap 'rm -rf "$OUT"' EXIT
SRC=app/src/main/java/com/meshmessenger/app
javac -encoding UTF-8 -d "$OUT" "$SRC/Logic.java" "$SRC/Proto.java" "$SRC/MeshLink.java" \
  "$SRC/JsonMini.java" "$SRC/Mlg1.java" "$SRC/LockedBook.java" \
  "$SRC/PublicAccess.java" "$SRC/QrEncoder.java" \
  tests/stub/com/meshmessenger/app/Speaker.java tests/UnitChecks.java tests/SimRadioChecks.java \
  tests/LockedChecks.java tests/PublicAccessChecks.java
java -cp "$OUT" com.meshmessenger.app.UnitChecks
java -cp "$OUT" com.meshmessenger.app.SimRadioChecks
java -cp "$OUT" com.meshmessenger.app.LockedChecks
java -cp "$OUT" com.meshmessenger.app.PublicAccessChecks
