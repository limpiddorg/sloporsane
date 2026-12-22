# CI and distribution

## Workflows

`.github/workflows/ci.yml` uses `.github/ci.py` to select checks for pull requests
against `main` and pushes since the last successful `main` run. This includes
changes from cancelled or failed pushes. Missing comparisons and unknown paths
select all CI jobs. Documentation-only changes run just the selection checks;
mobile has its own workflow.

Linux builds the host binaries once and shares them with the relevant parallel
jobs: Textual and installer tests, web and Chromium tests, live and packaged
browser checks, and Docker checks. Textual and Chromium each split discovered
test cases across three runners. The installer runs on the first Textual shard.
The design system needs no native binaries and runs alongside the host builds.
Both host platforms run native tests for
runtime changes and smoke-test each archive they build. The release workflow
publishes Kubernetes images and the Helm chart without starting a test cluster.
CI caches native
objects, Docker layers and tool dependencies, not passing test results.

Run CI manually to bypass path selection and include the full macOS integration
suites. `.github/workflows/release.yml` always builds and tests the exact commit
tagged `vMAJOR.MINOR.PATCH` (optionally with a prerelease suffix) on both hosts,
without relying on CI artifacts or cached native objects. Each host builds and
runs the native tests in parallel with packaging. The packaging job smoke-tests
its archive and shares that run's binaries and archive with the integration
suites without waiting for native tests. Both workflows use `.github/actions/build`
and `.github/actions/integration-tests`. The archive includes `sos`, the native `sos web` launcher/relay and the
shared daemon, without fixture pages or galleries. Web assets live in the single
`ghcr.io/limpiddorg/sos-web` image. No provider credentials are
needed. All project build, test and installation paths are under `build-ai/`.
The live browser workflow uses the real C++ transports and daemon with an isolated
deterministic local provider. Both host platforms check bundled native startup
with no Python or Node on PATH. Linux also builds the real Docker image and runs
the packaged browser through it, with only Docker on PATH. These are distinct
checks: a native-only pass does not establish that Docker networking works.

Supported release targets:

| Asset | Runner | Compatibility baseline |
| --- | --- | --- |
| `sos-macos-arm64.tar.gz` | `macos-15` (ARM64) | macOS 15 ARM64; older versions not guaranteed |
| `sos-macos-arm64.dmg` (optional Finder app) | `macos-15` (ARM64) | macOS 15+ on Apple Silicon |
| `sos-linux-x86_64.tar.gz` | `ubuntu-24.04` | glibc 2.39; older distributions not guaranteed |
| `sos-android.apk` | `ubuntu-24.04` | Android 8 (API 26) or later; remote daemon required |

There is no macOS Intel or Linux ARM64 asset. Bundles are not cross-compiled.
The macOS CLI archive is not Developer ID signed or notarized; Gatekeeper can
block downloaded software. Linux bundles are not static universal executables.

CI selects the Mac app separately. Every release tag runs its hosted tests and
verifies a development DMG. The one-day `mac-app-unsigned` artifact is never a
draft asset. With the repository variable `SOS_MAC_RELEASE=true`, a separate job
in the `macos-release` environment signs the app and DMG with Developer ID,
notarizes and staples both, then verifies them. See the
[Mac distribution guide](../integrations/macos/DISTRIBUTION.md) for signing
setup and Sparkle updates.

Alongside the host builds, read-only jobs build and test the versioned web images
and compile the Kubernetes daemon natively on Linux AMD64 and ARM64. Linux Docker
integration tests load the saved AMD64 image rather than rebuilding it. GHCR pushes
require all host and image checks, daemon builds, Android signing and, when enabled,
Mac signing to pass. Buildx uses the matching daemon binary from this run as the
`daemon-binary` context when assembling each Kubernetes image. Both tested web
images go to the same GHCR package using version/architecture tags. A versioned multiarchitecture manifest
joins them. `scripts/bind_web_image.py` binds the tested host archives to that
manifest's digest before checksums are generated. It only changes
`sos/_internal/sos_web/WEB_IMAGE`; the tested native binaries remain unchanged.
The binding step explicitly selects Python 3.12 through uv. Manual runs require
`tarfile.data_filter` (available in CPython 3.11.4+ and security backports); the
script refuses to open an archive if that capability is missing, never falling
back to unfiltered extraction. This is a release-tool prerequisite, not a change
to the application's Python minimum or standalone installation requirements.
No floating `latest` tag is selected at runtime. Existing version tags are not
intentionally overwritten; partial publication may require manual cleanup before
retrying a failed release. Only image publication jobs receive `packages: write`.

The package must be publicly readable before distributing a public release.
Verify its visibility in GHCR and anonymous pulls of both architectures. Do not
embed registry credentials in archives or ask users to paste them into SOS.
Container publication and macOS Docker Desktop behavior require actual remote
CI/local-engine verification, not just a successful Dockerfile edit.

After the image manifest is available, the release job creates a **draft** containing:

