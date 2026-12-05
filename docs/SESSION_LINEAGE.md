# Session lineage and the subagent stack

A `task` (older servers may call it `subagent`) tool call spawns a **child session**. This app
opens that child transcript in place, the same way the reference client does, and keeps a back
stack so the parent is one tap away.

## Where the child ID comes from

The server puts the child session ID on the tool call's metadata:

```json
{
  "type": "tool",
  "name": "task",
  "state": {
    "status": "completed",
    "metadata": { "sessionID": "ses_child…" }
  }
}
```

`ChatParser.parseTool()` copies `metadata.sessionID` into `ToolCallData.sessionID`. The adapter
only uses it for `task`/`subagent` calls; other tools may carry unrelated session-shaped
metadata. The parser is covered by `ChatParserTest.subagentToolRemembersItsChildSession`.

## Opening a child

- A `task`/`subagent` tool card shows **Mở phiên con** as soon as the metadata names a child.
- The session overflow menu has **Phiên con**, which lists the direct children of the open
  session with a running marker. Tapping one opens it through the same path as the tool card.
- Tapping a child calls `ChatScreen.openChildSession(id)`:
  1. the current session ID is pushed on `sessionStack` (once, so a repeated tap does not grow
     the stack);
  2. `openSession(id, keepStack = true)` loads the child transcript exactly like any other
     session, including its own composer, drafts, live stream and forms.
- A pending question or permission that belongs to a **descendant** session also offers
  **Mở phiên con** in the composer request dock. That is what the button opens when the child
  is not the session already on screen.

## Going back

The header shows a back arrow whenever `sessionStack` is not empty. `goBackSession()` pops the
last parent and opens it with `keepStack = true`, so a chain `root → child → grandchild` can be
walked back one level at a time. Opening a session from the chooser or a notification clears the
stack, because that is a deliberate jump rather than a walk through a lineage.

## Descendant requests

`ChatClient.descendantSessionIds(rootID)` walks `/api/session?parentID=<id>` breadth-first (depth
4, at most 200 sessions) and the refresh pass uses it to include pending forms and permissions
from child sessions. The request dock labels the source session so a question from a running
subagent is not mistaken for a question from the visible parent.

## Limits

- This is a stack of transcripts, not the reference's background-work panel: there is no global
  list of running subagents, no stop button per child and no live activity glyph.
- A tool card only offers **Mở phiên con** when the server includes `metadata.sessionID`. Older
  or custom tools that spawn a session without that field cannot be followed from the card; the
  child still appears in the session chooser if the server lists it.
- The stack lives in memory. Releasing the chat or restarting the app forgets it, and the next
  session opened starts a fresh stack.
- The child transcript is loaded with the same message limit as a root session; a very long
  child run pages earlier messages the same way.
