# Native outline grammars

The daemon links the [Tree-sitter runtime](https://github.com/tree-sitter/tree-sitter) and the generated C parsers below. The first CMake configuration downloads tagged source archives and checks their SHA-256 digests. The exact tags, hashes and source directories are in [tree_sitter.cmake](../src/agent-runtime/cmake/tree_sitter.cmake). No Tree-sitter CLI, language servers or grammar downloads are needed at runtime.

| Upstream GitHub organization | Repositories |
| --- | --- |
| [tree-sitter](https://github.com/tree-sitter) | `tree-sitter-bash`, `tree-sitter-c`, `tree-sitter-cpp`, `tree-sitter-c-sharp`, `tree-sitter-rust`, `tree-sitter-go`, `tree-sitter-java`, `tree-sitter-javascript`, `tree-sitter-typescript`, `tree-sitter-python`, `tree-sitter-ruby`, `tree-sitter-php`, `tree-sitter-html`, `tree-sitter-css`, `tree-sitter-json` |
| [tree-sitter-grammars](https://github.com/tree-sitter-grammars) | `tree-sitter-kotlin`, `tree-sitter-lua`, `tree-sitter-yaml`, `tree-sitter-toml`, `tree-sitter-markdown` |
| [alex-pinkus](https://github.com/alex-pinkus) | `tree-sitter-swift` (tag with generated files) |

JavaScript includes JSX. TypeScript and TSX have separate parsers from the same repository. PHP uses the `php` grammar with opening tags, not `php_only`. Markdown uses only the block parser. Vue and Svelte combine HTML with script parsing, not dedicated framework grammars. Bash shares the parser used for command analysis.

## Redistribution

The runtime and these grammar packages are MIT-licensed. CMake collects their upstream copyright and permission notices, plus the runtime's Unicode notices, in `tree-sitter-notices.txt` at the build root. Include it when redistributing `sosd`. The standalone distribution places it under `sos/_internal/licenses/`; the daemon images place it under `/usr/share/doc/sos/`.
