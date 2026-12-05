# Launcher shortcut and share target

Android entry points let the user start OpenCode without finding the app first. Both are small
adapters over the normal chat screen: they only decide **which session to open** and whether the
composer starts with text.

## New Session shortcut

`res/xml/shortcuts.xml` declares one static shortcut, **Phiên mới**, attached to
`OpenCodeWebActivity` through `android.app.shortcuts`. Its intent action is
`com.opencode.android.action.NEW_SESSION`.

`OpenCodeWebActivity.consumeNewSessionIntent()` reads the action exactly once and clears it, so a
rotation or a later resume does not create another session. The request is kept in the retained
`OpenCodeWebViewModel` while the local server boots. When the chat is ready,
`applyPendingSystemActions()` calls `ChatScreen.newSession()`, which runs the same
`createSession` path as the header's new-session button (`createNewSession()`).

## Share target

The launcher activity accepts `ACTION_SEND` with `text/plain`. `consumeShareIntent()` takes
`EXTRA_TEXT`, trims it, clears the action and the extra, and stores it in the ViewModel.

When the chat is ready `ChatScreen.shareText(text)` starts a fresh session and, after the session
is created and its draft is restored, puts the shared text in the composer and places the caret
at the end. The user reviews and sends it; the app never posts a prompt on its own.

A share takes precedence over the New Session shortcut if both are pending: the shared prompt is
more specific. Only text is accepted. Shared images, videos and arbitrary files are not attached
yet; use the composer's attachment picker for those.

## Why the intent is consumed

Both intents are consumed by mutating the activity's `Intent` (`action = null`, remove the
extra). The ViewModel then holds the wish until the chat exists. Without that split, a share
delivered during the multi-minute first install would be lost, and a rotation after the chat
opened would replay the same action.

## Limits

- The shortcut does not choose a project directory; the new session uses the open session's
  directory, or the configured workspace when none is open.
- `ACTION_SEND_MULTIPLE`, `ACTION_PROCESS_TEXT` and file `content://` URIs are not handled.
- The reference also exposes App Actions, Quick Settings tiles and widgets; those are not part of
  this increment.
- A share starts a new session even when a run is already streaming in the current one, so the
  shared text never interrupts that run.
