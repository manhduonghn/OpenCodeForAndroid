# Voice dictation

The composer has a microphone button that turns speech into composer text using Android's system
`SpeechRecognizer`. It is a composer convenience, not a call/recording feature: no audio is stored
or uploaded by this app.

## Permission

The manifest declares `RECORD_AUDIO` (with `android.hardware.microphone` marked optional) and a
`<queries>` entry for `android.speech.RecognitionService`, so the recognizer is visible on
Android 11+. The first tap asks for the runtime grant through a registered
`ActivityResultContracts.RequestPermission` launcher. A denied grant shows a snackbar; the next
tap asks again.

## Flow

1. **Tap the mic** while the session is idle in the composer sense (a run may still be going).
2. `DictationSession` creates an on-device recognizer when the device has one (API 31+), otherwise
   the default recognizer, and starts a free-form listening pass with partial results.
3. `onPartialResults` replaces the composer tail with `dictationText(base, transcript)`, where
   `base` is whatever was typed before the mic started. `dictationText` joins the two sides with a
   single space and is unit-tested.
4. **Tap again** to call `stopListening()`. The final result arrives through `onResults`, is
   written to the composer, and the recognizer is destroyed.
5. Hiding, pausing, releasing the chat, switching sessions, creating a session or sending cancels
   the pass and destroys the recognizer immediately.

The button is tinted with the primary colour while a pass is live, and its content description
changes to "Dừng nhập bằng giọng nói" for TalkBack.

## Errors

`onError` maps the recognizer's codes to short Vietnamese messages:

| Code | Message |
|---|---|
| `ERROR_NO_MATCH`, `ERROR_SPEECH_TIMEOUT` | Không nhận ra giọng nói… |
| `ERROR_INSUFFICIENT_PERMISSIONS` | Ứng dụng chưa được cấp quyền micro |
| `ERROR_NETWORK`, `ERROR_NETWORK_TIMEOUT` | Cần mạng và đang không kết nối được |
| anything else | Nhận dạng giọng nói gặp lỗi (`code`) |

The recognizer is destroyed on every exit path, so a failed pass never keeps the microphone open.

## Limits

- This is not the reference's hold-to-talk bar with a lock, live audio levels, a notification, or
  background recording. It is a tap-to-start / tap-to-stop composer control.
- Partial results replace the whole spoken tail: editing the composer during a pass is not merged,
  and the recognizer's language follows the device locale (offline recognition preferred).
- The final text still goes through the normal send path: slash commands, `@` mentions and file
  attachments are not recognized from speech, only the words are inserted.
- Speech recognition availability and quality depend on the device's recognition service.
