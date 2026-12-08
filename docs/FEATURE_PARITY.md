# Feature parity with `anomalyco/opencode-android`

This document tracks how this app (a self-contained Android runtime for OpenCode) compares
with the reference Android client at
[`anomalyco/opencode-android`](https://github.com/anomalyco/opencode-android) (branch `dev`).
It is a living document: update the matrix when a feature lands, and keep the rationale for
features that do not apply to this product.

## The two products are not the same

| | This app (`OpenCodeForAndroid`) | Reference (`anomalyco/opencode-android`) |
|---|---|---|
| Server | Runs the full OpenCode runtime inside the app, in its own Linux prefix | Connects to an OpenCode server on a computer |
| Install | No Termux, no root; downloads packages and the npm binary | Pair with a desktop (`opencode pair --remote`) |
| UI | Kotlin Views, Material 3 | Kotlin + Jetpack Compose, Material 3 Expressive |
| Scope | Local workspace: chat, files, editor, terminal, git, GitHub | Remote workspace: chat, media, voice, sharing, notifications |
| Spec | This README and `docs/` | The iOS OpenCode app, file by file in `docs/parity` |

Because the server location differs, some reference features are **not applicable** here
(pairing, multiple remote servers, push notifications about a remote computer). Those are
marked `n/a` rather than "missing".

## Status legend

- **Done** — implemented and covered by the app's own tests or CI build.
- **Partial** — the core exists, but a reference behaviour is missing.
- **Missing** — not implemented yet.
- **n/a** — does not apply to the local-runtime product.

## Matrix

### Runtime and lifecycle

| Area | Status | Notes |
|---|---|---|
| Install packages without Termux | Done | `.deb` download, SHA-256 verification, path rewriting, ELF shebang patching |
| Download and launch OpenCode | Done | npm platform package, `sha512` check, relocated glibc loader |
| Boot/keep-alive/watchdog | Done | Foreground service, boot receiver, pkg receiver, watchdog |
| Update OpenCode | Done | `OpenCodeRelease` + `UpdatesController` |
| Update the app itself | Partial | Release check exists; compare with the reference's in-app update flow |
| Remote servers / pairing | n/a | The server always runs in this app |
| Multiple servers | n/a | One local server; sessions may target different project directories |
| Diagnostics / crash reports | Partial | Reference has a diagnostics journal and problem-report sheet; this app deliberately keeps no diagnostics files |

### Sessions and drawer

| Area | Status | Notes |
|---|---|---|
| Session list, create, rename, archive, delete | Done | Native drawer in `ChatScreen` |
| Search sessions | Done | By title or project directory |
| Session lineage / subagents | Partial | A `task`/`subagent` tool opens its child transcript in place; the session menu lists direct children with a running marker, and a header back button returns. No global background-work panel or per-child stop yet; see [SESSION_LINEAGE.md](SESSION_LINEAGE.md) |
| Unread/badge state | Partial | The session chooser marks sessions changed after their per-session read watermark and shows an unread count; no launcher icon badge |
| Inbox sidebar / saved filters | Missing | Reference experiment |
| Share a session | Done | Header menu exports Markdown or JSON through the system share sheet; see [SESSION_EXPORT.md](SESSION_EXPORT.md) |

### Transcript

| Area | Status | Notes |
|---|---|---|
| User/assistant text, Markdown, code | Done | Native `MarkdownRenderer` |
| Reasoning / thinking blocks | Done | Collapsible |
| Tool rows (shell, patches, todos) | Done | Compact inline rows grouped under “Đã dùng N công cụ”, with a per-kind glyph and one-line target; the body opens the shell output, unified diff or todo list on tap, and long shell output folds to a screenful with a show-all control until the reader asks for more. Code Mode `execute` calls are flattened into the `metadata.toolCalls` they ran, and `metadata.files` changes keep an Edit row. A running shell also gets a floating capsule that opens its live output sheet with a stop button (`DELETE /api/shell/{id}`); several shells open as a list. |
| File/image attachments in prompts | Done | `data:` URIs + `displayText` |
| Live streaming refresh | Done | SSE + debounced transcript read; a reply keeps its completed Markdown blocks and only repaints the block that grew, while the reader is at the bottom the transcript follows each new line by the height it gained, and only an actual drag/fling away from the bottom stops it (the jump button returns) |
| Token/cost/duration footer | Done | On the final assistant text part |
| Compaction and error notices | Done | `ChatRow.Note` |
| Historical `question` tool result | Done | Rendered as a card with the prompts and the recorded answers (`ToolCallData.questions`/`questionAnswers`) |
| Subagent transcript stack | Done | A `task`/`subagent` card's **Mở phiên con** button opens the child session; the header back button walks the stack; see [SESSION_LINEAGE.md](SESSION_LINEAGE.md) |

### Composer

| Area | Status | Notes |
|---|---|---|
| Text input + send + stop | Done | |
| File attachments | Done | Picker, size cap, inline `data:` upload |
| Model picker | Done | Includes variants |
| Agent picker | Done | |
| Slash commands / autocomplete | Done | `/` lists `GET /api/command` and sends through `POST /api/session/<id>/command` |
| `@file` / `@agent` mentions | Done | `@` finds files, subagents and skills and sends structured `files`/`agents`/`skills` mentions; session mentions are not listed |
| Draft persistence per session | Done | Each session keeps its unsent composer text in preferences; the last session is also remembered |
| Queued prompts while running | Done | Send during a run asks steer vs queue; the inbox dock promotes, demotes or cancels waiting prompts; see [QUEUED_PROMPTS.md](QUEUED_PROMPTS.md) |
| Voice dictation | Partial | Mic button runs the system `SpeechRecognizer` with live partial results into the composer; no background recording, lock or audio levels yet; see [VOICE_DICTATION.md](VOICE_DICTATION.md) |
| Request dock in the composer | Done | Permissions and non-question forms dock above the composer: reject/once/always for a permission, **Trả lời** for a form, plus waiting prompts. Questions are answered once in their transcript card |

### Questions, permissions and forms

| Area | Status | Notes |
|---|---|---|
| Permission requests (reject / once / always) | Done | |
| Form requests (`/api/form`) | Done | See [QUESTION_ANSWERING.md](QUESTION_ANSWERING.md) |
| Single-choice question answered inline | **Done (this change)** | One-field questions paint their options directly in the transcript card; the running `question` row is folded into it so the prompt is not painted twice |
| Multiselect + custom answer inline | **Done (this change)** | Checkboxes and a "Khác…" field with a send button |
| Complex multi-field forms | Done | Modal form dialog with typed inputs |
| Conditional fields (`when`) | Done | Dialog hides a field until its guard matches the answers so far; hidden fields are not submitted |
| Field validation | Done | Required/blank, pattern, min/max length, min/max number, multiselect counts, email and URI formats; date/date-time formats are not checked |
| Multiple question pages | Done | A multi-field form dialog shows one field per page with a page counter, "Tiếp" / "Quay lại" and "Gửi" on the last page; conditional fields are skipped |
| Questions from subagent sessions | Done | Pending lists include the open session's descendants (`descendantSessionIds`) |
| Form reply retry / settle detection | Done | A failed reply re-reads `/api/form`; if the request is gone the answer landed, otherwise the form stays with a snackbar |

### Workspace tools (this app only)

| Area | Status | Notes |
|---|---|---|
| Files browser | Done | |
| Text editor + Markdown preview | Done | Native renderer, sandboxed preview |
| Terminal | Done | Native PTY + emulator |
| Git changes/diff | Done | |
| GitHub repos/files | Done | |
| Image preview | Done | |
| Browser | n/a / Missing | Reference embeds a full browser; this app opens external links |
| Media viewer (video/audio galleries) | Partial | Video plays in a `VideoView` with the platform controller and audio has play/seek controls; no gallery, subtitles, PiP or background audio yet; see [MEDIA_VIEWER.md](MEDIA_VIEWER.md) |

### System integration

| Area | Status | Notes |
|---|---|---|
| Foreground service + notification | Done | |
| App shortcuts / share targets | Partial | A **Phiên mới** launcher shortcut and a `text/plain` share target start a new session, the share text landing in the composer; files, App Actions and widgets are still missing; see [APP_SHORTCUTS.md](APP_SHORTCUTS.md) |
| Push notifications for remote prompts | n/a | Local server |
| Screen-awake during a run/call | Done | `ChatScreen.updateScreenAwake` holds `FLAG_KEEP_SCREEN_ON` while a reply streams on the visible chat |
| Voice calls | Missing | Reference feature |

### Design and accessibility

| Area | Status | Notes |
|---|---|---|
| Material You / dynamic color | Done | |
| Day/night | Done | |
| Motion/reduce-motion | Done | Transcript entrance/stream/settle motion and a pulsing run dot; `ValueAnimator.areAnimatorsEnabled()` honours the system "Remove animations" setting |
| TalkBack labels | Partial | Semantic labels are present but not audited like the reference |
| Localisation | Partial | Mixed Vietnamese UI strings and English docs/README |

## Roadmap

Priorities are ordered by how much they block normal use of the local runtime.

1. **Question/permission answering** — inline options, multiselect/custom answers, validation,
   conditional fields, paged forms, subagent questions and the composer request dock have landed.
2. **Composer parity** — slash commands, `@file`/`@agent`/`@skill` mentions, queued prompts and a
   basic dictation control have landed; next are the reference's hold/lock dictation and audio
   levels.
3. **Transcript parity** — the answered `question` tool result, the subagent transcript stack and
   unread state have landed.
4. **Session drawer** — unread markers, archived page, bulk actions.
5. **Media** — image/file viewer and an in-app video/audio player have landed; next are
   galleries and thumbnails.
6. **Settings** — a single settings surface for theme, model defaults, agent defaults,
   experimental flags.
7. **Voice** — dictation first, then live calls (only if the local runtime can host them).

## How to update this document

1. Verify the reference behaviour in `anomalyco/opencode-android` (`feature/…`, `server/…`,
   `docs/parity/…`).
2. Change the matrix row and add a one-line note with the file or endpoint involved.
3. Add or update the focused design doc under `docs/` when the feature has its own contract.
4. Link tests: JVM tests live in `app/src/test/kotlin/com/opencode/android/`.
