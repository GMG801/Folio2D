#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"
install -Dm644 app.gradle app/build.gradle
install -Dm644 AndroidManifest.xml app/src/main/AndroidManifest.xml
install -Dm644 Main.java app/src/main/java/app/folio/flat/Main.java
install -Dm644 PenAdapter.java app/src/boox/java/app/folio/flat/PenAdapter.java
install -Dm644 Folio.html app/src/main/assets/Folio.html
install -Dm644 folio.png app/src/main/res/drawable-xxxhdpi/folio.png
gradle --no-daemon -Pboox :app:assembleDebug
