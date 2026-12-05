# Session export and sharing

A session can be exported from the header menu as Markdown or JSON and handed to the Android
share sheet.

## Endpoint

`GET /api/experimental/session/<id>/export` returns the server's `SessionTransfer` payload:

```json
{ "data": { "info": { "id": "ses_…", "title": "…", "time": { … } }, "messages": [ … ] } }
```

`ChatClient.exportSession()` reads it with a 60-second timeout (an export can be much larger than
a transcript page).

## Formats

**Markdown** — `SessionExport.sessionExportMarkdown()` follows the TUI transcript: a title header
with the session id and timestamps, then user text, shell blocks and assistant parts. Assistant
tool parts render the tool name, its JSON input and its text output; thinking parts are skipped.

**JSON** — `sessionExportJson()` pretty prints the unwrapped `data` object, which is the transfer
format another OpenCode client can import.

Both functions are pure and unit tested in
`app/src/test/kotlin/com/opencode/android/SessionExportTest.kt`.

## Sharing

`ChatScreen.exportCurrentSession()` writes the file to `cacheDir/exports/`, then opens an
`ACTION_SEND` chooser with a `FileProvider` content URI (authority `<applicationId>.files`) and a
temporary read grant. The file name comes from the session title with path separators and control
characters replaced, capped at 80 characters.

The cache copy is deliberately left in place: the receiving app reads the URI asynchronously, and
the file is small enough to be replaced by the system when space is needed.

## Limits

- Export is per session; there is no bulk export.
- The share sheet decides the destinations available on the device; this app does not implement a
  separate save-to-Files flow.
