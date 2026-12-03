# LanFS — Android LAN file/image HTTP server.
#
# Release signing: a self-signed keystore is created once per machine by the
# `_keystore` recipe; the password lives in app/keystore.properties (not in
# git). Back up app/release.keystore and app/keystore.properties together to
# keep the same signing identity when moving machines.
#
# Requires a mise environment with JDK 17 and Android SDK (see mise.toml).

KEYSTORE := "app/release.keystore"
KEYSTORE_PROPS := "app/keystore.properties"
KEY_ALIAS := "lanfs"

default: release

# Build the release APK (signed; creates the keystore on first run)
release: _keystore
    ./gradlew assembleRelease

# Build the debug APK (debug-signed, directly installable)
debug:
    ./gradlew assembleDebug

# Build the debug APK and install it on a connected device
install: debug
    ./gradlew installDebug

# Build the release APK and install it on a connected device
install-release: release
    adb install -r app/build/outputs/apk/release/app-release.apk

# Remove build products
clean:
    ./gradlew clean

# Create the release keystore if missing (idempotent)
_keystore:
    #!/usr/bin/env bash
    set -euo pipefail
    if [ -f "{{KEYSTORE}}" ] && [ -f "{{KEYSTORE_PROPS}}" ]; then exit 0; fi
    if [ -f "{{KEYSTORE}}" ] || [ -f "{{KEYSTORE_PROPS}}" ]; then
      echo "error: keystore and properties must exist together; one is missing" >&2
      exit 1
    fi
    storepass=$(openssl rand -hex 16)
    keytool -genkeypair -v \
      -keystore "{{KEYSTORE}}" \
      -alias "{{KEY_ALIAS}}" \
      -keyalg RSA -keysize 2048 -validity 10950 \
      -storepass "$storepass" \
      -keypass "$storepass" \
      -dname "CN=LanFS, OU=Personal, O=Personal, C=CN" >/dev/null
    printf 'storePassword=%s\nkeyAlias=%s\nkeyPassword=%s\n' \
      "$storepass" "{{KEY_ALIAS}}" "$storepass" > "{{KEYSTORE_PROPS}}"
    chmod 600 "{{KEYSTORE}}" "{{KEYSTORE_PROPS}}"
    echo "Created release keystore. Back up {{KEYSTORE}} and {{KEYSTORE_PROPS}}."
