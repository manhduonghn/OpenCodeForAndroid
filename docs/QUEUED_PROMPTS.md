# Queued prompts

A prompt sent while the agent is already working can either join the current run or wait for it
to finish. The native chat exposes both through the send button.

## Delivery modes

`POST /api/session/<id>/prompt` (and `…/command`) accept an optional `delivery`:

| Value | Meaning |
|---|---|
| `steer` | Interrupt the current step and handle this prompt in the same run. |
| `queue` | Hold the prompt until the current run settles, then send it. |

When the run is idle the field is omitted, so an ordinary send behaves exactly as before.

Tapping **Gửi** while the session is running opens a small chooser:

- **Chèn ngay** sends `delivery: "steer"`;
- **Xếp hàng** sends `delivery: "queue"`;
- **Huỷ** leaves the draft untouched.

A queued prompt is not added to the transcript optimistically: it is not part of the transcript
until the server promotes it, so the dock is the only place it appears before then.

## Inbox

`GET /api/session/<id>/inbox` returns the admitted prompts that have not run yet:

```json
{ "data": [
  { "id": "in_…", "type": "prompt", "delivery": "queue",
    "payload": { "text": "…", "metadata": { "displayText": "…" } } }
] }
```

`ChatParser.parsePendingInputs()` keeps `prompt` and `compaction` rows, skips the transient `move`
and `synthetic` rows, prefers `metadata.displayText` over the raw model text, and defaults a
missing delivery to `steer`. The inbox is read on every open and refresh, alongside the
transcript page.

## Dock actions

The first three waiting prompts are listed above the composer. Each row shows its delivery and
two actions:

- **Chèn ngay** / **Xếp hàng** calls
  `PATCH /api/session/<id>/inbox/<input>` with `{ "delivery": "steer" | "queue" }`;
- **Huỷ** calls `DELETE /api/session/<id>/inbox/<input>`.

Both endpoints are idempotent enough for a retry: V2 answers `204` for an item that is already
gone, and a change to the delivery the row already has is a no-op. The dock reads the inbox again
shortly after either action instead of guessing the new state.

## Limits

- Compaction rows are hidden from the dock (the user did not write them), but they still arrive
  through the inbox parser.
- The dock shows at most three waiting prompts; the rest remain in the server's inbox.
- There is no offline outbox: a send that cannot reach the server is surfaced as a failure and the
  text is put back in the composer.
