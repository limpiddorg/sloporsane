# Source exploration

For a large unfamiliar file, ask for a map before spending context on code:

```json
{"filePath":"src/session.cpp","outline":true}
```

Example `read` detail:

```text
12-380  class SessionManager
  44-89  void createSession(const Config& config)
  91-156  void resumeSession(SessionId id)
402-438  static bool canResume(const Session& session)
```

These are **inclusive, 1-based source lines**, not rows in the result. To inspect
the first method, call `read` with `{"filePath":"src/session.cpp","offset":44,"limit":46}`.
Read the actual code before editing. A signature is not a body, the same line
can contain multiple declarations and files can change between calls.
For small files and known locations use ordinary `read` directly. `outline` is
off by default. When true it cannot be combined with `offset`, `limit` or
`ranges`. Directories, attachments and binary rejection follow ordinary `read`.

## Structural grep

`grep` still uses regex unless `structural` is provided. Supply an exact,
case-sensitive simple name, not a regex or a qualified path:

```json
{"structural":"definition","pattern":"createSession","path":"src"}
{"structural":"method","pattern":"SessionManager","include":"*.cpp"}
{"structural":"call","pattern":"createSession","path":"src/session.cpp"}
```

`definition` includes declarations and overloads. `method` names the owner,
not the method. `call` looks for syntax nodes, not strings or comments. Results
give candidate locations, names, lexical scopes and compact context. This is
not reference resolution or rename: aliases, macros, dynamic dispatch, qualified
free functions and homonyms can cause missing or ambiguous candidates.
Use ordinary `grep` for arbitrary text, imports and unsupported syntax.

Directory search uses the existing ripgrep dependency, with a literal prefilter,
the path and include glob, Git exclusions and at most 128 candidate files.
The result is limited to 100 matches and 50 KiB of rows. A partial parse,
skipped file or truncated scan is reported separately from zero matches.
Narrow the path or include filter to continue. No index is built or saved.

## Coverage

Extensions are case-sensitive. These are the main structural rules, not a
guarantee that every valid language construct produces a symbol.

| Source | Selection | Typical outline |
| --- | --- | --- |
| C | `.c` | Functions, prototypes, structs, enums |
| C++ | `.C .cc .cpp .cxx .h .hh .hpp .hxx .ipp .inl` | Namespaces, classes, templates, methods, constructors and declarations; `.h` uses C++ |
| C# | `.cs` | Namespaces, types, records, constructors and methods |
| Rust | `.rs` | Modules, functions, structs, enums, traits and impls |
| Go | `.go` | Named types, functions, receivers and interface methods |
| Java | `.java` | Types, constructors and methods |
| Kotlin | `.kt .kts` | Classes, objects, nested functions and methods |
| Swift | `.swift` | Types, protocols and functions |
| JavaScript / JSX | `.js .mjs .cjs .jsx` | Classes, exports, methods, functions and assigned arrows |
| TypeScript / TSX | `.ts .mts .cts .tsx` | JavaScript structures, interfaces, signatures, aliases and namespaces |
| Python | `.py .pyi .pyw` | Classes and functions including decorators and nested definitions |
| Ruby | `.rb .rake` | Modules, classes, methods |
| PHP | `.php .phtml` | PHP with opening tags; namespaces, types and functions |
| Lua | `.lua` | Named functions |
| Bash | `.sh .bash` and `.bashrc`, `.bash_profile` | Functions and literal command names for calls |
| Svelte / Vue | `.svelte .vue` | Inline scripts only, including setup and module scripts |
| HTML | `.html .htm` | First three element levels, inline scripts |
| CSS | `.css` | Rule selectors |
| JSON / YAML | `.json .yaml .yml` | Top-level mapping keys, not values |
| TOML | `.toml` | Top-level keys and table sections |
| Markdown | `.md .markdown` | Headings with section ranges, not fenced code |

Components use the HTML grammar to locate script regions, then parse JS/JSX,
TypeScript or TSX at the original line offset. This does not parse template
expressions, directives or styles, follow external scripts or run preprocessors.
Missing or unsupported component scripts cause fallback; HTML recovery may
mark a component partial. Data and markup structures are not program symbols.

## Limits

Parsing runs on the tool worker where `sosd` reads the file. The same permission
checks, isolated checkout and historical path mapping apply. Clients display
recorded results, not a fresh parse. No project code, LLM, server, client plugin
or runtime grammar download is used. See [sources and licenses](outline-languages.md).

The parser accepts up to 512 KiB per file and 16 KiB per line, with two active
analyses per process. Each has a cooperative two-second budget, 16 embedded
scripts, 128 traversal levels, 150,000 visited nodes and 300 returned symbols.
The outline stops at 24 KiB of rows; long signatures are shortened around 240
UTF-8 bytes. Trees and parsers are released after each request. Recoverable errors
yield a partial outline. A successful empty map says so. Unsupported languages,
oversized input and unsuccessful parses return a marked text preview (at most
50 KiB of input and 2,000 lines, with ordinary line clipping). Cancellation,
permission refusal and I/O errors do not trigger this fallback.

## Local verification

On Linux x86_64, a native `ReadTool` test driver reading
`src/daemon/session/session_history_view.cpp` returned 27,607 bytes of model
output for an ordinary read and 2,080 bytes for the outline (including the
local path). Reading `activityItem` with `offset=316, limit=72` returned its
complete body through line 387. In that run the driver's RSS was 4,056 KiB
before reading, 8,980 KiB after the first ordinary read and outline, and
11,732 KiB after five more outlines and six concurrent requests. These are
single-process observations, not a daemon baseline or a memory guarantee.
Grammar fixtures and Bash analysis tests also ran in a network-disabled Linux
container with no commands on `PATH`. Directory search still uses ripgrep.

## Version integration

This implementation uses ordinary `offset` and `limit`. When integrating the
versioned reader, use its shared full-file version on the unmodified bytes in
`outline::read` and structural grep's `searchFile`, never on a signature or
summary. Keep the header out of `display.text` and Activity titles. Route text
fallback through the versioned reader. Verify equal tags for outline, ranges
and grep, then change a hidden body and verify stale edit rejection.
