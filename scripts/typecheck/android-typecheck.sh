#!/usr/bin/env bash
# Type-checks every Kotlin source of the Android app without the Android SDK or Google Maven.
#
# Classpath: Robolectric's android-all (framework API 36, from Maven Central), Bouncy Castle 1.82,
# and signature stubs of the few Capacitor/AndroidX types the app uses (scripts/typecheck/stubs).
# This proves the code compiles against the real framework API. It is NOT a Gradle build: no
# resources, manifest merge, D8, lint or APK. WeshAdsPlugin.kt (Start.io SDK) is excluded.
#
# Optional: RUN_JVM_TESTS=1 also runs the JUnit tests that only need these jars on a JVM.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
deps="${WESH_TYPECHECK_DEPS:-/opt/wesh-typecheck}"
GRADLE_LIB="${GRADLE_LIB:-$(dirname "$(readlink -f "$(command -v gradle)")")/../lib}"
KV="${KOTLIN_EMBEDDED_VERSION:-2.0.21}"
android="$deps/android-all-36.jar"
bc="$deps/bcprov-jdk18on-1.82.jar:$deps/bcpkix-jdk18on-1.82.jar:$deps/bcutil-jdk18on-1.82.jar"
for jar in "$android" "$deps/bcprov-jdk18on-1.82.jar" "$deps/bcpkix-jdk18on-1.82.jar" "$deps/bcutil-jdk18on-1.82.jar"; do
  [ -f "$jar" ] || { echo "Missing $jar. See scripts/typecheck/README.md" >&2; exit 1; }
done
lib() { local c; for c in "$GRADLE_LIB"/$1; do [ -f "$c" ] && { echo "$c"; return; }; done; echo "missing $1" >&2; exit 1; }
compiler="$(lib "kotlin-compiler-embeddable-$KV.jar"):$(lib "kotlin-stdlib-$KV.jar"):$(lib "kotlin-script-runtime-$KV.jar"):$(lib "kotlin-reflect-$KV.jar"):$(lib "kotlin-daemon-embeddable-$KV.jar"):$(lib 'annotations-*.jar'):$(lib 'kotlinx-coroutines-core-jvm-*.jar'):$(lib 'trove4j-*.jar')"
stdlib="$(lib "kotlin-stdlib-$KV.jar")"
out="$(mktemp -d)"
trap 'rm -rf "$out"' EXIT
mkdir -p "$out/stubs" "$out/app" "$out/test"
javac -nowarn -d "$out/stubs" -cp "$android" $(find "$root/scripts/typecheck/stubs" -name '*.java') 2>&1 | { grep -v "^Note:" || true; }
src="$root/android/app/src"
mapfile -t main < <(find "$src/main/java" -name '*.kt' ! -name 'WeshAdsPlugin.kt' | sort)
# MainActivity registers WeshAdsPlugin; give the Kotlin compiler a signature-only stand-in for it.
printf 'package com.wesh.app;\npublic class WeshAdsPlugin extends com.getcapacitor.Plugin {}\n' > "$out/WeshAdsPlugin.java"
main+=("$src/main/java/com/wesh/app/MainActivity.java" "$out/WeshAdsPlugin.java")
cp="$android:$bc:$out/stubs"
java -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -nowarn -jvm-target 17 -module-name app \
  -cp "$stdlib:$cp" -d "$out/app" "${main[@]}"
echo "Type check OK: ${#main[@]} source files"
if [ "${RUN_JVM_TESTS:-0}" = 1 ]; then
  junit="$(lib 'junit-4.*.jar'):$(lib 'hamcrest-core-*.jar')"
  mapfile -t tests < <(find "$src/test/java/com/wesh" -name '*Test.kt' | sort)
  java -cp "$compiler" org.jetbrains.kotlin.cli.jvm.K2JVMCompiler -no-stdlib -no-reflect -nowarn -jvm-target 17 -module-name app \
    -Xfriend-paths="$out/app" -cp "$stdlib:$cp:$junit:$out/app" -d "$out/test" "${tests[@]}"
  classes=()
  for file in "${tests[@]}"; do
    rel="${file#"$src/test/java/"}"; classes+=("$(echo "${rel%.kt}" | tr / .)")
  done
  java -cp "$out/test:$out/app:$stdlib:$cp:$junit" org.junit.runner.JUnitCore "${classes[@]}"
fi
