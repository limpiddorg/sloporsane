# SOS web preview

A visual-only browser prototype that imports `sos_tui` directly from `../tui`.
The `sos-web` launcher still serves the existing Python/Textual comparison preview.
A separate native component workbench establishes the forthcoming web UI's design
system; it does not replace the launcher or implement session workflows yet.
The terminal distribution, appearance and normal launch command are unchanged.

## Native workbench

See [DESIGN.md](DESIGN.md) for the visual/interaction contracts, component-to-TUI
map and twelve-fixture parity checklist. Production primitives live in
`frontend/src/lib/`; `Gallery.svelte` imports those same components. There is no
backend connection, persistence, terminal subprocess, or live task in this gallery.

Requires Node 22.12+ (or a newer supported Node LTS), npm and Python 3.11+.
From the repository root:

```sh
node integrations/web/frontend/tasks.mjs install
node integrations/web/frontend/tasks.mjs dev
```

Open **http://127.0.0.1:5173**. This Vite workbench is independent of `sos-web` on
port 8000. Stop with Ctrl+C. All installed npm packages, npm/Vite caches and
production assets stay under `build-ai/`, without a source-tree `node_modules`.
`package-lock.json` pins the toolchain. For deliberate dependency changes, update
`frontend/package.json`, generate the lock with
`npm install --package-lock-only --ignore-scripts --prefix integrations/web/frontend --cache "$PWD/build-ai/npm-cache"`,
then run the install command again.

Vite generates CSS directly from packaged `sos_tui.visual_tokens` through
`sos_web.design_tokens`, using `python3` or `SOS_WEB_PYTHON`. No generated CSS is
checked in. Palette changes reload the development gallery. The token modules
require only Python's standard library; the generator never mounts Textual.
System UI/monospace fonts and local assets require no external runtime requests.

```sh
node integrations/web/frontend/tasks.mjs check
node integrations/web/frontend/tasks.mjs build
node integrations/web/frontend/tasks.mjs preview
```

The production output is `build-ai/web-dist/`; packaging it into `sos-web` is a
later step. `preview` also binds loopback port 5173. Optional `--port N` works for
both development and production preview commands.

After installing the Python browser group and Chromium as described under
**Checks**, the bounded native smoke is:

```sh
PYTHONDONTWRITEBYTECODE=1 build-ai/web-venv/bin/python -m unittest discover \
  -s integrations/web/tests -p test_design_tokens.py -v
PYTHONDONTWRITEBYTECODE=1 build-ai/web-venv/bin/python integrations/web/tests/gallery_smoke.py
```

It uses the installed Playwright Chromium against the production build, real
DOM controls and keyboard input. Reports and full-page 1440×900 / 1100×720
screenshots go to `build-ai/web-gallery-smoke/`. Token tests pin all original
terminal constants/CSS values and check supported WCAG text/focus/control-border
pairings. These checks do not establish full assistive-technology support or
native workflow parity; other browsers and OS behavior require separate checks.

## Headless native entry

After `node integrations/web/frontend/tasks.mjs build`, start `sos-web` as below
and open **http://127.0.0.1:8000/native/**. This separate development entry shows
the native connection state, not full Discussion/Implement workflows. The root
page remains the terminal comparison. Rebuild assets before restarting the server;
native assets are not packaged into the wheel yet.

The `/native/ws` endpoint uses one isolated in-memory fixture controller per
connection, without starting a Textual child. See [NATIVE.md](NATIVE.md) for the
versioned semantic state/actions, exact Origin policy, request bounds, lazy
historical data and browser-local draft identities. User text/files never enter
this protocol. Reload starts fresh; there is no automatic reconnection.

Focused controller/transport checks:

```sh
PYTHONDONTWRITEBYTECODE=1 build-ai/web-venv/bin/python -m unittest discover \
  -s integrations/web/tests -p test_controller.py -v
PYTHONDONTWRITEBYTECODE=1 build-ai/web-venv/bin/python -m unittest discover \
  -s integrations/web/tests -p test_native.py -v
```

## Launch

Requires `uv` and Python 3.11+ on macOS or Linux. From the repository root:

```sh
export UV_CACHE_DIR="$PWD/build-ai/uv-cache"
export UV_PROJECT_ENVIRONMENT="$PWD/build-ai/web-venv"
export UV_PYTHON_INSTALL_DIR="$PWD/build-ai/python"
uv sync --project integrations/web --locked
build-ai/web-venv/bin/sos-web --port 8000
```

Open **http://127.0.0.1:8000**. Stop the server with Ctrl+C. `--port` accepts
1–65535; 8000 is the default. `python -m sos_web --port 8000` is equivalent
when run with that environment's Python. There are deliberately no host,
daemon-socket, credential, or public URL options. The server binds only IPv4
loopback; this is not a supported public or reverse-proxy deployment.

