# Voice dictation

The composer has a microphone button that turns speech into composer text using Android's system
`SpeechRecognizer`. It is a composer convenience, not a call/recording feature: no audio is stored
or uploaded by this app.

## Permission

The manifest declares `RECORD_AUDIO` (with `android.hardware.microphone` marked optional) plus
`<queries>` entries for `android.speech.RecognitionService` and
`android.speech.action.RECOGNIZE_SPEECH`, so both the inline recognizer and the system voice-input
activity are visible on Android 11+. The first tap asks for the runtime grant through a registered
`ActivityResultContracts.RequestPermission` launcher. A denied grant shows a snackbar; the next
tap asks again.

## Flow

1. **Tap the mic** while the session is idle in the composer sense (a run may still be going).
2. `DictationSession` creates the platform's default `SpeechRecognizer` and starts a free-form
   listening pass with partial results. It intentionally does not set `EXTRA_PREFER_OFFLINE`: that
   flag made many devices select an on-device engine whose language pack was missing, so the pass
   failed before the microphone opened.
3. The composer shows a live dictation strip: a small waveform driven by `onRmsChanged`, a status
   label ("Đang kết nối micro…", "Đang nghe…", "Đang xử lý…") and an explicit **Xong** button.
4. `onPartialResults` replaces the composer tail with `dictationText(base, transcript)`, where
   `base` is whatever was typed before the mic started. `dictationText` joins the two sides with a
   single space and is unit-tested.
5. **Tap again** (or tap **Xong**) to call `stopListening()`. The final result arrives through
   `onResults`, is written to the composer, and the recognizer is destroyed. If the engine never
   delivers a result after `stopListening()` or `onEndOfSpeech()`, a 6-second watchdog cancels the
   pass and resets the composer instead of leaving it stuck in "Đang xử lý…".
6. Hiding, pausing, releasing the chat, switching sessions, creating a session or sending cancels
   the pass and destroys the recognizer immediately.

If the inline recognizer is unavailable or refuses to start, the screen falls back to the platform
voice-input activity (`ACTION_RECOGNIZE_SPEECH`). The button is tinted with the primary colour and
pulses while a pass is live, and its content description changes to "Dừng nhập bằng giọng nói" for
TalkBack.

## Errors

`onError` maps the recognizer's codes to short Vietnamese messages:

| Code | Message |
|---|---|
| `ERROR_NO_MATCH`, `ERROR_SPEECH_TIMEOUT` | Không nhận ra giọng nói… |
| `ERROR_INSUFFICIENT_PERMISSIONS` | Ứng dụng chưa được cấp quyền micro |
| `ERROR_AUDIO` | Không thu được âm thanh từ micro |
| `ERROR_NETWORK`, `ERROR_NETWORK_TIMEOUT`, `ERROR_SERVER` | Cần mạng và đang không kết nối được |
| `ERROR_CLIENT`, `ERROR_RECOGNIZER_BUSY` | Bộ nhận dạng đang bận |
| `ERROR_TOO_MANY_REQUESTS` | Có quá nhiều yêu cầu nhận dạng |
| `ERROR_LANGUAGE_NOT_SUPPORTED`, `ERROR_LANGUAGE_UNAVAILABLE` | Ngôn ngữ chưa được hỗ trợ |
| anything else | Nhận dạng giọng nói gặp lỗi (`code`) |

The recognizer is destroyed on every exit path, so a failed pass never keeps the microphone open.

## Limits

- This is not the reference's hold-to-talk bar with a lock, a notification, or background
  recording. It is a tap-to-start / tap-to-stop composer control; the waveform proves the mic is
  live but it is not a saved recording.
- Partial results replace the whole spoken tail: editing the composer during a pass is not merged,
  and the recognizer's language follows the device locale. Online recognition is allowed because
  quality and availability are better than a forced offline pass.
- The final text still goes through the normal send path: slash commands, `@` mentions and file
  attachments are not recognized from speech, only the words are inserted.
- Speech recognition availability and quality depend on the device's recognition service.
