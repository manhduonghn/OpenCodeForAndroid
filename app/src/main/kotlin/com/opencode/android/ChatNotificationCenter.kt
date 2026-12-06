package com.opencode.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.ConcurrentHashMap

/**
 * Posts the chat result notifications: turn finished, provider rate limit, provider connection
 * failure, a pending question/permission that blocks the agent, and a lost connection to the
 * local OpenCode server.
 *
 * These alerts are deliberately separate from the ongoing foreground notification. That one is
 * `IMPORTANCE_LOW` and pinned to the service, so it can never alert the user; a finished turn or
 * a question waiting for an answer is exactly the event that should be allowed to make a sound.
 * Each session or request gets its own stable id so a new result replaces the previous one for
 * that session instead of stacking.
 */
object ChatNotificationCenter {

    private const val TAG = "ChatNotifications"

    const val CHANNEL_ID = "opencode_chat_channel"

    /** Group the turn notifications so a busy background queues them together. */
    private const val GROUP = "com.opencode.android.CHAT_RESULTS"

    /** Group the questions and permission requests, apart from the finished turns. */
    private const val ATTENTION_GROUP = "com.opencode.android.CHAT_ATTENTION"

    /** Dismissible alert for a local server that stopped answering. */
    private const val CONNECTION_LOST_ID = 2200

    /** Base of the per-session turn ids, kept clear of the service/installer/phantom ids. */
    private const val TURN_ID_BASE = 0x0100_0000

    /** Base of the per-request attention ids, in the next id block. */
    private const val ATTENTION_ID_BASE = 0x0200_0000

    private const val MAX_TITLE = 90
    private const val MAX_DETAIL = 700
    private const val MAX_SHORT_DETAIL = 140

    private val WHITESPACE = Regex("\\s+")

    /** Attention keys currently posted, with the session they belong to, for a fast dismissal. */
    private val postedAttention = ConcurrentHashMap<String, String>()

