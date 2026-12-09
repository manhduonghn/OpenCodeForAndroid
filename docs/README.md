# Documentation index

Docs are grouped by how they should be read today. When a design doc describes an earlier
architecture, the doc keeps the history but says so at the top; the current implementation is
always the code under `app/src/main` and `native/`.

## Current reference

| Document | Topic |
| --- | --- |
| [OVERVIEW.md](OVERVIEW.md) | How the runtime works, packages, terminal, lifecycle, security and logging |
| [BUILD.md](BUILD.md) | Local builds, NDK, Android SDK and Robolectric notes |
| [APP_SHORTCUTS.md](APP_SHORTCUTS.md) | Launcher shortcut and text share target |
| [COMPOSER_AUTOCOMPLETE.md](COMPOSER_AUTOCOMPLETE.md) | `/` commands and `@` mentions in the composer |
| [FEATURE_PARITY.md](FEATURE_PARITY.md) | Feature matrix and roadmap against the reference client |
| [LIBRARY_FIXUPS.md](LIBRARY_FIXUPS.md) | Native libraries adjusted for bionic (including ripgrep) |
| [MEDIA_VIEWER.md](MEDIA_VIEWER.md) | In-app image, video and audio viewer |
| [QUESTION_ANSWERING.md](QUESTION_ANSWERING.md) | Inline question/permission forms |
| [QUEUED_PROMPTS.md](QUEUED_PROMPTS.md) | Sending while a run is streaming |
| [RUNTIME_PATH_HOOK.md](RUNTIME_PATH_HOOK.md) | Exec routing, loader, path map and native helpers |
| [SESSION_EXPORT.md](SESSION_EXPORT.md) | Session export |
| [SESSION_LINEAGE.md](SESSION_LINEAGE.md) | Parent/subagent session stacks |
| [TARGET_SDK_36_EXEC_SHIM.md](TARGET_SDK_36_EXEC_SHIM.md) | targetSdk 36 exec shim and FGS behaviour |
| [TERMUX_DAEMON_AND_API.md](TERMUX_DAEMON_AND_API.md) | Foreground service, watchdog, package environment, PTY and `pkg` |
| [VOICE_DICTATION.md](VOICE_DICTATION.md) | Microphone dictation into the composer |

## Implemented proposals

These describe work that has landed. They are still useful for the layout/behaviour rationale,
but the remaining checks need a device/emulator.

| Document | Status |
| --- | --- |
| [UI_REDESIGN_PROPOSAL.md](UI_REDESIGN_PROPOSAL.md) | Phases 0–5 implemented; static checks and CI build/unit tests pass; screenshot, contrast, TalkBack, font scale and rotation QA pending |
| [GITHUB_FILES_EDITOR_PROPOSAL.md](GITHUB_FILES_EDITOR_PROPOSAL.md) | Phases 1–5 implemented; build + unit tests pass on CI; device QA pending |

## Historical records

Kept as investigation history. Each has a status note at the top; do not read their
"current" sections as a description of today's code.

| Document | Why it is historical |
| --- | --- |
| [CORE_REWRITE.md](CORE_REWRITE.md) | Records the runtime/exec rewrite; all waves are complete and the WebShell was later replaced by native `ChatScreen` |
| [SESSION_RUNTIME_ENVIRONMENT.md](SESSION_RUNTIME_ENVIRONMENT.md) | Env/health contract is still current, but the WebView/SolidJS boot scripts and `webReady` flow are history |
| [PTY_C_PIPE_SUPPORT_RESEARCH.md](PTY_C_PIPE_SUPPORT_RESEARCH.md) | Pre-patch research; pipe mode (`create_pipe`/`wait`/`signal`/`set_metadata`) is implemented |
| [OPENCODE_SHELL_CAPABILITY_REPORT.md](OPENCODE_SHELL_CAPABILITY_REPORT.md) | Investigation of the `shell` tool; the pipe fix has landed |
| [LINUX_RUNTIME_AND_TOOLCHAIN_REPORT.md](LINUX_RUNTIME_AND_TOOLCHAIN_REPORT.md) | 2026-11-21 device/toolchain snapshot; APK builds now run on GitHub Actions |

## Scripts

`docs/scripts/` contains developer diagnostics used in the reports above.
