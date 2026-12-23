#!/usr/bin/env bash
# Compiles and runs the pure-JVM Kotlin core and its tests without the Android SDK.
# Uses only the Kotlin compiler, JUnit and Bouncy Castle provider that ship inside Gradle.
# Android-dependent sources (plugins, services, Keystore, TLS sockets) are NOT covered here:
# they need `./gradlew :app:testDebugUnitTest` with the Android SDK.
set -euo pipefail
GRADLE_LIB="${GRADLE_LIB:-$(dirname "$(readlink -f "$(command -v gradle)")")/../lib}"
KV="${KOTLIN_EMBEDDED_VERSION:-2.0.21}"
root="$(cd "$(dirname "$0")/.." && pwd)"
src="$root/android/app/src"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
jar() {
  local candidate
  for candidate in "$GRADLE_LIB"/$1 "$GRADLE_LIB"/plugins/$1; do
    [ -f "$candidate" ] && { echo "$candidate"; return; }
  done
  echo "missing $1 in $GRADLE_LIB" >&2; exit 1
}
compiler="$(jar "kotlin-compiler-embeddable-$KV.jar"):$(jar "kotlin-stdlib-$KV.jar"):$(jar "kotlin-script-runtime-$KV.jar"):$(jar "kotlin-reflect-$KV.jar"):$(jar "kotlin-daemon-embeddable-$KV.jar"):$(jar 'annotations-*.jar'):$(jar 'kotlinx-coroutines-core-jvm-*.jar'):$(jar 'trove4j-*.jar')"
runtime="$(jar "kotlin-stdlib-$KV.jar"):$(jar 'junit-4.*.jar'):$(jar 'hamcrest-core-*.jar'):$(jar 'bcprov-jdk18on-*.jar')"
main=(WeshPacket WeshNexusPolicy WeshRendezvous WeshRangePolicy WeshZoneShare WeshAdsPolicy WeshRelayEnvelope)
tests=(WeshAdsPolicyTest WeshNexusPolicyTest WeshRangePolicyTest WeshRelayEnvelopeTest WeshWireTest WeshZoneShareTest)
files=()
for name in "${main[@]}"; do files+=("$src/main/java/com/wesh/app/$name.kt"); done
for name in "${tests[@]}"; do files+=("$src/test/java/com/wesh/app/$name.kt"); done
files+=("$src"/main/java/com/wesh/app/nexus/*.kt "$src"/test/java/com/wesh/app/nexus/*.kt)
java -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -nowarn \
  -jvm-target 17 -cp "$runtime" -d "$out" "${files[@]}"
classes=()
for name in "${tests[@]}"; do classes+=("com.wesh.app.$name"); done
for file in "$src"/test/java/com/wesh/app/nexus/*.kt; do classes+=("com.wesh.app.nexus.$(basename "$file" .kt)"); done
java -cp "$out:$runtime" org.junit.runner.JUnitCore "${classes[@]}"
