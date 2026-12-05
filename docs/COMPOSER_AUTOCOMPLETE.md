# Composer autocomplete

The composer recognises two triggers while the user types:

- `/` at the start of the message lists the slash commands of the current project directory;
- `@` anywhere in the message finds project files, subagents and skills for a mention.

The server remains the authority: this app does not keep a file index of its own. Suggestions come
from the same routes the reference client uses, so a command or file behaves identically after it
is picked.

## Endpoints

| Use | Request |
|---|---|
| Slash commands | `GET /api/command?location[directory]=<dir>` |
| File suggestions | `GET /api/fs/find?location[directory]=<dir>&query=<q>&type=file&limit=12` |
| Subagent suggestions | `GET /api/agent?location[directory]=<dir>` (mode not `primary`) |
| Skill suggestions | `GET /api/skill?location[directory]=<dir>` |
| Run a command | `POST /api/session/<session>/command` |
| Send a prompt with mentions | `POST /api/session/<session>/prompt` |

`ChatClient.commands()`, `findFiles()`, `mentionAgents()` and `skills()` parse the catalog
responses. `ChatClient.runCommand()` posts `{name, text, files?, agents?, skills?}`;
`ChatClient.sendPrompt()` accepts the same mention arrays alongside its inline attachments.

## Token detection

`ComposerTriggers.kt` has the pure part, so it is unit tested without Android:

- `composerTrigger(text, caret)` scans back to whitespace and only accepts a token that starts
  with `/` or `@`. A slash command is only valid at the start of the message (`"please /x"` does
  not trigger it), and `user@example.com` is not a mention because the token starts with `u`.
- `splitSlashCommand(text, chosen, catalog)` returns the command name and its trimmed arguments
  only when the command is known. Otherwise the text is sent as an ordinary prompt.

## UI flow

Picking a suggestion replaces the active token and leaves the caret after a trailing space.

- **Command** (`/review`) — remembers the selected name so the next send calls `runCommand`
  even if the catalog has not finished loading. Arguments are whatever follows the name.
- **File** (`@src/Main.kt`) — the display text stays a readable `@path`, while a structured
  `files` entry carries `file://` (percent-encoded absolute path), the file name, the relative
  path and the `mention` span. The model resolves the real file; the transcript still shows the
  short token.
- **Agent / skill** (`@review`, `@deploy`) — the picked subagent or skill is sent in `agents` /
  `skills` with its id and mention span. Files are listed first, then agents and skills, and the
  combined list stops at six rows.

Commands are cached once per project directory. File results are cached by directory and query
(the cache is cleared past 40 entries); agents and skills are cached per directory, and a late
response never paints over a newer query.

## Limits

- Suggestions are capped at six rows; file lookups stop at 12 server results.
- A draft restored from preferences keeps its text but not the mention metadata, so re-pick a
  file, agent or skill with `@` if a draft is resumed after switching sessions or restarting the
  app.
- A slash command typed so fast that the catalog never loaded is sent as a normal prompt. Picking
  the command from the list is the reliable path.
- `@session` mentions from the reference client are not offered yet.

## Tests

`app/src/test/kotlin/com/opencode/android/ComposerTriggersTest.kt` covers trigger detection,
`@`-in-email rejection, command splitting and `file://` percent encoding. The endpoint shapes and
the view binding are exercised by the CI debug build.
