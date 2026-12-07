# Answering questions from the agent

OpenCode lets the model ask the user a question through its `question` tool. The local server
turns that tool call into a **form request**; this app renders the request in the native chat
and posts the chosen answer back. This document describes the contract and the UI flow.

## Server contract

The app never talks to the `question` tool directly. It uses the same form routes as the
reference client (`anomalyco/opencode-android`, `server/.../live/LiveRequests.kt`).

| Step | Request |
|---|---|
| Read pending requests | `GET /api/form?location[directory]=<dir>` |
| Answer | `POST /api/session/<sessionID>/form/<formID>/reply` with `{"answer": {...}}` |
| Dismiss | `DELETE /api/session/<sessionID>/form/<formID>?message=<reason>` |
| Global form answer | append `?location[directory]=<dir>` to the reply route |

`GET /api/form` is location-scoped. A response item has this shape:

```json
{
  "id": "frm_…",
  "sessionID": "ses_…",
  "title": "Which database should I use?",
  "metadata": { "kind": "question" },
  "fields": [
    {
      "key": "database",
      "type": "string",
      "title": "Database",
      "description": "The engine for the new service",
      "required": true,
      "custom": true,
      "options": [
        { "value": "pg", "label": "PostgreSQL", "description": "Relational" },
        { "value": "sqlite", "label": "SQLite" }
      ]
    }
  ]
}
```

`metadata.kind == "question"` is what distinguishes a question from an ordinary form.
`sessionID` is `"global"` for requests that belong to no single session; the reply must carry
the location query in that case.

Field types the app understands:

| `type` | Answer shape |
|---|---|
| `string` (with `options`) | the selected option's `value` |
| `string` (no options) | the typed text |
| `multiselect` | array of selected `value`s, plus any custom text |
| `number` | a JSON number |
| `integer` | a JSON integer |
| `boolean` | `true` / `false` |
| `external` | `true` once the external step is done |

`custom: true` adds a free-form "Khác…" input next to the options. `required: true` means the
answer must not be blank.

## How the app discovers a request

1. `ChatEventStream` keeps an SSE subscription to `/api/event`.
2. Any `form.*` or `permission.*` event schedules a transcript refresh immediately, even when
   the event's `sessionID` is not the open session (a subagent can ask).
3. `refreshInternal()` reads the session, the transcript, `/api/form` and
   `/api/permission/request` in one background pass.
4. The pending list keeps the open session, its subagent descendants
   (`ChatClient.descendantSessionIds`, walked only when a foreign session id shows up) and
   `global` forms.
5. Pending forms and permissions are appended after the transcript rows, and the list scrolls
   to them when a new request arrives. While a question form waits, its running `question`
   tool row is hidden so the transcript paints one card with the prompt and its choices.

A slow poll (every 1.5 s while a run is active, plus a fallback when SSE is unavailable) keeps
the same state correct when a frame is missed.

The foreground service also polls these two routes for the known project directories, the open
and running ones first. A request that appears while its transcript is not on screen posts a
notification in the `Chat OpenCode` channel; the notification is dismissed when the server stops
listing the request (it was answered) or when the chat shows it. A turn that stops only because
it is waiting for an answer does not produce a separate "finished" notification.

## UI flow

A pending question is painted once: as a card in the transcript, with the full answer UI.
While the form waits, the running `question` tool row is left out of the transcript, so the
prompt and its choices are not repeated in a second card directly above. The card returns
as the answered tool call once the form settles. A failed transcript read keeps the running
tool row visible as the only cue.

A permission, or a form that is not a question, is also summarized in the compact dock
above the composer. The dock shows the first such request. **Trả lời** scrolls to the full
form card; the permission actions post the decision directly. Waiting prompts from the
inbox are listed after the request card; see [QUEUED_PROMPTS.md](QUEUED_PROMPTS.md).
Question choices stay in the transcript card, where every option has a full-width target.

`ChatAdapter.bindForm()` chooses between two presentations.

### Inline question (the common `question` tool shape)

A question with **one field that has options** is painted directly in the transcript card:

- the question title;
- one full-width outlined button per option (single choice);
- checkbox rows for `multiselect`;
- an optional "Khác…" text field for `custom`;
- **Bỏ qua** (dismiss) and, for multiselect/custom, **Gửi** (send).

Tapping a single-choice option submits the answer immediately. No dialog, no hidden choices.
The options are full-width buttons with a 44 dp minimum height and 6 dp between rows, so a
tap is not lost between two cards. The card is removed as soon as a reply or dismissal is in
flight; a second tap cannot post the same answer twice, and a failure puts the card back.

### Complex form

Everything else opens the existing modal dialog:

- text, number/integer, boolean and external fields;
- single choice as radio buttons;
- multiselect as checkboxes;
- custom text and multiline text;
- **one field per page** with a page counter, **Tiếp**, **Quay lại** and **Gửi** on the last
  page; a single-field form shows the same field with no paging controls;
- conditional fields: a field with `when` guards stays hidden until the answers it depends on
  match, and hidden fields are left out of the posted answer; a page whose field becomes hidden
  is skipped;
- required-field checking before send; the failing field's page is selected first.

Both presentations call `submitForm()`, which posts the reply and removes the request from the
local pending list optimistically. A later refresh reconciles the true server state. If the post
fails, the app re-reads `/api/form`: a request that is now gone counts as settled, otherwise the
card stays and the failure reason appears in the snackbar.

## Answer construction

The inline card builds the same `JSONObject` the dialog does:

```json
{ "database": "pg" }
```

For multiselect, unchecked values are omitted and the custom text, when non-empty, is appended
to the JSON array. Empty single-choice text does not send: the user must pick an option or type
something.

## Validation

The dialog checks server-side constraints before posting: required/blank, string
`minLength`/`maxLength`, `pattern`, number `minimum`/`maximum`, integer-ness, multiselect
`minItems`/`maxItems`, and the `email`/`uri` formats. A failure keeps the dialog open and shows
the reason in the snackbar. Date and date-time formats are not validated.

## Dismissal

`Bỏ qua` sends `DELETE /api/session/<session>/form/<formID>`. This is important: the agent's
`question` tool is blocked until the request settles, so leaving it unanswered would hang the
run. A dismissal lets the tool receive "the user dismissed this question".

## Tests

`app/src/test/kotlin/com/opencode/android/FormParserTest.kt` covers the parser boundary:

- a question keeps its options in declaration order;
- `isQuestion` comes from `metadata.kind`;
- `multiselect`, `minItems`/`maxItems`, `pattern` and numeric defaults survive parsing;
- `when` guards are parsed and `eq`/`neq` match scalar and multiselect answers;
- an ordinary boolean form is not treated as a question.

`ChatParserTest.kt` covers the transcript side: a `question` tool keeps its prompts, headers and
recorded answers.

UI bindings are exercised by the CI debug build; the repository has no instrumentation tests
for Views.

## Historical questions

An answered `question` tool stays in the transcript. `ChatParser.parseTool()` reads its
`input.questions` (prompt and header) and `metadata.answers` (one string list per question), and
`ChatAdapter.bindTool()` paints the prompts with their answers above the tool details. The block
stays visible when the card is collapsed, so the conversation keeps the decision; a failed call
shows "Đã bỏ qua", and a running one shows "Đang chờ trả lời…".

## Known limitations

- A child session's transcript opens as a normal session; it does not keep the parent's scroll
  position or a split-view header.
- Closing the form dialog discards answers that were not submitted.
