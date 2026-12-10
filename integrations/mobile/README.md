# SOS Mobile

Development Android and iOS clients for an existing SOS daemon. The app does not
bundle or start `sosd`. Sessions, tools, worktrees, provider credentials, and
implementation snapshots belong to the daemon host. See the [parity checklist](PARITY.md)
for differences from the Textual integration and the checks still needed.

Discussion follows the [web design system](../web/DESIGN_SYSTEM.md) in native
Compose. DM Sans and the SOS wordmark are bundled locally. The decorative ASCII
sea uses the web wave equations, runs only behind the composer at up to 12 FPS,
and holds its current frame in the background or with reduced motion enabled.

## Build Android

Use JDK 17 and the Android SDK Command-line Tools. Set `JAVA_HOME`, add its
`bin` to `PATH`, and set `ANDROID_HOME` to your SDK directory. Install `platforms;android-35`,
`build-tools;35.0.0`, and `platform-tools` with `sdkmanager`. A device is not
needed to build or run the JVM unit tests. The APK runs on Android 8 (API 26) or later.

From the repository root, keep verification outputs under `build-ai/`:

```sh
export GRADLE_USER_HOME="$PWD/build-ai/mobile-gradle"
export ANDROID_USER_HOME="$PWD/build-ai/mobile-android"
./integrations/mobile/gradlew -p integrations/mobile \
  --project-cache-dir "$PWD/build-ai/mobile-project-cache" \
  -Pkotlin.project.persistent.dir="$PWD/build-ai/mobile-kotlin" \
  -PsosBuildDir="$PWD/build-ai/mobile" testDebugUnitTest assembleDebug

apk="$PWD/build-ai/mobile/outputs/apk/debug/sos-mobile-debug.apk"
"$ANDROID_HOME/build-tools/35.0.0/apksigner" verify --verbose "$apk"
"$ANDROID_HOME/platform-tools/adb" install -r "$apk"
"$ANDROID_HOME/platform-tools/adb" shell am start -n org.limpidd.sos.mobile/.MainActivity
```

The first Gradle run downloads dependencies. `testDebugUnitTest` runs shared
protocol, controller, and diff tests on the JVM and exercises a local WebSocket
upgrade with the Android HTTP engine. It does not launch the app. With a device or
an accelerated emulator connected, run the same Gradle command with
`connectedDebugAndroidTest` in place of `testDebugUnitTest assembleDebug`. These
tests launch the app and check the empty chat, conversation drawer, connection form, diff scrolling, hunk review
navigation and Keystore storage. The debug APK is for development, not distribution.

## Build iOS

Use macOS, Xcode 16.3, JDK 17 and the Android SDK platform above for the shared
Gradle project. The SwiftUI host wraps the static `SOSMobile` Kotlin framework,
which Xcode builds with the same Gradle wrapper. From the repository root:

```sh
out="$PWD/build-ai/mobile-ios"
xcodebuild -project integrations/mobile/iosApp/SOSMobileApp.xcodeproj \
  -scheme SOSMobileApp -configuration Debug -destination 'generic/platform=iOS Simulator' \
  -derivedDataPath "$out/DerivedData" SOS_MOBILE_BUILD_ROOT="$out" \
  SOS_KOTLIN_BUILD_DIR="$out/kotlin" ARCHS="$(uname -m)" CODE_SIGNING_ALLOWED=NO build
```

Run the `SOSMobileApp` scheme on a simulator, or configure your signing team for
an iOS 15+ device. A Linux Android build does not verify Xcode or Swift/Kotlin
interop.

## Connect and verify

1. Run a daemon from the same source revision with remote mode enabled. Follow
   the [remote deployment guide](../../docs/remote-daemon.md) to expose `/sos`
   through TLS. Use a certificate trusted by the device for the exact hostname.
2. The app opens on an empty chat. Tap the menu in the upper-left corner, then
   **Daemon** to see saved connections. To add one, tap **Add remote daemon**
   below the list and enter a name, the `wss://host/sos` URL, and the provisioned
   64-character bearer token in the masked field. Never put a real token in a
   URL, log, or test fixture. Android encrypts the token with a Keystore key;
   iOS stores it in Keychain. Profile names and URLs are stored separately.
   On iOS, allow local network access if connecting to a daemon on your LAN;
   TLS verification still applies.
3. Set up a provider with `/connect` in the composer, using device authorization or an API key,
   or reuse one already configured on the daemon. OpenAI and MCP browser OAuth
   require a local integration on the daemon host.
4. Open the menu and tap a conversation to resume it, or tap **New** to return to an empty chat.
   A new session starts only when you send a message in the daemon's configured workspace.
   Try this first in a disposable workspace
   with **Ask before** selected. In Slop, request a harmless write, disconnect
   while approval is pending, then reconnect. Verify that only the original
   turn appears, the same permission is pending, and the file is unchanged until
   you explicitly approve it. Do not retry an unconfirmed send before checking
   the daemon's history. On a fresh app launch, select the session again.

Tap the model summary in the composer to open **Model & context**. Tap the model
name to search the catalogue. Adjust **Context budget** with the slider or enter
the exact token count. If the provider doesn't advertise a maximum, use the field
instead. **Save** applies the changes without sending the draft.

An unsent draft and its attachments are kept in memory for their original session.
Switching away and back restores any queued message as a draft, not as a send.
`Always yes` applies to the live daemon integration, including reattachment while
that integration survives. It is not a permanent approval saved in history.

## Automated daemon checks

With the Android build environment above, Python 3.11+, Git, OpenSSL and the
[native build dependencies](../../CONTRIBUTING.md#building-and-running), run:

```sh
cmake -S . -B build-ai/mobile-daemon -DSOS_BUILD_TEXTUAL=OFF -DBUILD_TESTING=OFF
cmake --build build-ai/mobile-daemon --target sosd
python3 -u integrations/mobile/tests/verify_daemon.py --daemon build-ai/mobile-daemon/bin/sosd
```

The fixture starts the real daemon, a loopback TLS relay and a scripted provider
in a temporary workspace. It generates its own credentials; no account or external
daemon is needed. It runs the JVM suite, including TLS rejection, exclusive
attachment, recovery from a dropped connection at an approval, undo/redo, and
both Implement paces through human validation and archive reentry. Test reports
are under `build-ai/mobile/test-results/`; the fixture logs are under
`build-ai/mobile-daemon-test/`. The [mobile CI workflow](../../.github/workflows/mobile-ci.yml)
runs these checks and Android instrumentation, and builds the iOS simulator app.

Passing JVM checks, launching an APK, and completing a workflow against a running
daemon on a device are separate verification levels. Run the
[parity checklist](PARITY.md) on both platforms before claiming production parity.
