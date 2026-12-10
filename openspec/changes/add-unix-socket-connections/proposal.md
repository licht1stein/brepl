# Change: Support nREPL over Unix-domain sockets

## Why
Users running nREPL on a local Unix-domain socket need to connect without exposing a TCP port. brepl already exchanges bencoded messages over streams, so Unix sockets can reuse the existing protocol handling.

## Approval
Approved by the user in this session after review of endpoint precedence, hook scope, and environment limitations.

## What Changes
- Add `--socket PATH` and `BREPL_SOCKET` for explicit Unix-domain socket selection.
- Support expression evaluation, file evaluation, raw nREPL messages, and environment-based hook evaluation over the selected socket.
- Reject combining `--socket` with explicit TCP `-h` or `-p` options. Explicit TCP options override `BREPL_SOCKET`; otherwise the environment socket takes priority over TCP port files, TCP environment variables, and discovery.
- Skip all TCP endpoint resolution and discovery when a socket is selected. Resolve relative socket paths against the current working directory.
- Share connection setup and guarantee closure for both transports, including on errors.
- Preserve all existing TCP behavior when no socket is selected, including on platforms without Unix-domain socket support.
- Provide socket-path-specific connection diagnostics and a clear error when Unix sockets are unsupported. Do not silently fall back to TCP.
- Update documentation and tests, and regenerate the distributed executable.
- Do not add dependencies, socket autodiscovery, or a socket-path file convention.

## Impact
- Affected specs: cli-interface, file-evaluation, stop-hooks, packaging.
- Affected code: `src/brepl.clj`, shared transport code as needed, `src/brepl/lib/stop_hooks.clj`, tests, README, and generated `brepl`.
- Babashka's declared minimum version (1.12.213) must be checked for Unix socket support; the installed 1.13.230 supports Unix socket channel creation and stream adapters, but end-to-end communication remains to be tested.
- Existing ECA proposal work must be preserved, especially the balance-only invariant: no endpoint resolution or connection in that mode.