The host page, renderer, and CSS are local. Fonts use installed monospace faces,
not Google Fonts or a CDN. Loading and ended states offer a fresh restart.

## Samples

| Session | Status | What to inspect |
| --- | --- | --- |
| Plan the search experience | Idle | Activity, tool details, Objective Plan drawer |
| Improve search results | Running | Discussion/Implement tabs, steps, Changes tree, historical diffs and explanations |
| Check keyboard navigation | Running | A second independent running indicator and its own draft |
| Review a refused action | Needs attention | Activity and the lazy refused-action/approval presentation |
| Slop · Long conversation | Idle | 40 synthetic turns, Markdown, code, tables, 40 lazy Activities, a compaction drawer, and a multiline draft |
| Sane · Discussion | Idle | Discussion before an Objective Plan exists |
| Sane · Plan draft | Idle | Shared split implementation-planning view and an editable draft |
| Sane · Validation | Running | Finalized substeps and technical-validation activity/progress |
| Sane · Human review | Needs attention | Historical diff, review chat, draft, and a correction proposal |
| Sane · Corrections | Needs attention | Corrected diff and two independently inspectable historical versions |
| Sane · Interrupted | Needs attention | Paused construction and the preview-only Continue control |
| Sane · Completed | Idle | Validated steps and the global conclusion |

Select sessions by clicking, or focus the sidebar and use arrows then Enter.
`New session` creates an empty **in-memory preview**, not a daemon session.
Drafts, the Discussion/Implement tab, and basic step/diff selection survive
switching within that browser connection. All source snippets and directory
entries come from fixtures; historical views never fill themselves from the
current checkout.

The sidebar uses one ellipsized title line and one status line per session, with
no blank spacer. Its dark `Sessions` heading has a yellow background spanning
the sidebar width, aligned with the workspace's top navigation.

These samples are independent snapshots, not a simulated workflow engine. The
long Slop conversation mounts its full fixture history; it exercises rendering
load, not daemon pagination or streaming. Sane samples open directly on their
relevant view so scrolling, typing, resizing, and session switching can be
compared before responsiveness optimizations. Synthetic tool output never runs.

## Interaction

- Type and paste text into the composer, including multiline text and file-looking paths. Paths are text, not uploads or host-file attachments.
- Open Activity, tool details, and Objective Plan drawers. Existing implementation links and tabs navigate locally.
- In Implement, click steps and use the visible Previous/Next diff and Toggle explanation controls. The shared arrow-key navigation, scrolling, and applicable modal dismissal remain available.
- Text selection uses the existing copy behavior through the browser clipboard. Clipboard access may need a browser permission; loopback is treated as a secure context by supported browsers.
- Submission, settings commands, construction, approval, and cancellation are disabled or show **Preview only** feedback without sending requests or losing drafts. External editor, updater, and native clipboard/attachment helpers are unavailable.
- Browser-reserved shortcuts such as Cmd/Ctrl+L, Cmd/Ctrl+T, Cmd/Ctrl+W, and Cmd+Q belong to the browser or OS. Use visible tabs and controls instead of relying on terminal-only shortcuts. Reload resets drafts and attachments, but restores the linked view.

This remains a terminal-style rendering in a browser, not a native DOM form UI.
Desktop-sized windows are the intended evaluation surface; mobile interaction
and assistive-technology support have not been established by these checks.

## Browser tools

Drop files or images onto the page, or use **Attach files**. The small tray shows
filename, size, raster-image thumbnails, and removal controls. Attachments belong
to the displayed Discussion or review draft, not the whole session. Selecting
another draft hides them; returning restores them. Inspection without an open
draft does not accept attachments. File contents stay in browser memory: no
upload, workspace write, persistence, or message submission occurs. Reload,
disconnect, and closing the page discard them. Limits are 10 files per draft,
10 MiB per file, and 25 MiB per page. Folders are rejected; SVG/HTML are listed
as files, not embedded.

The URL fragment follows session, Discussion/Implement, version, step, substep,
diff, plan/conclusion, and review visibility. Copy it to reopen the same fixture
view; browser Back/Forward navigate without restarting the preview. For example:

```text
http://127.0.0.1:8000/#session=sane-corrections&tab=implement&version=1&step=1&substep=1&diff=2
```

Positions are one-based. Invalid links report an error and retain the current
view (or select the initial sample on a fresh connection). A link to a new
preview session recreates only an empty draft. URLs contain no draft text,
filenames, or file contents and do not attach a real daemon session.

**Enable notifications** requests permission only on a click. Enabling is local
to this page; browser permission alone does not opt in. **Test notification** is
explicitly labeled as a test, never as task completion. Denied or unsupported
notifications leave the preview usable. The document title shows the selected
fixture's status, including when the page is in the background. There are no
automatic completion events or service workers because no real tasks run here.

