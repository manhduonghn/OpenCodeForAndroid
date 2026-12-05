package com.opencode.android

import android.app.Activity
import android.media.MediaPlayer
import android.os.Handler
import android.os.Looper
import android.view.MenuItem
import android.view.View
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.button.MaterialButton
import com.google.android.material.snackbar.Snackbar
import java.io.File

/**
 * In-app video and audio preview.
 *
 * Video plays in a [VideoView] with the platform transport controller. Audio uses a [MediaPlayer]
 * with the panel's own play/pause button, seek bar and position. Both paths use the FileProvider
 * URI that [FileActions] already uses for external viewers, so a repository file outside the app
 * sandbox can still be read.
 *
 * Playback is stopped and the player released on [close], [release] and whenever another file is
 * opened, so leaving the viewer never keeps a decoder or the screen awake.
 */
class MediaPreviewScreen(
    private val activity: Activity,
    private val listener: Listener,
) {

    interface Listener {
        fun onMediaClosed()
    }

    private val panel: View = activity.findViewById(R.id.media_panel)
    private val toolbar: MaterialToolbar = activity.findViewById(R.id.media_toolbar)
    private val video: VideoView = activity.findViewById(R.id.media_video)
    private val audio: View = activity.findViewById(R.id.media_audio)
    private val audioName: TextView = activity.findViewById(R.id.media_audio_name)
    private val audioMeta: TextView = activity.findViewById(R.id.media_audio_meta)
    private val controls: View = activity.findViewById(R.id.media_controls)
    private val play: MaterialButton = activity.findViewById(R.id.media_play)
    private val seek: SeekBar = activity.findViewById(R.id.media_seek)
    private val position: TextView = activity.findViewById(R.id.media_position)
    private val progress: ProgressBar = activity.findViewById(R.id.media_progress)
    private val error: TextView = activity.findViewById(R.id.media_error)

    private val handler = Handler(Looper.getMainLooper())
    private var file: File? = null
    private var player: MediaPlayer? = null
    private var prepared = false

    @Volatile
    private var released = false

    val isVisible: Boolean
        get() = panel.visibility == View.VISIBLE

    private val ticker = object : Runnable {
        override fun run() {
            val media = player ?: return
            if (!prepared) return
            try {
                val duration = media.duration.coerceAtLeast(0)
                val current = media.currentPosition.coerceAtLeast(0)
                seek.max = duration
                seek.progress = current
                position.text = "${formatMediaTime(current)} / ${formatMediaTime(duration)}"
                if (media.isPlaying) handler.postDelayed(this, TICK_MS)
            } catch (e: IllegalStateException) {
                // The player was released by a close between two ticks; stop quietly.
            }
        }
    }

    init {
        toolbar.setNavigationOnClickListener { goBack() }
        toolbar.tintActionIcons()
        toolbar.setOnMenuItemClickListener(::onMenuItem)
        play.setOnClickListener { toggleAudio() }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, value: Int, fromUser: Boolean) {
                if (!fromUser) return
                val media = player ?: return
                if (!prepared) return
                val duration = runCatching { media.duration }.getOrDefault(0)
                position.text = "${formatMediaTime(value)} / ${formatMediaTime(duration)}"
            }

            override fun onStartTrackingTouch(bar: SeekBar?) = Unit

            override fun onStopTrackingTouch(bar: SeekBar?) {
                val media = player ?: return
                if (!prepared) return
                runCatching { media.seekTo(bar?.progress ?: 0) }
            }
        })
    }

    fun show(target: File) {
        if (!target.isFile) {
            snack(activity.getString(R.string.opencode_media_failed))
            return
        }
        OverlayMotion.reveal(panel)
        file = target
        toolbar.title = target.name
        toolbar.subtitle = target.parentFile?.absolutePath.orEmpty()
        panel.keepScreenOn = true
        error.visibility = View.GONE
        audioName.text = target.name
        audioMeta.text = OpenCodeStorage.formatBytes(target.length())
        resetPlayback()
        progress.visibility = View.VISIBLE

        val isVideo = FileActions.isVideoFile(target)
        video.visibility = if (isVideo) View.VISIBLE else View.GONE
        audio.visibility = if (isVideo) View.GONE else View.VISIBLE
        controls.visibility = if (isVideo) View.GONE else View.VISIBLE
        if (isVideo) startVideo(target) else startAudio(target)
    }

    /** Stops playback when the activity goes to the background without closing the viewer. */
    fun onBackground() {
        runCatching { if (video.isPlaying) video.pause() }
        runCatching {
            val media = player
            if (media != null && prepared && media.isPlaying) {
                media.pause()
                play.setText(R.string.opencode_media_play)
            }
        }
    }

    fun goBack() = close()

    fun release() {
        released = true
        handler.removeCallbacksAndMessages(null)
        resetPlayback()
        panel.keepScreenOn = false
    }

    private fun startVideo(target: File) {
        val uri = FileActions.uriFor(activity, target)
        if (uri == null) {
            fail()
            return
        }
        video.setVideoURI(uri)
        val controller = MediaController(activity)
        controller.setAnchorView(video)
        video.setMediaController(controller)
        video.setOnPreparedListener { media ->
            if (released) return@setOnPreparedListener
            progress.visibility = View.GONE
            media.isLooping = false
            video.start()
        }
        video.setOnErrorListener { _, _, _ ->
            fail()
            true
        }
        video.setOnCompletionListener { }
    }

    private fun startAudio(target: File) {
        val uri = FileActions.uriFor(activity, target)
        if (uri == null) {
            fail()
            return
        }
        val media = MediaPlayer()
        player = media
        try {
            media.setDataSource(activity, uri)
            media.setOnPreparedListener { preparedPlayer ->
                if (released || player !== preparedPlayer) return@setOnPreparedListener
                prepared = true
                progress.visibility = View.GONE
                seek.max = preparedPlayer.duration.coerceAtLeast(0)
                preparedPlayer.start()
                play.setText(R.string.opencode_media_pause)
                startTicker()
            }
            media.setOnCompletionListener { completed ->
                if (player !== completed) return@setOnCompletionListener
                prepared = false
                handler.removeCallbacks(ticker)
                play.setText(R.string.opencode_media_play)
                seek.progress = 0
                position.text = "0:00 / ${formatMediaTime(completed.duration)}"
            }
            media.setOnErrorListener { _, _, _ ->
                fail()
                true
            }
            media.prepareAsync()
        } catch (e: Exception) {
            fail()
        }
    }

    private fun toggleAudio() {
        val media = player ?: return
        if (!prepared) return
        try {
            if (media.isPlaying) {
                media.pause()
                play.setText(R.string.opencode_media_play)
            } else {
                media.start()
                play.setText(R.string.opencode_media_pause)
                startTicker()
            }
        } catch (e: IllegalStateException) {
            // A completion or error raced a tap; the listeners already repainted the controls.
        }
    }

    private fun startTicker() {
        handler.removeCallbacks(ticker)
        handler.post(ticker)
    }

    private fun resetPlayback() {
        handler.removeCallbacks(ticker)
        prepared = false
        runCatching { video.stopPlayback() }
        video.setMediaController(null)
        runCatching { player?.release() }
        player = null
        seek.max = 0
        seek.progress = 0
        position.text = "0:00 / 0:00"
        play.setText(R.string.opencode_media_play)
        progress.visibility = View.GONE
    }

    private fun fail() {
        resetPlayback()
        video.visibility = View.GONE
        audio.visibility = View.GONE
        controls.visibility = View.GONE
        error.visibility = View.VISIBLE
    }

    private fun close() {
        resetPlayback()
        file = null
        panel.keepScreenOn = false
        listener.onMediaClosed()
        OverlayMotion.conceal(panel)
    }

    private fun onMenuItem(item: MenuItem): Boolean {
        val target = file ?: return false
        when (item.itemId) {
            R.id.action_image_external -> {
                if (!FileActions.openExternal(activity, target)) {
                    snack(activity.getString(R.string.opencode_files_open_failed))
                }
            }
            R.id.action_image_properties -> FileActions.showProperties(activity, target)
            else -> return false
        }
        return true
    }

    private fun snack(message: String) {
        Snackbar.make(panel, message, Snackbar.LENGTH_LONG).show()
    }

    private companion object {
        const val TICK_MS = 500L
    }
}
