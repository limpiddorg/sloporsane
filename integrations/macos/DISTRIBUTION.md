# SOS for Mac distribution

The standalone Finder app targets **Apple Silicon, macOS 15+**. It is separate
from the [CLI archive and installer](../../docs/distribution.md). Installing or
updating the app never changes `~/.local/bin/sos` or installs a system service.

## Local image

On an Apple Silicon Mac with Xcode 16+, CMake and network access for the pinned
inputs, run from the project root. Hosted tests also require Python 3.11+.

```sh
export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
bash integrations/macos/build-runtime.sh
options=(-project integrations/macos/SOS.xcodeproj -scheme SOS -destination 'platform=macOS,arch=arm64' -derivedDataPath build-ai/macos/Xcode)
xcodebuild "${options[@]}" -configuration Debug -only-testing:SOSTests -parallel-testing-enabled NO test
xcodebuild "${options[@]}" -configuration Release build
bash integrations/macos/package.sh --unsigned
bash integrations/macos/verify-dmg.sh --unsigned
```

If a synced checkout adds Finder metadata that `codesign` rejects, use a clean
local volume mounted under `build-ai/macos/`, set `SOS_MAC_PRODUCTS` to the
absolute mount path and export it. Add `CONFIGURATION_BUILD_DIR="$SOS_MAC_PRODUCTS/Debug"`
to the test command and `CONFIGURATION_BUILD_DIR="$SOS_MAC_PRODUCTS/Release"`
to the build command. The packager reads `$SOS_MAC_PRODUCTS/Release/SOS.app` and
stages its copy on that volume. Do not remove quarantine or disable Gatekeeper.

`build-ai/macos/sos-macos-arm64-unsigned.dmg` is a **local test image** only.
Apple Silicon uses ad hoc signatures, not Developer ID. The verifier mounts the
image read-only, checks the Applications link, resources, architecture, run path,
signatures and dependencies, then commits, creates a worktree and searches it
using only bundled tools. It detaches the image on exit. This is not a Finder
launch or a Gatekeeper pass.

Xcode copies `sosd`, `sos-voice`, Git and ripgrep into `Contents/Helpers` and
Sparkle into `Contents/Frameworks`. Non-system runtime libraries other than
Sparkle are linked statically. The package includes DM Sans with its OFL,
Whisper's catalog (not user-downloaded models), the walkthrough viewer, the buoy
icon and `Contents/Resources/Licenses`, including the exact Git source archive
and build script. Recheck notices and source obligations when updating inputs.

## Install and pair

Open the image in Finder, drag `SOS.app` to Applications, eject and open the copy.
Do not replace an existing bundle until all local work has finished and the
clients using its daemon have disconnected. **File > Open Folder…** uses the
shared local daemon, socket lock and XDG stores. The first launcher sets the
environment; Finder does not source shell profiles. No CLI, Docker, Python,
Homebrew, developer tools or external Git installation is required for local use.

