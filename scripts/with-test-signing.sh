#!/usr/bin/env bash
set -euo pipefail
umask 077
unset RHYTHM_SIGNING_PROPERTIES
scratch=$(mktemp -d)
trap 'rm -rf "$scratch"' EXIT
export RHYTHM_TEST_SIGNING_PROPERTIES="$scratch/signing.properties"
export TEST_KEY_PASSWORD
TEST_KEY_PASSWORD=$(openssl rand -hex 24)
keytool -genkeypair -keystore "$scratch/test.p12" -alias fixture -keyalg RSA -validity 2 \
    -storepass:env TEST_KEY_PASSWORD -dname "CN=Rhythm Test" -storetype PKCS12
digest=$(keytool -exportcert -keystore "$scratch/test.p12" -alias fixture \
    -storepass:env TEST_KEY_PASSWORD | shasum -a 256)
cat >"$RHYTHM_TEST_SIGNING_PROPERTIES" <<PROPERTIES
store_file=$scratch/test.p12
store_password=$TEST_KEY_PASSWORD
key_alias=fixture
key_password=$TEST_KEY_PASSWORD
certificate_sha256=${digest%% *}
PROPERTIES
unset TEST_KEY_PASSWORD
./gradlew --no-configuration-cache "$@"
