package com.opencode.android

import android.app.Activity
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.ContextCompat
import androidx.core.widget.ImageViewCompat
import java.io.File
import java.util.concurrent.Executor

/**
 * The app-wide navigation drawer.
 *
 * The native chat already carries a session drawer, but Files, Git changes, GitHub, the terminal
 * and Settings are full-screen overlays with their own headers. A single drawer on the activity
 * root, above every overlay, keeps their navigation identical and puts the workspace and its
 * uncommitted files one tap from every destination.
 */
class AppNavigationDrawer(
    private val activity: Activity,
    private val root: FrameLayout,
    private val handler: Handler,
    private val executor: Executor,
    private val listener: Listener,
) {

    enum class Destination(
        val titleRes: Int,
        val subtitleRes: Int,
        val iconRes: Int,
    ) {
        CHAT(R.string.opencode_nav_chat, R.string.opencode_nav_chat_desc, R.drawable.ic_session),
        FILES(R.string.opencode_nav_files, R.string.opencode_nav_files_desc, R.drawable.ic_folder_open),
        CHANGES(R.string.opencode_nav_changes, R.string.opencode_nav_changes_desc, R.drawable.ic_git_repo),
        GITHUB(R.string.opencode_nav_github, R.string.opencode_nav_github_desc, R.drawable.ic_github),
        TERMINAL(R.string.opencode_nav_terminal, R.string.opencode_nav_terminal_desc, R.drawable.ic_terminal),
        SETTINGS(R.string.opencode_nav_settings, R.string.opencode_nav_settings_desc, R.drawable.ic_settings),
    }

    fun interface Listener {
        fun onDestination(destination: Destination)
    }

    private val scrim = View(activity)
    private val drawer = LinearLayout(activity)
    private val rows = LinkedHashMap<Destination, View>()
    private val workspaceTitle = TextView(activity)
    private val workspacePath = TextView(activity)
    private val workspaceDetail = TextView(activity)
    private val serverDot = View(activity)
    private val serverLabel = TextView(activity)

    private var current = Destination.CHAT
    private var opened = false
    private var workspaceTicket = 0

    init {
        build()
    }

    val isOpen: Boolean
        get() = opened

    /** Show the drawer with [current] highlighted as the destination already on screen. */
    fun open(current: Destination) {
        this.current = current
        updateSelection()
        refreshWorkspace()
        hideKeyboard()
        if (opened) return
        opened = true
        val width = drawerWidth()
        drawer.layoutParams = FrameLayout.LayoutParams(
            width,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START,
        )
        drawer.translationX = -width.toFloat()
        drawerScrimAnimation(visible = true)
        drawer.visibility = View.VISIBLE
        drawer.animate()
            .translationX(0f)
            .setDuration(240L)
            .setInterpolator(DecelerateInterpolator())
            .start()
    }

    /** Keep an open drawer on screen when the device rotates without recreating the activity. */
    fun onConfigurationChanged() {
        if (!opened) return
        drawer.layoutParams = FrameLayout.LayoutParams(
            drawerWidth(),
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.START,
        )
    }

    fun close() {
        if (!opened) return
        opened = false
        drawer.animate().cancel()
        drawer.animate()
            .translationX(-drawerWidth().toFloat())
            .setDuration(180L)
            .setInterpolator(DecelerateInterpolator())
            .withEndAction {
                if (!opened) drawer.visibility = View.GONE
            }
            .start()
        drawerScrimAnimation(visible = false)
    }

    /** Paint the server state into the drawer, using the same labels as the chat. */
    fun setServerState(label: String, color: Int) {
        serverDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
        serverLabel.text = label
    }

    private fun build() {
        scrim.apply {
            setBackgroundColor(0x66000000)
            visibility = View.GONE
            alpha = 0f
            setOnClickListener { close() }
        }
        root.addView(
            scrim,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )

        drawer.apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ChatUi.surfaceContainerLow(activity))
            elevation = dp(16).toFloat()
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                drawerWidth(),
                ViewGroup.LayoutParams.MATCH_PARENT,
                Gravity.START,
            )
        }

        drawer.addView(buildHeader())
        drawer.addView(buildWorkspaceCard())
        drawer.addView(buildServerRow())
        drawer.addView(divider())

        val list = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(2), 0, dp(8))
        }
        for (destination in Destination.entries) {
            val row = buildRow(destination)
            rows[destination] = row
            list.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply {
                    leftMargin = dp(10)
                    rightMargin = dp(10)
                    topMargin = dp(1)
                    bottomMargin = dp(1)
                },
            )
        }
        val scroll = ScrollView(activity).apply {
            isFillViewport = false
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(list)
        }
        drawer.addView(
            scroll,
            LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                0,
                1f,
            ),
        )
        drawer.addView(buildFooter())
        root.addView(drawer)
        updateSelection()
    }

    private fun buildHeader(): View {
        val header = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(16), dp(8), dp(6))
        }
        val mark = ImageView(activity).apply {
            setImageResource(R.drawable.ic_opencode_mark)
            ImageViewCompat.setImageTintList(this, ColorStateList.valueOf(ChatUi.primary(activity)))
        }
        header.addView(mark, LinearLayout.LayoutParams(dp(30), dp(30)))

        val heading = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(10), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        heading.addView(
            ChatUi.text(
                activity,
                activity.getString(R.string.opencode_nav_title),
                18f,
                ChatUi.onSurface(activity),
            ).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        heading.addView(
            ChatUi.text(
                activity,
                activity.getString(R.string.opencode_nav_subtitle),
                11f,
                ChatUi.onSurfaceVariant(activity),
            ),
        )
        header.addView(heading)
        header.addView(
            iconButton(R.drawable.ic_close, activity.getString(R.string.opencode_nav_close)) {
                close()
            },
        )
        return header
    }

    private fun buildWorkspaceCard(): View {
        val card = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(12), dp(16), dp(12))
            background = rounded(ChatUi.surfaceContainerHigh(activity), 16)
            isClickable = true
            isFocusable = true
            // The card always returns to the workspace root, even when Files is already open.
            setOnClickListener { choose(Destination.FILES, force = true) }
        }
        card.addView(
            ChatUi.label(
                activity,
                activity.getString(R.string.opencode_nav_workspace),
                ChatUi.primary(activity),
            ).apply {
                letterSpacing = 0.08f
                text = text.toString().uppercase()
            },
        )
        workspaceTitle.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 15f)
            setTextColor(ChatUi.onSurface(activity))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(3), 0, 0)
        }
        card.addView(workspaceTitle)
        workspacePath.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 10f)
            setTextColor(ChatUi.onSurfaceVariant(activity))
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            setPadding(0, dp(1), 0, 0)
        }
        card.addView(workspacePath)
        workspaceDetail.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(ChatUi.primary(activity))
            maxLines = 2
            setPadding(0, dp(5), 0, 0)
        }
        card.addView(workspaceDetail)

        val params = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply {
            leftMargin = dp(16)
            rightMargin = dp(16)
            topMargin = dp(4)
            bottomMargin = dp(4)
        }
        card.layoutParams = params
        return card
    }

    private fun buildServerRow(): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), dp(6), dp(20), dp(4))
        }
        serverDot.apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ChatUi.outline(activity))
            }
            layoutParams = LinearLayout.LayoutParams(dp(8), dp(8)).apply {
                marginEnd = dp(8)
            }
        }
        row.addView(serverDot)
        serverLabel.apply {
            setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 11f)
            setTextColor(ChatUi.onSurfaceVariant(activity))
            text = activity.getString(R.string.opencode_server_status_starting)
        }
        row.addView(serverLabel)
        return row
    }

    private fun buildRow(destination: Destination): View {
        val row = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(9), dp(12), dp(9))
            minimumHeight = dp(56)
            isClickable = true
            isFocusable = true
            background = selectableItemBackground()
            setOnClickListener { choose(destination) }
        }
        val badge = FrameLayout(activity).apply {
            background = ContextCompat.getDrawable(activity, R.drawable.bg_file_icon)
        }
        badge.addView(
            ImageView(activity).apply {
                setImageResource(destination.iconRes)
                ImageViewCompat.setImageTintList(
                    this,
                    ColorStateList.valueOf(ChatUi.primary(activity)),
                )
                setPadding(dp(8), dp(8), dp(8), dp(8))
            },
            FrameLayout.LayoutParams(dp(34), dp(34), Gravity.CENTER),
        )
        row.addView(badge, LinearLayout.LayoutParams(dp(36), dp(36)))

        val texts = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), 0, 0, 0)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        texts.addView(
            ChatUi.text(
                activity,
                activity.getString(destination.titleRes),
                14f,
                ChatUi.onSurface(activity),
            ).apply {
                typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            },
        )
        texts.addView(
            ChatUi.text(
                activity,
                activity.getString(destination.subtitleRes),
                11f,
                ChatUi.onSurfaceVariant(activity),
            ),
        )
        row.addView(texts)
        return row
    }

    private fun buildFooter(): View {
        val footer = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(14))
        }
        footer.addView(divider())
        footer.addView(
            ChatUi.text(
                activity,
                activity.getString(R.string.opencode_web_title) + " " + BuildConfig.VERSION_NAME,
                10f,
                ChatUi.onSurfaceVariant(activity),
            ).apply {
                setPadding(dp(2), dp(4), 0, 0)
            },
        )
        return footer
    }

    private fun choose(destination: Destination, force: Boolean = false) {
        close()
        // Tapping the destination already on screen should only dismiss the drawer. Reopening it
        // would reset the folder being browsed or cancel a login running in GitHub.
        if (!force && destination == current) return
        listener.onDestination(destination)
    }

    private fun refreshWorkspace() {
        val workspace = File(OpenCodeSettings.workspaceDir(activity))
        workspaceTitle.text = workspace.name.ifEmpty { workspace.absolutePath }
        workspacePath.text = workspace.absolutePath
        workspaceDetail.setText(R.string.opencode_nav_workspace_checking)
        if (!OpenCodeGitHub.gitAvailable()) {
            workspaceDetail.setText(R.string.opencode_nav_workspace_no_git)
            return
        }
        val ticket = ++workspaceTicket
        executor.execute {
            val repo = OpenCodeGitHub.findRepoRoot(workspace)
            val status = repo?.let { OpenCodeGitHub.status(it) }
            handler.post {
                if (!opened || ticket != workspaceTicket) return@post
                if (activity.isFinishing || activity.isDestroyed) return@post
                workspaceDetail.text = when {
                    status == null -> activity.getString(R.string.opencode_nav_workspace_no_repo)
                    status.isClean -> activity.getString(
                        R.string.opencode_nav_workspace_clean,
                        status.branch,
                    )
                    else -> activity.getString(
                        R.string.opencode_nav_workspace_changes,
                        status.branch,
                        status.changes.size,
                    )
                }
            }
        }
    }

    private fun updateSelection() {
        for ((destination, row) in rows) {
            row.background = if (destination == current) {
                rounded(ChatUi.secondaryContainer(activity), 14)
            } else {
                selectableItemBackground()
            }
        }
    }

    private fun drawerScrimAnimation(visible: Boolean) {
        scrim.animate().cancel()
        if (visible) {
            scrim.visibility = View.VISIBLE
            scrim.alpha = 0f
            scrim.animate().alpha(1f).setDuration(200L).start()
        } else {
            scrim.animate()
                .alpha(0f)
                .setDuration(160L)
                .withEndAction {
                    if (!opened) scrim.visibility = View.GONE
                }
                .start()
        }
    }

    private fun drawerWidth(): Int {
        val screen = activity.resources.displayMetrics.widthPixels
        return minOf(dp(340), (screen * 0.9f).toInt())
    }

    private fun divider(): View = View(activity).apply {
        setBackgroundColor(ChatUi.outline(activity))
        alpha = 0.35f
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(1),
        ).apply {
            leftMargin = dp(18)
            rightMargin = dp(18)
            topMargin = dp(6)
            bottomMargin = dp(6)
        }
    }

    private fun iconButton(icon: Int, description: String, onClick: () -> Unit): View =
        ImageView(activity).apply {
            setImageResource(icon)
            background = ContextCompat.getDrawable(activity, R.drawable.bg_icon_button)
            ImageViewCompat.setImageTintList(
                this,
                ColorStateList.valueOf(ChatUi.onSurfaceVariant(activity)),
            )
            contentDescription = description
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
            isClickable = true
            isFocusable = true
            setOnClickListener { onClick() }
        }

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(radiusDp).toFloat()
            setColor(color)
        }

    private fun hideKeyboard() {
        val manager = activity.getSystemService(Context.INPUT_METHOD_SERVICE)
            as? InputMethodManager
            ?: return
        manager.hideSoftInputFromWindow(root.windowToken, 0)
    }

    private fun selectableItemBackground(): android.graphics.drawable.Drawable? {
        val out = android.util.TypedValue()
        return if (activity.theme.resolveAttribute(
                android.R.attr.selectableItemBackground,
                out,
                true,
            )
        ) {
            ContextCompat.getDrawable(activity, out.resourceId)
        } else {
            null
        }
    }

    private fun dp(value: Int): Int = ChatUi.dp(activity, value)
}
