# Android type check without the Android SDK

Used while the Android SDK and Google Maven (`dl.google.com`) are out of reach, as in the cloud
environment where WESH NEXT Block A was written. It is **not** a replacement for
`./gradlew assembleDebug testDebugUnitTest`: it does not run AAPT, manifest merging, D8, lint or
instrumented tests, and it compiles against a Robolectric `android-all` jar instead of the SDK.

What it does:

1. Compiles small Java stubs for Capacitor and AndroidX (`stubs/`, signatures copied from
   `@capacitor/android` 8 in `node_modules` and from AndroidX) against `android-all`.
2. Type-checks every Kotlin file in `android/app/src/main` plus `MainActivity.java`.
   `WeshAdsPlugin.kt` is left out because the Start.io SDK is not on Maven Central; a stand-in
   class keeps `MainActivity` compiling.
3. With `RUN_JVM_TESTS=1`, compiles and runs every JUnit test under `android/app/src/test` on the
   JVM (as the same Kotlin module, so `internal` declarations stay visible).

Jars it expects in `/opt/wesh-typecheck` (all from Maven Central):

- `android-all-36.jar` = `org.robolectric:android-all-instrumented` or `android-all`, API 36
- `bcprov-jdk18on-1.82.jar`, `bcpkix-jdk18on-1.82.jar`, `bcutil-jdk18on-1.82.jar`

The Kotlin compiler, JUnit and Hamcrest come from the Gradle cache, as in `scripts/jvm-check.sh`.

```sh
RUN_JVM_TESTS=1 scripts/typecheck/android-typecheck.sh
```
