# Native workload measurements

From the repository root, after [building the runtime](README.md):

```sh
DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer python3 -IB integrations/macos/Tests/benchmark.py
```

Append `sessions`, `history`, `diff` or `flows` to rerun only those workloads.
The script compiles the Mac sources with `swiftc -O -whole-module-optimization`
for arm64 macOS 15, replacing the app entry point and omitting the updater.
It does not launch a GUI. Use a short checkout path for the Unix socket.

- `sessions` connects one watched catalog and 20 `ReadingPane` instances to `build-ai/macos/runtime/Helpers/sosd`. Each submits one immediate turn to a loopback Chat Completions fixture. The harness verifies 20 distinct completed histories, detaches all readers, reopens all 20 and refreshes the latest pages together. The workspace, socket, `HOME` and XDG stores are disposable under `build-ai/`. No provider account is used.
- `history` feeds 100 overlapping windows of 20 messages to `HistoryDecoder`, including Markdown and Swift code blocks. The windows span 1,010 distinct messages.
- `diff` reconstructs a 50,000-line `SnapshotDocument` with 5,000 replacements and separately highlights all 55,000 displayed rows.
- `flows` assembles 27 chunks with `FlowTransfer`, decodes 10,000 jobs through `FlowSnapshot` and checks the unread count.

## Reference run

Apple M4 (Mac16,1), 10 cores, 24 GiB, macOS 26.3.1 (a) build 25D771280a,
Swift 6.3.3, `5671fde6` with uncommitted Mac changes. Release `sosd` SHA-256:
`d59b8a9b4f16cde69344d79840891083889bfe6f34074a36028a8c75f55fa95b`.

| Workload | Runs | Median wall ms | CPU ms | Footprint MiB | Interrupt wakeups | Energy mJ |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 20 turns | 1 | 205.46 | 70.22 / 199.28 | 6.31 / 12.84 | 82 / 21 | 123.06 / 553.07 |
| 20 reattachments | 1 | 103.59 | 32.10 / 106.48 | 6.50 / 13.20 | 40 / 5 | 64.63 / 355.23 |
| 20 latest pages | 5 | 13.41 | 44.17 / 56.90 | 6.69 / 13.25 | 28 / 51 | 145.12 / 246.77 |
| History traversal | 5 | 68.86 | 269.52 | 22.70 | 0 | 1017.09 |
| Diff reconstruction | 5 | 47.66 | 228.19 | 19.97 | 0 | 1016.05 |
| Diff highlighting | 5 | 180.02 | 859.05 | 63.75 | 0 | 4565.75 |
| Flow snapshot | 5 | 43.70 | 217.99 | 23.27 | 0 | 1209.74 |

Pairs are **native client / daemon**. Wall time covers the whole batch, not
one reader; readiness checks poll at 1 ms. `proc_pid_rusage` reports CPU,
interrupt wakeups and estimated energy **summed across runs** and physical
footprint at the end. The script also prints process lifetime peak footprint.
Each named workload starts a fresh client process. Fixture generation is
outside the timers but affects memory. Python, Git subprocesses, window
rendering and frame stalls are not included in the process counters.

## Launch and idle

Use a separate measurement bundle and leave its window in front. The script
creates disposable stores, starts a fresh bundled daemon on each launch and
waits for both a visible window and the first catalog. The first launch uses
empty stores, not flushed OS caches. Five warm launches reuse those stores.

```bash
export DEVELOPER_DIR=/Applications/Xcode.app/Contents/Developer
products="${SOS_MAC_PRODUCTS:-$PWD/build-ai/macos/Xcode/Build/Products}/Measure"
xcodebuild -project integrations/macos/SOS.xcodeproj -scheme SOS \
  -destination 'platform=macOS,arch=arm64' -configuration Release \
  -derivedDataPath build-ai/macos/Xcode CONFIGURATION_BUILD_DIR="$products" \
  SWIFT_ACTIVE_COMPILATION_CONDITIONS=SOS_MEASURE \
  PRODUCT_BUNDLE_IDENTIFIER=org.limpidd.sos.mac.measure build
python3 -IB integrations/macos/Tests/measure-launch.py "$products/SOS.app"
```

On the reference Mac above, the first launch took **1,951 ms**, with a warm
median of **637 ms**. The last process was sampled for 30 seconds in each state,
after two seconds to settle. CPU is a percentage of one core. Pairs are
**app / daemon**; the counters exclude WindowServer and GPU work.

| State | CPU % | Footprint MiB | Interrupt wakeups | Package idle wakeups |
| --- | ---: | ---: | ---: | ---: |
| Connected workspace, animated ASCII water at 12 Hz | 2.432 / 0.002 | 147.52 / 2.05 | 1160 / 6 | 30 / 0 |
| Window closed, menu bar only | 0.015 / 0.002 | 85.84 / 2.13 | 29 / 6 | 0 / 0 |

The water stops ticking when hidden or inactive. Reduce Motion uses the bundled
still. These measurements do not establish frame pacing or total system energy.
