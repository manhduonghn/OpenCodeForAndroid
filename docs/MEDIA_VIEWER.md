# Media viewer (video and audio)

The Files screen and the chat's file cards open video and audio files in a native preview instead
of handing every one of them to the system chooser. Images keep their existing preview.

## Entry points

`FileActions.isVideoFile()` and `isAudioFile()` recognise the common extensions and any file whose
MIME type starts with `video/` or `audio/`. `FilesScreen.openFile()` routes those to
`FilesScreen.Listener.onOpenMedia()`, and `OpenCodeWebActivity.openFileInApp()` does the same for
paths opened from a chat tool card. Everything else still falls back to the system chooser.

## Video

`MediaPreviewScreen` shows a `VideoView` and attaches a platform `MediaController` anchored to it.
The controller supplies play/pause, seeking and the duration without a custom transport UI. The
preview starts as soon as the player is prepared and stops with `stopPlayback()` when the viewer
closes or another file opens.

## Audio

Audio uses a `MediaPlayer` and the panel's own transport:

- **Phát / Tạm dừng** toggles playback;
- the seek bar seeks to the dragged position;
- the position label reads `current / duration` and updates every 500 ms while playing;
- completion resets the button and the bar.

`formatMediaTime()` formats positions (`0:00`, `1:05`, `1:00:00`) and is unit-tested in
`MediaTimeTest`. Unknown or negative durations read `0:00`.

## Lifecycle

- Opening another media file releases the previous player first.
- `onStop()` pauses a playing video or audio track, so the sound does not continue while the app
  is in the background.
- Back, the toolbar arrow and `release()` stop playback and release the player.
- The screen is kept awake while the viewer is open.
- The overflow menu keeps the same **Mở bằng ứng dụng khác** and **Thuộc tính** actions as the
  image preview, so an unsupported codec still has an external fallback.

## Limits

- There is no gallery: the viewer plays one file at a time and does not swipe to the next media
  file in the folder.
- Codec support is whatever the device's `MediaPlayer`/`VideoView` stack provides. A file that
  fails to decode shows the error text and leaves the external-view action available.
- Subtitles, playback speed, picture-in-picture and background audio are not implemented.
- The reference's gallery thumbnails and media grid are not part of this increment.
