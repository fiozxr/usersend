# Contributing to UserSend

Bug reports, feature ideas and pull requests are welcome at any time.

## Reporting a bug

Open an issue: <https://github.com/fiozxr/usersend/issues/new>

Helpful details:

- what you did, what you expected, and what actually happened,
- the app version (Settings → About) and your Android version + phone model,
- whether both devices were on the same Wi-Fi / hotspot,
- if possible, logs: `adb logcat | grep -i usersend` (or the full `adb logcat`).

## Building and testing

Requirements: JDK 17+ (this project was built with 21) and Android SDK 37.

```bash
./gradlew :app:testDebugUnitTest   # JVM / Robolectric test suite
./gradlew :app:assembleDebug       # debug APK
```

A release build additionally needs `keystore.properties` and a keystore file
(see `app/build.gradle.kts`); neither is committed to this repository.

## Pull requests

- Keep changes focused and describe what they change.
- Add or update tests for behaviour changes and run
  `./gradlew :app:testDebugUnitTest` before opening the PR.
- Mention any hands-on device testing you did (Wi-Fi transfers, pairing,
  streaming, etc.).
