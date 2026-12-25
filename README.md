<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/sos-banner-dark.svg">
  <source media="(prefers-color-scheme: light)" srcset="docs/images/sos-banner-light.svg">
  <img alt="sos — AI code, human steering" src="docs/images/sos-banner-light.svg" width="100%">
</picture>

[![CI](https://github.com/limpiddorg/sloporsane/actions/workflows/ci.yml/badge.svg?branch=main)](https://github.com/limpiddorg/sloporsane/actions/workflows/ci.yml)
[![Version](https://img.shields.io/github/v/release/limpiddorg/sloporsane?label=version)](https://github.com/limpiddorg/sloporsane/releases/latest)
[![Interface: TUI](https://img.shields.io/badge/interface-TUI-05b07d)](#how-it-works)
[![License: SOS Community](https://img.shields.io/badge/license-SOS_Community-blue)](LICENSE)

An AI coding harness designed to make AI-generated code easier to understand.

**Free for personal use. Paid for businesses.** [License details](#license)

> [!NOTE]
> SOS is at an early stage of development: all help and ideas are welcome through issues and pull requests!

```sh
curl -fsSL https://limpidd.com/install | bash
```

The official SOS website is [limpidd.com](https://www.limpidd.com/).

Available for **macOS 15+ (Apple Silicon)** and **Linux x86_64 (glibc 2.39+)**.

Then run `sos` and use `/connect` to set up your model provider.

For the local browser interface, start your local Docker engine and run `sos web`
from your project. SOS prints the ready URL and opens it in interactive terminals
unless you pass `--no-open`. One GHCR image serves the web app;
a native host relay reaches the same Unix daemon, sessions and credentials as the
terminal interface. Plain `sos` does not require Docker. See
[the web integration](integrations/web/README.md) for launch and development options.

For **local dictation**, press **F8** in the terminal or tap the microphone in
the Android app. Android uses Nemotron 3.5 Q4 streaming (496 MB). The terminal
offers Whisper Base (60 MB), Small (190 MB, recommended) and Turbo (574 MB).
The first download needs internet access.
Recording and transcription happen on that device, not on the daemon. Review
the resulting draft before sending it. Audio is never uploaded.

## Why SOS

You can vibe code with SOS, but it's built for reading the implementation, not skipping it:
it's for people who don't want to ship code they don't understand.

## How it works

<table>
  <tr>
    <th align="left">Video demo: the Sane workflow</th>
  </tr>
  <tr>
    <td>
      <a href="https://www.limpidd.com/video.mp4"><img src="docs/images/sane-implementation.png" alt="Video preview: watch the Sane workflow walkthrough" width="100%"></a>
    </td>
  </tr>
  <tr>
    <td align="center"><a href="https://www.limpidd.com/video.mp4"><strong>Watch the video</strong></a></td>
  </tr>
</table>

SOS has two modes:

- **Slop** gives you the familiar chat-like experience: describe what you want and let the agent work.
- **Sane** breaks implementation into steps that make sense to a human, with explanations for each diff. You can read, approve, or challenge each step, and discuss or adjust it before moving on to the next.

<table>
  <tr>
    <td width="50%">
      <a href="docs/images/sane-implementation.png"><img src="docs/images/sane-implementation.png" alt="Sane implementation steps with explanations and validation" width="100%"></a>
    </td>
    <td width="50%">
      <a href="docs/images/sane-diff-review.png"><img src="docs/images/sane-diff-review.png" alt="Reviewing a code diff with its explanation in Sane mode" width="100%"></a>
    </td>
  </tr>
  <tr>
    <td align="center">Follow the implementation, step by step.</td>
    <td align="center">Read each diff and understand why it changed.</td>
  </tr>
</table>

In Sane or Slop Discussion, agents can delegate independent work to subsessions or use a
[one-off flow](docs/product-contracts.md#one-off-flows) for tasks with dependencies.
By default only the main agent can delegate. Raising the subsession depth lets
subsessions coordinate their own flows, still read-only in Sane Discussion.

## Persistent memory

Use the book in the web or mobile conversation header, or press **Ctrl+R** in
the terminal, to choose **Off**, **Read only** or **Read & Write**. Memory starts
off. Your choice is saved for this conversation and becomes the default for new
ones. Resuming another conversation restores its own choice.

**Global** memories follow you across projects. **Repository** memories follow
the current Git repository across worktrees, or the workspace folder outside Git.
Browse, edit or delete shared entries in **Settings → Memory** or `/memory`, even
when memory is off. Deletion affects every conversation that shares the entry.

Memory is local to the daemon, not model training or chat history. With reading
enabled, the chosen provider receives short summaries and can request details.
Turning memory off stops new memory access, not disclosure that already happened.
Never store secrets. See the [memory contract](docs/product-contracts.md#memory).

## Exploring source

Agents can request `read` with `outline: true` to see signatures and original
line ranges before reading selected bodies. `grep` can find syntax candidates
for definitions, methods and calls. The parsers run inside `sosd`, including
on remote hosts. No project setup or language server is needed.
See [source exploration](docs/outline.md) for examples and coverage.

## Contributing

For building from source or contributing, see [CONTRIBUTING.md](CONTRIBUTING.md).

## License

SOS is source-available under the [Slop or Sane Community License 1.0](LICENSE).
Individuals may use, modify and redistribute SOS on their own behalf outside
any business activity, subject to the license terms.

Businesses must obtain a paid commercial license before using SOS, including
for internal work by employees or contractors. Contact
[licensing@limpidd.com](mailto:licensing@limpidd.com).

Versions previously distributed under MIT, including
[v0.10.0](https://github.com/limpiddorg/sloporsane/blob/v0.10.0/LICENSE),
remain available under those terms.