    fun ensureChannel(context: Context) {
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.opencode_chat_channel),
            NotificationManager.IMPORTANCE_DEFAULT,
        ).apply {
            description = context.getString(R.string.opencode_chat_channel_desc)
            setShowBadge(true)
            enableVibration(true)
        }
        context.getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    /**
     * Report how the last turn of [sessionId] ended. An aborted turn is silent: the user stopped it
     * and already knows the result.
     */
    fun notifyTurn(
        context: Context,
        sessionId: String,
        sessionTitle: String,
        outcome: ChatTurnOutcome,
    ) {
        if (outcome.kind == ChatTurnOutcome.Kind.ABORTED) return
        val app = context.applicationContext ?: context
        ensureChannel(app)
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!canAlert(manager)) return

        val title = compact(sessionTitle, MAX_TITLE)
            .ifEmpty { app.getString(R.string.opencode_chat_session_fallback) }
        val preview = compact(outcome.detail, MAX_DETAIL)
        val shortPreview = compact(outcome.detail, MAX_SHORT_DETAIL)
        val errorDetail = errorDetail(app, outcome, preview)
        val text: String
        val big: String
        val category: String
        when (outcome.kind) {
            ChatTurnOutcome.Kind.COMPLETED -> {
                text = if (shortPreview.isEmpty()) {
                    app.getString(R.string.opencode_chat_completed_text_plain)
                } else {
                    app.getString(R.string.opencode_chat_completed_text, shortPreview)
                }
                big = if (preview.isEmpty()) {
                    app.getString(R.string.opencode_chat_completed_text_plain)
                } else {
                    app.getString(R.string.opencode_chat_completed_big, title, preview)
                }
                category = Notification.CATEGORY_MESSAGE
            }
            ChatTurnOutcome.Kind.RATE_LIMITED -> {
                text = app.getString(R.string.opencode_chat_rate_limited_text)
                big = app.getString(R.string.opencode_chat_rate_limited_big, title, errorDetail)
                category = Notification.CATEGORY_ERROR
            }
            ChatTurnOutcome.Kind.CONNECTION -> {
                text = app.getString(R.string.opencode_chat_connection_text)
                big = app.getString(R.string.opencode_chat_connection_big, title, errorDetail)
                category = Notification.CATEGORY_ERROR
            }
            ChatTurnOutcome.Kind.FAILED -> {
                text = app.getString(R.string.opencode_chat_failed_text)
                big = app.getString(R.string.opencode_chat_failed_big, title, errorDetail)
                category = Notification.CATEGORY_ERROR
            }
            ChatTurnOutcome.Kind.ABORTED -> return
        }

        val openIntent = openSessionIntent(app, sessionId)
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(big))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(category)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setGroup(GROUP)
            .addAction(
                R.drawable.ic_service_notification,
                app.getString(R.string.opencode_chat_action_open),
                openIntent,
            )
            .build()
        try {
            manager.notify(turnId(sessionId), notification)
        } catch (e: Exception) {
            Log.w(TAG, "Could not post the chat result for $sessionId", e)
        }
    }

    /**
     * Report a question, form or permission that the agent is waiting on. The notification opens
     * the exact session so the user can answer it. A request keeps one notification until it is
     * answered, and the service dismisses it when the server stops listing it.
     */
    fun notifyAttention(context: Context, attention: ChatAttention) {
        val app = context.applicationContext ?: context
        ensureChannel(app)
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!canAlert(manager)) return

        val sessionTitle = compact(attention.sessionTitle, MAX_TITLE)
            .ifEmpty { app.getString(R.string.opencode_chat_session_fallback) }
        val headline = compact(attention.headline, MAX_TITLE)
            .ifEmpty { app.getString(R.string.opencode_chat_attention_untitled) }
        val detail = compact(attention.detail, MAX_DETAIL)
        val body = if (detail.isEmpty()) headline else "$headline\n$detail"
        val text: String
        val big: String
        when (attention.kind) {
            ChatAttention.Kind.QUESTION -> {
                text = app.getString(R.string.opencode_chat_attention_question_text, headline)
                big = app.getString(
                    R.string.opencode_chat_attention_question_big,
                    sessionTitle,
                    body,
                )
            }
            ChatAttention.Kind.FORM -> {
                text = app.getString(R.string.opencode_chat_attention_form_text, headline)
                big = app.getString(
                    R.string.opencode_chat_attention_form_big,
                    sessionTitle,
                    body,
                )
            }
            ChatAttention.Kind.PERMISSION -> {
                text = app.getString(R.string.opencode_chat_attention_permission_text, headline)
                big = app.getString(
                    R.string.opencode_chat_attention_permission_big,
                    sessionTitle,
                    body,
                )
            }
        }

        val openIntent = if (attention.sessionId.startsWith("ses_")) {
            openSessionIntent(app, attention.sessionId)
        } else {
            openAppIntent(app)
        }
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(sessionTitle)
            .setContentText(text)
            .setStyle(Notification.BigTextStyle().bigText(big))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_REMINDER)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setGroup(ATTENTION_GROUP)
            .addAction(
                R.drawable.ic_service_notification,
                app.getString(R.string.opencode_chat_action_answer),
                openIntent,
            )
            .build()
        try {
            manager.notify(attentionId(attention.key), notification)
            postedAttention[attention.key] = attention.sessionId
        } catch (e: Exception) {
            Log.w(TAG, "Could not post the pending request ${attention.key}", e)
        }
    }

    /** Remove the result of [sessionId], for example because the user opened that chat. */
    fun dismiss(context: Context, sessionId: String) {
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(turnId(sessionId))
    }

    /** Remove the notification of an answered, dismissed or no longer pending request. */
    fun dismissAttention(context: Context, key: String) {
        postedAttention.remove(key)
        context.getSystemService(NotificationManager::class.java)
            ?.cancel(attentionId(key))
    }

    /** Remove the pending-request alerts of [sessionId]; called when its chat becomes visible. */
    fun dismissAttentionForSession(context: Context, sessionId: String) {
        if (postedAttention.isEmpty()) return
        val manager = context.getSystemService(NotificationManager::class.java) ?: return
        val keys = postedAttention.entries
            .filter { it.value == sessionId || it.value == "global" }
            .map { it.key }
        for (key in keys) {
            postedAttention.remove(key)
            manager.cancel(attentionId(key))
        }
    }

    /**
     * The local server has not answered the session poll for a while. Only posts once per outage;
     * [dismissConnectionLost] resets the state when the server answers again.
     */
    fun notifyConnectionLost(context: Context) {
        val app = context.applicationContext ?: context
        ensureChannel(app)
        val manager = app.getSystemService(NotificationManager::class.java) ?: return
        if (!canAlert(manager)) return
        val openIntent = PendingIntent.getActivity(
            app,
            2200,
            Intent(app, OpenCodeWebActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val restartIntent = PendingIntent.getService(
            app,
            2201,
            Intent(app, OpenCodeService::class.java)
                .putExtra("action", OpenCodeService.ACTION_RESTART),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val notification = Notification.Builder(app, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(app.getString(R.string.opencode_chat_connection_lost_title))
            .setContentText(app.getString(R.string.opencode_chat_connection_lost_text))
            .setStyle(
                Notification.BigTextStyle()
                    .bigText(app.getString(R.string.opencode_chat_connection_lost_big)),
            )
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setWhen(System.currentTimeMillis())
            .setShowWhen(true)
            .setCategory(Notification.CATEGORY_ERROR)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .addAction(
                R.drawable.ic_service_notification,
                app.getString(R.string.opencode_chat_action_open_app),
                openIntent,
            )
            .addAction(
                R.drawable.ic_refresh,
                app.getString(R.string.opencode_chat_action_restart),
                restartIntent,
            )
            .build()
        try {
            manager.notify(CONNECTION_LOST_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Could not post the lost-connection notification", e)
        }
    }

    fun dismissConnectionLost(context: Context) {
        context.getSystemService(NotificationManager::class.java)?.cancel(CONNECTION_LOST_ID)
    }

    private fun errorDetail(context: Context, outcome: ChatTurnOutcome, preview: String): String {
        if (preview.isNotEmpty()) {
            val type = outcome.errorType.trim()
            if (type.isEmpty() || preview.startsWith(type, ignoreCase = true)) return preview
            return "$type: $preview"
        }
        val type = outcome.errorType.trim()
        return if (type.isEmpty()) {
            context.getString(R.string.opencode_chat_error_no_detail)
        } else {
            type
        }
    }

    private fun canAlert(manager: NotificationManager): Boolean {
        if (!manager.areNotificationsEnabled()) return false
        val channel = manager.getNotificationChannel(CHANNEL_ID) ?: return true
        return channel.importance != NotificationManager.IMPORTANCE_NONE
    }

    private fun turnId(sessionId: String): Int =
        TURN_ID_BASE + (sessionId.hashCode() and 0x00FF_FFFF)

    private fun attentionId(key: String): Int =
        ATTENTION_ID_BASE + (key.hashCode() and 0x00FF_FFFF)

    private fun openAppIntent(context: Context): PendingIntent = PendingIntent.getActivity(
        context,
        2199,
        Intent(context, OpenCodeWebActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        },
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun openSessionIntent(context: Context, sessionId: String): PendingIntent {
        val intent = Intent(context, OpenCodeWebActivity::class.java).apply {
            putExtra(OpenCodeWebActivity.EXTRA_SESSION_ID, sessionId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                Intent.FLAG_ACTIVITY_SINGLE_TOP or
                Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        return PendingIntent.getActivity(
            context,
            sessionId.hashCode(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    private fun compact(text: String, limit: Int): String {
        val clean = text.replace(WHITESPACE, " ").trim()
        if (clean.length <= limit) return clean
        return clean.take(limit - 1).trimEnd() + "…"
    }
}