Use **File > Connections…** for direct WSS or a managed account. Verify the
endpoint and workspace before sending. **Pair Web App** records an explicitly
chosen web address; the browser signs in separately. See [pairing, Keychain
storage and unpairing](README.md#connections-and-web-access). The app neither
starts a local web container nor replaces credentials.

## Signed releases

Both CI and tagged builds use the `macos-15` Apple Silicon runner and the same
[Mac action](../../.github/actions/mac-app/action.yml). The unsigned intermediate
is a one-day Actions artifact called `mac-app-unsigned`, outside `release-*`.
Without repository variable `SOS_MAC_RELEASE=true`, the workflow tests the app
but creates no Mac app draft assets. The CLI release path is unchanged. **Once
enabled, missing credentials or failed signing, notarization, verification or
feed generation must fail the release**, never substitute an unsigned image.

Before enabling distribution, protect `v*` tags and restrict the `macos-release`
GitHub environment to reviewed release tags. Provision these outside the checkout:

- `SOS_MAC_IDENTITY`: Developer ID Application certificate identity. The matching
  certificate with its private key is supplied as environment secrets
  `MAC_CERTIFICATE_BASE64` (PKCS#12) and `MAC_CERTIFICATE_PASSWORD`.
- `MAC_NOTARY_KEY_ID` and `MAC_NOTARY_ISSUER`: App Store Connect team API key ID
  and issuer ID. `MAC_NOTARY_KEY_BASE64` is the environment secret for the `.p8`.
- `SOS_MAC_SPARKLE_PUBLIC_KEY`: Sparkle public EdDSA key. The matching exported
  key from Sparkle's `generate_keys` is the `SOS_MAC_SPARKLE_PRIVATE_KEY` secret.
  Back it up securely before shipping. Never paste key material in chat or logs.

The signing runner uses a temporary keychain and the already checked image,
not another app compilation. `package.sh --signed` takes `SOS_MAC_TAG`,
`SOS_MAC_BUILD` (monotonically increasing Release workflow run number), the
identity, `SOS_MAC_NOTARY_PROFILE` and, for stable tags, the Sparkle keys. It
signs private helpers, Sparkle XPC services, updater tools, framework, then app
with hardened runtime, timestamp and audio-input entitlement on the app only.
It notarizes the zipped app and staples the app, creates and signs the DMG,
then notarizes and staples the DMG. `verify-dmg.sh --signed` additionally checks
both tickets and Gatekeeper assessments. Preserve the build counter across
workflow replacements. Never rerun an already published version to change assets.

The draft includes `sos-macos-arm64.dmg` **alongside** `sos-macos-arm64.tar.gz`.
Stable tags also include `sos-macos-appcast.xml`. The feed signs the final
stapled DMG at its immutable version-tag URL and is itself signed. Both assets
are checked and included in `SHA256SUMS` after CLI web image binding. No
publication is performed by the draft job. Before manual publication, verify
checksums, version, account identity and complete the checks below. Keep
prereleases marked as such. Once the first stable Mac release ships, every
subsequent GitHub latest release must also carry a valid feed, or discovery
will fail safely until another such release is available.

## Updates and recovery

Only an installed Developer ID stable build with the expected HTTPS feed and
a public key exposes **SOS > Check for Updates…**. Debug, unsigned, development
and prerelease builds have no usable updater. Sparkle 2.11.0 checks manually;
there are no unattended downloads or installations. It requires a signed appcast
bound to `org.limpidd.sos.mac` and verifies the archive before extraction. No
fallback to an unsigned feed, key rotation or installer package is allowed.

Before checking, SOS takes an exclusive lock on this bundle's helpers directory
and checks for open helper executables, including detached daemons. If busy,
finish dictation and local jobs, disconnect all clients using that daemon and
retry after it exits. No process is killed. During an update, new launches of
this copy's daemon and speech helper are blocked. A prepared update may still
install when quitting, even if its final prompt was dismissed. Finish the update
or quit and reopen before starting new local work. Remote and other bundles'
workers are not stopped.

On download, signature or notarization failure, retain the previous app and
inspect Sparkle in Console. Retry only from a trusted copy. If the app will not
start, keep the previous verified DMG, compare its `SHA256SUMS`, verify its
signature and Gatekeeper assessment and drag the known-good copy back after all
workers exit. Do not remove XDG stores or Keychain entries. Back up session data
with the daemon stopped before rolling back and check schema compatibility;
restoring an older executable cannot downgrade a database. With lost update
keys, use a verified manual reinstall, never weaken validation.

## Evidence still required

- Fresh-user Finder installs on macOS 15 and the latest supported system without
  developer tools. Check local search, Git-backed work, microphone permission,
  optional dictation, remote pairing and coexistence with a running CLI daemon.
- Real Developer ID, notarization and offline staple checks for the app and DMG.
  Test signed upgrade between builds, refusal with active and detached helpers,
  interrupted downloads, bad feed or archive signatures, retry and rollback.
- Run hosted and interactive UI tests on the release revision. UI automation
  needs an interactive session; the CI action deliberately runs hosted tests only.
  Replay `python3 -B -m unittest discover -s .github` for path selection and
  draft checksum fixtures, then verify actual Actions artifacts and draft contents.
  Local ad hoc checks do not establish release readiness.