These affordances use one local, dependency-free JavaScript file (about 8 KiB
unminified), with no framework, bundler, polling, or second connection. Textual
remains responsible for the workspace and validates navigation metadata over
the existing WebSocket. The adapter targets the pinned `textual-serve` protocol;
its renderer is unchanged. Browser connections must use the advertised
`http://127.0.0.1:<port>` origin. There is no tab-management feature.

## State and cost

`textual-serve` starts **one Python preview process per browser connection**, in
addition to the hosting server. Sample sessions are lightweight data inside that
process, with only one active shared workspace. Switching among samples does not
start another process, cancel work, or change their fixed status labels. Existing
spinners depict sample running work; no tasks are actually running.

Closing a connection or stopping the server ends its preview process. Restarting,
opening another tab, or reloading starts fresh fixtures and discards drafts and
attachments; the URL restores only the view. This does **not** demonstrate
persistence, reconnect, or background task survival.

Both packages use editable source from this checkout. Changes to shared TUI code
are imported by newly launched preview processes; reload the page to start one.
Already-running Python processes do not hot-reload source. Restart the server
after changing the launcher, template, or dependencies.

## Measured baseline

Observed on macOS 26.3.1 arm64, Python 3.14.6, Textual 8.2.8,
textual-serve 1.1.3, and Playwright 1.65.2 / headless Chromium 159.0.8154.6.
The viewport was 1440×900 (180×50 terminal cells), with one connection showing
the initial idle planning session. This was a fresh browser context, a ready
local server, and warm OS caches; installation and browser launch are excluded.

| Observation | Local result |
| --- | --- |
| Navigation to usable sample workspace | 1.105 s |
| Initial HTML + CSS + JS bodies | 521,715 bytes (about 509.5 KiB) |
| Browser-reported HTTP transfer total | 522,615 bytes |
| Bundled renderer JS body | 514,152 bytes |
| Server RSS / idle CPU | 52.4 MiB / 0.00% of one core |
| One preview app RSS / idle CPU | 73.4 MiB / 0.35% of one core |

CPU was sampled over three seconds. RSS is per-process resident memory, not
unique memory or allocation size. Browser/Playwright memory and CPU are **not**
included. Running-sample animations, window size, hardware, and browser choice
can change costs. These are local observations, not a benchmark or a claim of
universal superiority over a native web frontend.

The smoke covers typing, real browser clipboard copy/multiline paste, retained
drafts, Activity/tool and Objective Plan drawers, Implement/diff round trips,
long Slop history, the Sane stage views, resizing to 1100×720, preview-only
rejection, fresh restart, and cleanup on Quit, browser closure, and server
SIGTERM. It rejects external requests and browser/console errors. Other browsers,
headed OS shortcut behavior, mobile interaction, and accessibility remain
unverified.

The reproducible report and screenshots are under `build-ai/web-smoke/`; they
are generated verification artifacts, not runtime state. `scenario_ms` records
local end-to-end observations for opening the long conversation, entering the
whole sample typing string, the first observed scroll frame, and opening each
Sane stage. These include test-driver/polling overhead and are not per-keystroke
latencies or statistically established benchmarks. The table above records the
initial lightweight-preview baseline, before browser tools and their tray, not
the heavier conversation's cost. Current assets and terminal dimensions are
recorded in the smoke report.

Authentication, account/settings features, uploads, local or remote daemon
communication, real session/task lifecycle, persistence, reconnection, and
background execution are explicitly deferred.

## Checks

Focused launcher and Textual checks:

```sh
PYTHONDONTWRITEBYTECODE=1 build-ai/web-venv/bin/python -m unittest discover \
  -s integrations/web/tests -v
```

Real-browser tools are an opt-in development group, not runtime dependencies.
With the environment variables from **Launch** still set:

```sh
export PLAYWRIGHT_BROWSERS_PATH="$PWD/build-ai/playwright"
export TMPDIR="$PWD/build-ai/tmp"
mkdir -p "$TMPDIR"
uv sync --project integrations/web --locked --group browser
build-ai/web-venv/bin/python -m playwright install chromium
PYTHONDONTWRITEBYTECODE=1 build-ai/web-venv/bin/python integrations/web/tests/browser_smoke.py
```

The bounded headless-Chromium smoke uses real keyboard/mouse input and the
bundled browser renderer. It observes actual terminal WebSocket frames for text
assertions, and captures screenshots, local requests, resource measurements, and
process-cleanup results under `build-ai/web-smoke/`. It does not add a diagnostic
endpoint or a testing protocol to the application. Textual tests alone do not
replace browser verification.

The smoke also covers file drop/pick/remove, thumbnail rendering, attachment
limits and draft isolation, URL/history/reload, title state, and notification
permission handling. Notification API checks in headless Chromium do not verify
OS-level delivery. Other browsers and native OS notification presentation still
require manual verification.