- Both archives, each containing the complete `sos/` directory.
- The signed `sos-android.apk` (not the unsigned intermediate or a debug APK).
- With `SOS_MAC_RELEASE=true`, `sos-macos-arm64.dmg` and, on stable tags only,
  the signed `sos-macos-appcast.xml`.
- `SHA256SUMS`, covering both archives, the APK, the installer template and any
  included Mac app assets.
- `install.sh.in`, the backend-rendered installer template.
- This distribution contract.

Publish the draft manually in GitHub after reviewing the notes and assets.
The draft job rejects missing or unexpected assets and verifies `SHA256SUMS`.
No release is created if a build, signing step or image check fails. Only the draft job has
`contents: write`; build jobs have read-only repository access. Existing releases
are not overwritten on reruns. If a draft needs rebuilding, delete that draft
explicitly before rerunning; do not replace already published version assets.
A tag does not have to wait for the separate main CI: the release workflow runs
all checks itself on the tagged commit. Use a commit from `main` when tagging.

```sh
git tag v0.1.0
git push origin v0.1.0
```

Release artifacts are retained for seven days. Published release assets
are the durable distribution source, not files committed into Git.

## Android Firebase configuration

Before tagging, set the **repository** Actions secret `ANDROID_GOOGLE_SERVICES_BASE64`
from the Firebase Android client configuration for `org.limpidd.sos.mobile` in
the shared relay's project. Do not use the relay's service account or a signing key.

```sh
base64 < /private/path/google-services.json | tr -d '\n' | gh secret set ANDROID_GOOGLE_SERVICES_BASE64 -R limpiddorg/sloporsane
```

The build job checks the packaged Firebase resources before signing. Local builds
can still omit `google-services.json`. The client configuration is extractable
from the APK; only the separate signing job uses the `android-release` environment.

## Android signing

Before tagging, configure the GitHub Actions environment `android-release` for
trusted `v*` tags only. Protect tag creation and store two environment secrets:

- `ANDROID_KEYSTORE_BASE64`: standard Base64 of a PKCS#12 keystore with one signing key.
- `ANDROID_KEYSTORE_PASSWORD`: the password for both the keystore and key.

Reuse the existing release key for updates. Only for a first distribution without
an existing key, generate it outside the checkout on a trusted machine and back up
the keystore and password securely. For example, with JDK 17:

```sh
keytool -genkeypair -keystore sos-release.p12 -storetype PKCS12 -alias sos \
  -keyalg RSA -keysize 4096 -validity 10000
base64 < sos-release.p12 | tr -d '\n' | gh secret set ANDROID_KEYSTORE_BASE64 --env android-release -R limpiddorg/sloporsane
gh secret set ANDROID_KEYSTORE_PASSWORD --env android-release -R limpiddorg/sloporsane
```

Gradle builds an unsigned release with the tag minus `v` as `versionName` and
the Release workflow run number as `versionCode`. Publish in increasing run
order; preserve the counter if replacing the workflow. A separate runner signs
the APK and prints its certificate fingerprint for comparison with the backup.
Check it before publishing. The website uses the stable asset name at
`https://github.com/limpiddorg/sloporsane/releases/latest/download/sos-android.apk`.
Enable that link only after the first stable release containing the APK is public.

## Backend rendering contract

The backend is not implemented in this repository. Its `/install` endpoint must:

1. Resolve a published release, never a draft, once for the request. Do not select
   archives and checksums independently using changing `latest` URLs.
2. Obtain `install.sh.in` from that release, not from `main`. Retain the template
   associated with old releases if their archive layout ever changes.
3. Replace `@@VERSION_BASE64@@` with the UTF-8 version encoded as standard Base64
   without line breaks, and `@@RELEASE_URL_BASE64@@` with the similarly encoded
   HTTPS base URL of that release's assets, without a trailing slash.
4. Require exactly one occurrence of each placeholder before rendering and no
   remaining placeholders afterward. Insert only Base64 characters, never raw
   request input or shell-escaped strings. Do not evaluate the template.
5. Serve the rendered bytes as plain text. Cache them by resolved version and
   download configuration; invalidate that cache when storage locations change.

Example values before Base64 encoding:

```text
version: v0.1.0
release_url: https://github.com/OWNER/REPOSITORY/releases/download/v0.1.0
```

The URL is backend configuration, not embedded in old templates. A repository
rename or storage move requires changing the backend mapping and preserving the
old release assets, not modifying those templates. Already downloaded/rendered
scripts retain their old URL. Do not inject authentication secrets into public
scripts; public installation requires publicly downloadable assets.

The user runs the rendered script with Bash, for example through `curl ... | bash`.
It first warns in English that the user's running SOS applications and daemon will
be closed. An interactive Yes/No selector reads `/dev/tty`, with **No selected by
default**. Enter on No cancels without writing or stopping processes; a missing
terminal is an error, never implicit approval. Left/Right changes the selection.
After successful download and extraction, confirmation permits SIGTERM for exact
`sos` and `sosd` process names owned by the current user. If they do not stop within
five seconds, installation fails without switching the launcher; no SIGKILL.
Other users' processes and unrelated terminal programs are not targeted.
The script detects its platform, downloads one archive and `SHA256SUMS`, requires
HTTPS even across redirects and checks the archive hash before extraction.
Base64 avoids shell syntax injection during substitution; it is not encryption.
The checksum detects corruption but is not a release signature and does not
protect against compromise of the distribution origin.

The complete bundle is installed under `$XDG_DATA_HOME/sos/app/<archive-sha256>/`
(or `~/.local/share/sos/app/` for unset/relative XDG), with `~/.local/bin/sos`
pointing to its launcher. No sudo or shell-profile edits. Old versions are retained;
a failed download or verification does not replace the current launcher.
Concurrent installers are rejected by a lock. An uncatchable termination may
leave `.install.lock`; remove it only after confirming no installer is running.

## Version and in-app updates

`SOS_VERSION` is a CMake cache variable, defaulting to `dev`. Release builds set it
from the validated Git tag; ordinary CI builds stay `dev`. The value is written
into the bundle, not inferred from the install directory or overridden at runtime.
It appears as `dev` or `vMAJOR.MINOR.PATCH` at the right of the tabs row, and in
`sos --version`.
For local testing (no installation into the real home is needed):

```sh
cmake -S . -B build-ai -DSOS_VERSION=v0.0.1
cmake --build build-ai --target build-tui
build-ai/tui/dist/sos/sos --version
# Launch this exact bundle, not a previously installed `sos` from PATH.
build-ai/tui/dist/sos/sos
# Restore development builds explicitly; CMake caches the value.
cmake -S . -B build-ai -DSOS_VERSION=dev
```

A `dev` build performs no update request. A stable version checks
`https://limpidd.com/api/releases/latest` once per TUI launch in the background.
The endpoint returns JSON `{"version":"v0.0.2"}` from the same validated release
and five-minute cache as `/install`, respecting backend release pinning. Drafts
and prereleases are not offered. Compare numeric major/minor/patch values; failures,
invalid responses, equal/older versions and unavailable network are silent.

The update dialog defaults to **Not now** and explains that all of this user's
SOS applications and daemon will close. Acceptance exits Textual and execs Bash
in the original terminal. Bash fetches `/install` over HTTPS and runs it with
`--yes --expected-version VERSION`: there is no second prompt. If the backend's
selected release has changed since confirmation, abort before installing. The
installer must advertise `# SOS_UPDATE_PROTOCOL=1`; older templates that do not
understand the confirmation/version arguments are rejected, not executed.
The independent Bash process is not named `sos`/`sosd` and survives their shutdown.
After installation, it execs `~/.local/bin/sos` in the originating workspace with
the same socket argument, resetting PyInstaller's environment. Other closed TUI
instances are not reopened. A failed install does not restart SOS; diagnostics stay
in the terminal and the previous launcher remains unchanged.

The backend code lives in the separate webapp repository; deploy its endpoint
before shipping a version that checks for updates. Existing `v0.0.1` bundles do
not gain in-app updating retroactively.

### Web updates

Stable packaged `sos web` launches reuse the same discovery and public installer.
Source/dev builds and explicit image overrides do not query release discovery.
The host launcher, not the container or `sosd`, owns a dedicated mTLS control
channel accepting only status reads and an explicitly accepted offer identity.
The browser never supplies a shell command, download URL or installation path.

The independent handoff requires `# SOS_WEB_UPDATE_PROTOCOL=1` and passes
`--yes --expected-version VERSION --web --status-directory PRIVATE_DIRECTORY`.
The installer verifies archive checksums and the embedded version, prepares the
image pinned by that archive's `WEB_IMAGE`, then coordinates native web shutdown
before stopping TUIs and the shared daemon. `.install.lock/activating` makes sosd refuse
new integrations and startup, and the web launcher refuse new launches, during the switch. Global interruption is announced;
there is no hot migration or automatic restart of every window.

The initiating launch returns on its original port, workspace and socket using
the new pinned image. Browser reload is explicit and warns before losing unsent
drafts/images. Only the saved conversation is attached; work is never replayed.
Operation state and `update.log` remain in `$XDG_STATE_HOME/sos/updates/` even after
temporary launch credentials disappear. A failed preparation keeps current
instances running. Failure after shutdown may require a manual restart; old
bundle files are retained, but a failed new launch is not automatically rolled back.
See [native web ownership](../integrations/web/NATIVE.md#host-updates) for scope,
authentication and recovery details.

## Local verification

```sh
bash -n scripts/install.sh.in
python3 -B scripts/test_installer.py build-ai/installer-tests
```

Installer tests simulate downloads and platform detection without accessing the
network or the real user home. Actual runner builds and GitHub release publication
must also be verified in Actions after the workflows are pushed.
