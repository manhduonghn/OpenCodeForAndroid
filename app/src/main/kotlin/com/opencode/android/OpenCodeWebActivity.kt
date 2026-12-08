package com.opencode.android

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import com.google.android.material.appbar.MaterialToolbar
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.snackbar.Snackbar
import java.io.File
import java.util.concurrent.Executors

/**
 * Native shell for the OpenCode server. The actual OpenCode server runs as a foreground service
 * and [ChatScreen] talks to it directly.
 *
 * The first start installs the Linux toolchain and OpenCode, which takes several minutes on a
 * phone. The activity shows the progress of [OpenCodeBootstrap] instead of an empty screen and
 * only opens the chat once the server really accepts authenticated requests.
 *
 * Rotation and other configuration changes are handled without recreating the activity, so the
 * native editor keeps its unsaved buffer and the chat keeps its scroll position.
 *
 * The settings panel groups everything that does not belong to the chat itself: the session that
 * is open, updates, the wake lock and shared storage. Files, GitHub, Git changes, the editor and
 * the image preview are full-screen destinations layered above the chat.
 */
class OpenCodeWebActivity : AppCompatActivity(), OpenCodeBootstrap.InstallListener {

    private val viewModel: OpenCodeUiState by viewModels()

    /** Single owner of pairing, cookies and the session identity. */
    private lateinit var gateway: SessionGateway

    /** Observes supervisor transitions instead of polling a server generation on a timer. */
    private val runtimeStateListener: (RuntimeState) -> Unit = { state ->
        handler.post {
            if (destroyed) return@post
            when (state.phase) {
                RuntimePhase.RESTARTING -> reconnectToRestartedServer()
                RuntimePhase.STOPPED -> updateProgress()
                RuntimePhase.DEGRADED -> {
                    showStatusPane()
                    showBootPanel(
                        getString(R.string.opencode_status_starting),
                        getString(R.string.opencode_reconnecting_detail),
                    )
                }
                RuntimePhase.HEALTHY -> {
                    gateway.onGenerationChanged(state.generation)
                    // A server that recovered from DEGRADED without a restart never emits
                    // RESTARTING, and the poll was already removed once the chat loaded. Reveal
                    // the chat again so the boot card cannot stay up forever after a slow start.
                    if (pageLoaded && viewModel.webReady && ::chatScreen.isInitialized &&
                        statusPanel.visibility == View.VISIBLE
                    ) {
                        showChatPane()
                        updateStatusSubtitle(ConnectionState.RUNNING)
                        chatScreen.resume()
                    }
                }
                else -> Unit
            }
        }
    }

    private lateinit var root: FrameLayout

    private lateinit var chatContainer: FrameLayout
    private lateinit var chatScreen: ChatScreen
    private lateinit var statusPanel: View
    private lateinit var bootCard: View
    private lateinit var statusStage: TextView
    private lateinit var statusTitle: TextView
    private lateinit var statusDetail: TextView
    private lateinit var statusProgress: ProgressBar
    private lateinit var statusRetry: Button
    private lateinit var statusDetailsToggle: Button
    private lateinit var statusCopy: Button
    private lateinit var statusLog: TextView
    private lateinit var bootStepIcons: List<ImageView>
    private lateinit var bootStepStates: List<TextView>

    /** Paints the three boot steps; the activity only reports stage transitions to it. */
    private lateinit var bootStepper: BootStepper

    /** The update rows of the settings panel. */
    private lateinit var updatesController: UpdatesController

    /** Battery optimization and the keep-alive help dialog. */
    private lateinit var batteryController: BatteryController

    /** The "All files access" flow of the settings panel. */
    private lateinit var storageAccessController: StorageAccessController

    /** Connection state painted into the shared drawer. */
    private var connectionState = ConnectionState.STARTING
    private var subtitlePainted = false

    private lateinit var settingsPanel: View
    /** Shared navigation for Files, Git changes, GitHub, the terminal and Settings. */
    private lateinit var appDrawer: AppNavigationDrawer
    private lateinit var filesScreen: FilesScreen
    private lateinit var githubScreen: GithubScreen
    private lateinit var gitChangesScreen: GitChangesScreen
    private lateinit var editorScreen: EditorScreen
    private lateinit var imagePreviewScreen: ImagePreviewScreen
    private lateinit var mediaPreviewScreen: MediaPreviewScreen
    private lateinit var terminalScreen: TerminalScreen
    private lateinit var updatesCurrent: TextView
    private lateinit var updatesStatus: TextView
    private lateinit var updatesCheck: Button
    private lateinit var updatesUpdate: Button
    private lateinit var updatesAuto: MaterialSwitch
    private lateinit var wakeLockSwitch: MaterialSwitch
    private lateinit var wakeLockStatus: TextView
    private lateinit var batteryOptimizationButton: Button
    private lateinit var bootStartSwitch: MaterialSwitch
    private lateinit var watchdogSwitch: MaterialSwitch
    private lateinit var keepAliveHelpButton: Button
    private lateinit var editorWordWrapSwitch: MaterialSwitch
    private lateinit var autoApproveSwitch: MaterialSwitch
    private lateinit var infoAppVersion: TextView
    private lateinit var infoOpencodeVersion: TextView

    private val handler = Handler(Looper.getMainLooper())

    /**
     * The reachability check opens a socket to 127.0.0.1. Doing that on the main thread throws
     * [android.os.NetworkOnMainThreadException], so the probe runs here and the result is posted
     * back to the UI thread.
     */
    private val probeExecutor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "opencode-web-probe").apply { isDaemon = true }
    }

    /** Network and process work of the settings panel, never the UI thread. */
    private val backgroundExecutor = Executors.newCachedThreadPool { runnable ->
        Thread(runnable, "opencode-settings").apply { isDaemon = true }
    }

    private var probeInFlight = false
    private var destroyed = false
    private var waitingForInstall = false
    private var lastServiceStart = 0L

    /**
     * Failed probes since the last successful load. The server needs about half a second to open
     * its port after a cold start, so the first retries are much shorter than the interval used
     * while an installation is still running.
     */
    private var probeFailures = 0

    /**
     * True once the native chat is on screen. It is stored in the ViewModel, so a rotation does
     * not repeat the boot handshake.
     */
    private var pageLoaded: Boolean
        get() = viewModel.pageLoaded
        set(value) {
            viewModel.pageLoaded = value
        }

    /** Number of failed loads of the chat, the automatic retry stops after a few of them. */
    private var loadFailures = 0

    /** Session that has to be opened after the start page finished loading. */
    private var pendingSessionId: String?
        get() = viewModel.pendingSessionId
        set(value) {
            viewModel.pendingSessionId = value
        }

    /** True when a launcher shortcut asked for a fresh session once the chat is ready. */
    private var pendingNewSession: Boolean
        get() = viewModel.pendingNewSession
        set(value) {
            viewModel.pendingNewSession = value
        }

    /** Text an Android share target handed over, applied to the next new session. */
    private var pendingShareText: String?
        get() = viewModel.pendingShareText
        set(value) {
            viewModel.pendingShareText = value
        }

    /** Guards the listeners while the switches are filled from the preferences. */
    private var suppressSettingsCallbacks = false

    private val storagePermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { _ ->
        if (destroyed) return@registerForActivityResult
        if (::filesScreen.isInitialized) filesScreen.onStoragePermissionResult()
    }

    /** Android 13+ gates the foreground-service notification on this runtime permission. */
    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { _ -> Unit }

    private val poll: Runnable = object : Runnable {
        override fun run() {
            if (destroyed || probeInFlight || probeExecutor.isShutdown) return
            probeInFlight = true
            probeExecutor.execute {
                // Readiness is a contract with the supervisor, not an open TCP socket. The state
                // can only be HEALTHY after an authenticated GET /api/info answered 200.
                val state = RuntimeStateHolder.state
                var ready = false
                try {
                    gateway.reloadPassword()
                    ready = state.phase == RuntimePhase.HEALTHY && gateway.healthy()
                } catch (e: Exception) {
                    // A probe must never kill the only retry loop: without this the boot card
                    // would stay up forever because probeInFlight is never reset.
                    Log.w(TAG, "The server readiness probe failed", e)
                }
                handler.post {
                    probeInFlight = false
                    if (destroyed) return@post
                    if (ready) {
                        probeFailures = 0
                        loadUi(state.generation, gateway.password)
                        return@post
                    }
                    updateProgress()
                    if (OpenCodeBootstrap.getInstallState().failed) return@post
                    val delay = if (probeFailures < 20) {
                        probeFailures++
                        150L
                    } else {
                        700L
                    }
                    handler.postDelayed(poll, delay)
                }
            }
        }
    }

    /**
     * The native chat is not ready yet. A cold server or a failed probe must not leave the
     * launcher on an endless spinner, so fall back to the retry loop.
     */
    private val bootTimeout: Runnable = object : Runnable {
        override fun run() {
            if (destroyed || !pageLoaded || viewModel.webReady) return
            Log.w(TAG, "The native chat did not become ready in time, retrying")
            failUi(
                getString(R.string.opencode_ui_unavailable),
                getString(R.string.opencode_ui_boot_timeout),
            )
        }
    }

    /**
     * After the transport guard has exhausted its retries, keep the native reconnect screen up
     * for a moment. A successful retry cancels this task; otherwise the chat is reconnected.
     */
    private val transportWatchdog: Runnable = object : Runnable {
        override fun run() {
            if (destroyed || !pageLoaded) return
            Log.i(TAG, "The native chat lost the server transport, reconnecting")
            reconnectToRestartedServer()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        WindowCompat.setDecorFitsSystemWindows(window, false)
        setContentView(R.layout.activity_main)
        bindViews()
        applyEdgeToEdge()
        applyContentWidths()
        bindSettings()
        applySystemBarAppearance()
        showBootStage(BootStage.ENVIRONMENT)
        updateStatusSubtitle(ConnectionState.STARTING)
        // A day/night switch recreates the activity. Reopen the terminal that was on screen and
        // let the new instance resolve its palette from the night (or light) resources.
        if (viewModel.terminalVisible) terminalScreen.show()

        // One owner for the session identity, so the notification and the chat agree on the
        // conversation that is open.
        gateway = SessionGateway(this, OpenCodeBootstrap.getServerPassword(this))
        OpenCodeSessionTracker.attach(this)
        RuntimeStateHolder.addListener(runtimeStateListener)

        // The native chat is created once per activity. The boot panel covers it until the
        // runtime is healthy and the probe has confirmed the password.
        chatContainer.visibility = View.GONE
        chatScreen = ChatScreen(
            this,
            chatContainer,
            viewModel.chat,
            object : ChatScreen.Listener {
                override fun onSessionChanged(id: String, directory: String) {
                    gateway.remember(id)
                    if (directory.isNotBlank()) {
                        OpenCodeSettings.setWorkspaceDir(this@OpenCodeWebActivity, directory)
                    }
                }

                override fun onOpenPath(path: String) {
                    openLocalPath(File(path))
                }

                override fun onShowSnack(message: String) {
                    showSnack(message)
                }

                // The chat drawer owns navigation now, so Files/Terminal/Settings are reached
                // from the conversation instead of a second app toolbar.
                override fun onOpenFiles() {
                    showFiles(workspaceDirectory())
                }

                override fun onOpenChangedFiles() {
                    openChangedFiles()
                }

                override fun onOpenGitHub() {
                    navigateFromDrawer(AppNavigationDrawer.Destination.GITHUB)
                }

                override fun onOpenTerminal() {
                    showTerminal()
                }

                override fun onOpenSettings() {
                    openSettings()
                }

                override fun onSetServerRunning(running: Boolean) {
                    if (running) startServerFromUi() else stopServerFromUi()
                }
            },
        )

        statusRetry.setOnClickListener { retryInstall() }
        statusDetailsToggle.setOnClickListener { toggleBootDetails() }
        statusCopy.setOnClickListener { copyBootError() }
        statusDetailsToggle.visibility = View.GONE
        statusCopy.visibility = View.GONE

        // Restore the progress of an installation that was interrupted by a process death.
        OpenCodeBootstrap.restoreState()
        OpenCodeBootstrap.addInstallListener(this)

        // The notification of the foreground service opens the session it was showing. The id is
        // kept in the ViewModel until the server is ready, so a rotation during boot does not
        // lose it.
        val requestedSession = consumeSessionIntent(intent)
        if (requestedSession != null) pendingSessionId = requestedSession
        if (consumeNewSessionIntent(intent)) pendingNewSession = true
        consumeShareIntent(intent)?.let { pendingShareText = it }

        // A rotation keeps the native chat that is already open. A rotation while the server is
        // still booting keeps the boot screen until the probe succeeds.
        val pageAlive = viewModel.pageLoaded && viewModel.webReady && !viewModel.transportDown
        if (pageAlive) {
            showChatPane()
            chatScreen.show(
                PORT,
                gateway.password.ifBlank { OpenCodeBootstrap.getServerPassword(this) },
                pendingSessionId,
            )
            pendingSessionId = null
            applyPendingSystemActions()
            handler.removeCallbacks(bootTimeout)
            updateStatusSubtitle(ConnectionState.RUNNING)
        } else {
            showStatusPane()
            if (viewModel.pageLoaded) {
                showBootPanel(
                    getString(R.string.opencode_loading_ui),
                    getString(R.string.opencode_loading_ui_detail),
                )
                showBootStage(BootStage.UI)
                updateStatusSubtitle(ConnectionState.RECONNECTING)
                handler.removeCallbacks(bootTimeout)
                handler.postDelayed(bootTimeout, BOOT_TIMEOUT_MS)
            } else {
                showBootStage(BootStage.ENVIRONMENT)
                updateStatusSubtitle(ConnectionState.STARTING)
            }
        }

        // Make sure the OpenCode server is running. Opening the activity is an explicit start
        // and overrides a previous Stop, but a rotation must not undo a Stop from the drawer.
        if (RuntimeStateHolder.state.phase != RuntimePhase.STOPPED) {
            OpenCodeSettings.setStoppedByUser(this, false)
            startServerService()
        }
        // The watchdog only needs to be scheduled once, ensureScheduled is idempotent.
        OpenCodeWatchdog.ensureScheduled(this)
        // Keep ~/storage/shared and ~/storage/sdcardN available to the terminal/agent even though
        // the Settings screen no longer exposes a workspace panel.
        backgroundExecutor.execute { OpenCodeStorage.ensureLinks(this) }
        probeFailures = 0
        if (!viewModel.pageLoaded) {
            handler.post(poll)
        } else if (pageAlive) {
            if (requestedSession != null) openSession(requestedSession)
        } else {
            // The chat was loaded but its transport is down; wait for the supervisor transition
            // instead of loading it twice.
            handler.removeCallbacks(poll)
        }
    }

    private fun bindViews() {
        root = findViewById(R.id.root)
        chatContainer = findViewById(R.id.chat_container)
        statusPanel = findViewById(R.id.status_panel)
        bootCard = findViewById(R.id.boot_card)
        statusStage = findViewById(R.id.status_stage)
        statusTitle = findViewById(R.id.status_title)
        statusDetail = findViewById(R.id.status_detail)
        statusProgress = findViewById(R.id.status_progress)
        statusRetry = findViewById(R.id.status_retry)
        statusDetailsToggle = findViewById(R.id.status_details_toggle)
        statusCopy = findViewById(R.id.status_copy)
        statusLog = findViewById(R.id.status_log)
        bootStepIcons = listOf(
            findViewById(R.id.boot_step1_icon),
            findViewById(R.id.boot_step2_icon),
            findViewById(R.id.boot_step3_icon),
        )
        bootStepStates = listOf(
            findViewById(R.id.boot_step1_state),
            findViewById(R.id.boot_step2_state),
            findViewById(R.id.boot_step3_state),
        )
        bootStepper = BootStepper(this, statusStage, bootStepIcons, bootStepStates)

        settingsPanel = findViewById(R.id.settings_panel)
        updatesCurrent = findViewById(R.id.updates_current)
        updatesStatus = findViewById(R.id.updates_status)
        updatesCheck = findViewById(R.id.updates_check)
        updatesUpdate = findViewById(R.id.updates_update)
        updatesAuto = findViewById(R.id.updates_auto)
        wakeLockSwitch = findViewById(R.id.wakelock_switch)
        wakeLockStatus = findViewById(R.id.wakelock_status)
        batteryOptimizationButton = findViewById(R.id.battery_optimization_button)
        bootStartSwitch = findViewById(R.id.boot_start_switch)
        watchdogSwitch = findViewById(R.id.watchdog_switch)
        keepAliveHelpButton = findViewById(R.id.keepalive_help_button)
        editorWordWrapSwitch = findViewById(R.id.settings_editor_word_wrap)
        autoApproveSwitch = findViewById(R.id.settings_auto_approve)
        infoAppVersion = findViewById(R.id.info_app_version)
        infoOpencodeVersion = findViewById(R.id.info_opencode_version)

        updatesController = UpdatesController(
            this,
            handler,
            backgroundExecutor,
            { destroyed },
            updatesCurrent,
            updatesStatus,
            updatesCheck,
            updatesUpdate,
        )
        batteryController = BatteryController(this, batteryOptimizationButton) { message ->
            showSnack(message)
        }
        storageAccessController = StorageAccessController(
            this,
            { OpenCodeStorage.hasAllFilesAccess() },
            { OpenCodeStorage.hasLegacyPermission(this) },
            { storagePermissionLauncher.launch(StorageAccessController.LEGACY_PERMISSIONS) },
            { message -> showSnack(message) },
        )
    }

    private fun bindSettings() {
        githubScreen = GithubScreen(
            this,
            object : GithubScreen.Listener {
                override fun onOpenNavigation() {
                    openAppDrawer(AppNavigationDrawer.Destination.GITHUB)
                }

                override fun onGithubClosed() {
                    filesScreen.refreshGitStatus()
                }

                override fun onGitHubAuthChanged() {
                    filesScreen.refreshGitStatus()
                    restartServerForGitHub()
                }

                override fun onCloneCompleted(directory: File) {
                    // A finished clone is the moment the user wants to see the files, so leave
                    // GitHub and open the new checkout in Files. The checkout is not registered
                    // as a chat by itself: the chat button of Files creates or reopens the
                    // session in that folder, and a new chat from the start page stays in HOME.
                    githubScreen.hide()
                    filesScreen.show()
                    filesScreen.openDirectory(directory)
                }

                override fun onOpenDirectory(directory: File) {
                    githubScreen.hide()
                    filesScreen.show()
                    filesScreen.openDirectory(directory)
                }

                override fun onOpenGitChanges(root: File) {
                    gitChangesScreen.show(root)
                }
            },
        )

        gitChangesScreen = GitChangesScreen(
            this,
            object : GitChangesScreen.Listener {
                override fun onOpenNavigation() {
                    openAppDrawer(AppNavigationDrawer.Destination.CHANGES)
                }

                override fun onGitChangesClosed() {
                    filesScreen.refreshGitStatus()
                }

                override fun onOpenFile(file: File) {
                    openFileInApp(file)
                }

                override fun onOpenDirectory(directory: File) {
                    gitChangesScreen.hide()
                    filesScreen.show()
                    filesScreen.openDirectory(directory)
                }

                override fun onOpenGitHub() {
                    gitChangesScreen.hide()
                    githubScreen.show()
                }
            },
        )

        editorScreen = EditorScreen(
            this,
            object : EditorScreen.Listener {
                override fun onEditorClosed() {
                    filesScreen.refreshGitStatus()
                    if (gitChangesScreen.isVisible) gitChangesScreen.refresh()
                }

                override fun onFileSaved(file: File) {
                    filesScreen.refreshGitStatus()
                    if (gitChangesScreen.isVisible) gitChangesScreen.refresh()
                }

                override fun onOpenGitChanges(root: File) {
                    gitChangesScreen.show(root)
                }
            },
        )

        imagePreviewScreen = ImagePreviewScreen(
            this,
            object : ImagePreviewScreen.Listener {
                override fun onImageClosed() {
                    filesScreen.refreshGitStatus()
                }
            },
        )

        mediaPreviewScreen = MediaPreviewScreen(
            this,
            object : MediaPreviewScreen.Listener {
                override fun onMediaClosed() {
                    filesScreen.refreshGitStatus()
                }
            },
        )

        terminalScreen = TerminalScreen(
            this,
            object : TerminalScreen.Listener {
                override fun onOpenNavigation() {
                    openAppDrawer(AppNavigationDrawer.Destination.TERMINAL)
                }

                override fun onTerminalClosed() {
                    // The shell stays alive in TerminalSessions; only the open panel is forgotten.
                    viewModel.terminalVisible = false
                }
            },
        )

        filesScreen = FilesScreen(
            this,
            object : FilesScreen.Listener {
                override fun onOpenProject(directory: File) {
                    openProject(directory)
                }

                override fun onOpenChat(directory: File) {
                    openChatIn(directory)
                }

                override fun onOpenNavigation() {
                    openAppDrawer(AppNavigationDrawer.Destination.FILES)
                }

                override fun onOpenGitHub() {
                    githubScreen.show()
                }

                override fun onOpenTextFile(file: File) {
                    editorScreen.show(file)
                }

                override fun onOpenImage(file: File) {
                    imagePreviewScreen.show(file)
                }

                override fun onOpenMedia(file: File) {
                    mediaPreviewScreen.show(file)
                }

                override fun onOpenGitChanges(root: File) {
                    gitChangesScreen.show(root)
                }
            },
            { storageAccessController.request() },
        )

        appDrawer = AppNavigationDrawer(
            this,
            root,
            handler,
            backgroundExecutor,
        ) { destination -> navigateFromDrawer(destination) }
        findViewById<MaterialToolbar>(R.id.settings_toolbar).apply {
            tintActionIcons()
            setNavigationIcon(R.drawable.ic_menu)
            setNavigationContentDescription(R.string.opencode_nav_open)
            setNavigationOnClickListener {
                openAppDrawer(AppNavigationDrawer.Destination.SETTINGS)
            }
        }
        findViewById<View>(R.id.info_about).setOnClickListener { showAbout() }

        updatesCheck.setOnClickListener { updatesController.check() }
        updatesUpdate.setOnClickListener { updatesController.startUpdate() }
        updatesAuto.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsCallbacks) return@setOnCheckedChangeListener
            OpenCodeSettings.setAutoUpdateCheck(this, checked)
        }
        wakeLockSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsCallbacks) return@setOnCheckedChangeListener
            OpenCodeService.setWakeLockEnabled(this, checked)
            wakeLockStatus.text = getString(
                if (checked) R.string.opencode_battery_wakelock_on
                else R.string.opencode_battery_wakelock_off,
            )
        }
        batteryOptimizationButton.setOnClickListener { batteryController.requestIgnore() }
        bootStartSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsCallbacks) return@setOnCheckedChangeListener
            OpenCodeSettings.setBootStartEnabled(this, checked)
        }
        watchdogSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsCallbacks) return@setOnCheckedChangeListener
            OpenCodeWatchdog.setEnabled(this, checked)
        }
        keepAliveHelpButton.setOnClickListener { batteryController.showKeepAliveHelp() }
        editorWordWrapSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsCallbacks) return@setOnCheckedChangeListener
            OpenCodeSettings.setEditorWordWrap(this, checked)
        }
        autoApproveSwitch.setOnCheckedChangeListener { _, checked ->
            if (suppressSettingsCallbacks) return@setOnCheckedChangeListener
            OpenCodeSettings.setAutoApprovePermissions(this, checked)
        }

        onBackPressedDispatcher.addCallback(
            this,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    when {
                        appDrawer.isOpen -> appDrawer.close()
                        terminalScreen.isVisible -> terminalScreen.goBack()
                        editorScreen.isVisible -> editorScreen.goBack()
                        mediaPreviewScreen.isVisible -> mediaPreviewScreen.goBack()
                        imagePreviewScreen.isVisible -> imagePreviewScreen.goBack()
                        gitChangesScreen.isVisible -> gitChangesScreen.goBack()
                        githubScreen.isVisible -> githubScreen.goBack()
                        filesScreen.isVisible -> filesScreen.goBack()
                        settingsPanel.visibility == View.VISIBLE -> closeSettings()
                        ::chatScreen.isInitialized && chatScreen.onBackPressed() -> Unit
                        else -> {
                            isEnabled = false
                            onBackPressedDispatcher.onBackPressed()
                        }
                    }
                }
            },
        )
    }

    private fun openSettings() {
        if (::terminalScreen.isInitialized) terminalScreen.hide()
        OverlayMotion.reveal(settingsPanel)
        renderSettings()
    }

    private fun closeSettings() {
        OverlayMotion.conceal(settingsPanel)
    }

    /**
     * Directories open in the Files screen, text and images in the native viewers, everything else
     * in the system chooser. A path that no longer exists opens its parent directory, so the user
     * can see where it went instead of a dead snackbar.
     */
    private fun openLocalPath(file: File) {
        if (file.isDirectory) {
            showFiles()
            filesScreen.openDirectory(file)
            return
        }
        if (file.exists()) {
            openFileInApp(file)
            return
        }
        val parent = file.parentFile
        if (parent != null && parent.isDirectory) {
            showFiles()
            filesScreen.openDirectory(parent)
        } else {
            showSnack(getString(R.string.opencode_files_open_failed))
        }
    }

    /** Text, images, video and audio open in the native viewers; everything else goes to the system. */
    private fun openFileInApp(file: File) {
        when {
            FileActions.isTextFile(file) -> editorScreen.show(file)
            FileActions.isImageFile(file) -> imagePreviewScreen.show(file)
            FileActions.isVideoFile(file) || FileActions.isAudioFile(file) ->
                mediaPreviewScreen.show(file)
            !FileActions.openExternal(this, file) ->
                showSnack(getString(R.string.opencode_files_open_failed))
        }
    }

    private fun showTerminal() {
        viewModel.terminalVisible = true
        terminalScreen.show()
    }

    private fun showFiles(directory: File? = null) {
        if (::terminalScreen.isInitialized) terminalScreen.hide()
        // Ask for shared storage the moment the Files destination is opened, not only after the
        // user navigates into a storage volume.
        filesScreen.show(
            requestStoragePermission = !OpenCodeStorage.hasStoragePermission(this),
            directory = directory,
        )
    }

    private fun workspaceDirectory(): File = File(OpenCodeSettings.workspaceDir(this))

    /* ------------------------------------------------------------------ navigation drawer */

    private fun openAppDrawer(current: AppNavigationDrawer.Destination) {
        if (::appDrawer.isInitialized) appDrawer.open(current)
    }

    /**
     * One destination at a time. The overlays used to stack (Files -> GitHub -> Settings), which
     * left the back button walking a history the drawer never showed. Switching from the drawer
     * now closes the previous primary destination first.
     */
    private fun navigateFromDrawer(destination: AppNavigationDrawer.Destination) {
        when (destination) {
            AppNavigationDrawer.Destination.CHAT -> showChatFromDrawer()
            AppNavigationDrawer.Destination.FILES -> {
                closePrimaryPanels()
                showFiles(workspaceDirectory())
            }
            AppNavigationDrawer.Destination.CHANGES -> openChangedFiles()
            AppNavigationDrawer.Destination.GITHUB -> {
                closePrimaryPanels()
                githubScreen.show()
            }
            AppNavigationDrawer.Destination.TERMINAL -> {
                closePrimaryPanels()
                showTerminal()
            }
            AppNavigationDrawer.Destination.SETTINGS -> {
                closePrimaryPanels()
                openSettings()
            }
        }
    }

    private fun closePrimaryPanels() {
        if (::terminalScreen.isInitialized) terminalScreen.hide()
        if (::gitChangesScreen.isInitialized) gitChangesScreen.hide()
        if (::githubScreen.isInitialized) githubScreen.hide()
        if (::filesScreen.isInitialized) filesScreen.hide()
        if (::settingsPanel.isInitialized && settingsPanel.visibility == View.VISIBLE) {
            closeSettings()
        }
    }

    private fun showChatFromDrawer() {
        closePrimaryPanels()
        val chatReady = pageLoaded && viewModel.webReady && !viewModel.transportDown
        if (chatReady) {
            showChatPane()
            if (::chatScreen.isInitialized) chatScreen.resume()
        } else {
            showStatusPane()
        }
    }

    /**
     * Open the changed-files destination for the folder being browsed, or for the workspace when
     * the drawer was opened from another destination. Resolving the repository touches the disk,
     * so it happens on the background executor rather than on the UI thread.
     */
    private fun openChangedFiles() {
        if (!OpenCodeGitHub.gitAvailable()) {
            showSnack(getString(R.string.opencode_nav_workspace_no_git))
            return
        }
        val fromFiles = ::filesScreen.isInitialized && filesScreen.isVisible
        val base = if (fromFiles) filesScreen.currentDirectory() else workspaceDirectory()
        backgroundExecutor.execute {
            val repo = OpenCodeGitHub.findRepoRoot(base)
            handler.post {
                if (destroyed) return@post
                // Keep the current destination when the folder is not a checkout; closing it
                // first would leave the user on an empty screen behind the explanation.
                if (repo == null) {
                    showSnack(getString(R.string.opencode_files_git_no_repo))
                    return@post
                }
                closePrimaryPanels()
                gitChangesScreen.show(repo)
            }
        }
    }

    /* ------------------------------------------------------------------ app shell */

    /**
     * Draw behind the system bars and pad the root by the actual insets.
     *
     * The activity is edge-to-edge (Android 15 enforces it anyway), so the boot card and the chat
     * all live inside one surface. Padding the root by the system bars keeps the chat input above
     * the navigation bar, and the IME inset shrinks the chat instead of covering its input when
     * the keyboard opens.
     */
    private fun applyEdgeToEdge() {
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
            applyContentWidths()
            WindowInsetsCompat.CONSUMED
        }
        ViewCompat.requestApplyInsets(root)
    }

    /**
     * Keep long forms readable on a tablet or in landscape: the boot card never grows past
     * 480dp and the settings/files content past 640dp. Both stay centered instead of stretching
     * across the whole window.
     */
    private fun applyContentWidths() {
        val usable = (resources.displayMetrics.widthPixels -
            root.paddingLeft - root.paddingRight).coerceAtLeast(0)
        if (usable <= 0) return
        val margins = 2 * resources.getDimensionPixelSize(R.dimen.screen_margin)
        val bootWidth = minOf(
            (usable - margins).coerceAtLeast(0),
            resources.getDimensionPixelSize(R.dimen.boot_card_max_width),
        )
        applyWidth(bootCard, bootWidth)
        // The settings and files content bring their own screen margins, so only the card limit
        // applies here. Without it a tablet would stretch every row across the whole screen.
        val contentWidth = minOf(usable, resources.getDimensionPixelSize(R.dimen.content_max_width))
        applyWidth(findViewById(R.id.settings_content), contentWidth)
        applyWidth(findViewById(R.id.files_content), contentWidth)
    }

    /** Keep long forms readable on tablets and in landscape instead of stretching them edge to edge. */
    private fun applyWidth(view: View, width: Int) {
        when (val params = view.layoutParams) {
            is FrameLayout.LayoutParams -> {
                if (params.width == width && params.gravity == Gravity.CENTER_HORIZONTAL) return
                params.width = width
                params.gravity = Gravity.CENTER_HORIZONTAL
                view.layoutParams = params
            }
            is LinearLayout.LayoutParams -> {
                if (params.width == width && params.gravity == Gravity.CENTER_HORIZONTAL) return
                params.width = width
                params.gravity = Gravity.CENTER_HORIZONTAL
                view.layoutParams = params
            }
            else -> {
                if (params.width == width) return
                params.width = width
                view.layoutParams = params
            }
        }
    }

    /**
     * Rotation, multi-window and keyboard changes are handled here instead of recreating the
     * activity, so the chat keeps its scroll position.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        applySystemBarAppearance()
        applyContentWidths()
        updateStatusSubtitle(connectionState, force = true)
        if (::appDrawer.isInitialized) appDrawer.onConfigurationChanged()
        if (::terminalScreen.isInitialized) terminalScreen.onConfigurationChanged()
        if (::githubScreen.isInitialized) githubScreen.onConfigurationChanged()
        ViewCompat.requestApplyInsets(root)
    }

    /* ------------------------------------------------------------------ boot stepper */

    /** Move the boot panel to [stage] and repaint the three step rows. */
    private fun showBootStage(stage: BootStage) = bootStepper.show(stage)

    /** Mark [stage] as failed so its row turns red and later rows stay pending. */
    private fun failBootStage(stage: BootStage) = bootStepper.fail(stage)

    /** The semantic status dot and connection label shown in the shared drawer. */
    private fun updateStatusSubtitle(state: ConnectionState, force: Boolean = false) {
        if (!force && subtitlePainted && connectionState == state) return
        connectionState = state
        subtitlePainted = true
        val dotColor = when (state) {
            ConnectionState.RUNNING -> ContextCompat.getColor(this, R.color.oc_success)
            ConnectionState.STARTING,
            ConnectionState.RECONNECTING,
            -> ContextCompat.getColor(this, R.color.oc_warning)
            ConnectionState.OFFLINE,
            ConnectionState.STOPPED,
            -> MaterialColors.getColor(
                this,
                androidx.appcompat.R.attr.colorError,
                ContextCompat.getColor(this, R.color.oc_error),
            )
        }
        val label = getString(
            when (state) {
                ConnectionState.RUNNING -> R.string.opencode_connection_running
                ConnectionState.STARTING -> R.string.opencode_connection_starting
                ConnectionState.RECONNECTING -> R.string.opencode_connection_reconnecting
                ConnectionState.OFFLINE -> R.string.opencode_connection_offline
                ConnectionState.STOPPED -> R.string.opencode_connection_stopped
            },
        )
        if (::appDrawer.isInitialized) appDrawer.setServerState(label, dotColor)
    }

    private fun toggleBootDetails() {
        val expanded = statusLog.visibility == View.VISIBLE
        statusLog.visibility = if (expanded) View.GONE else View.VISIBLE
        statusDetailsToggle.setText(
            if (expanded) R.string.opencode_boot_details_show
            else R.string.opencode_boot_details_hide,
        )
    }

    private fun copyBootError() {
        val text = statusLog.text?.toString()?.ifBlank { null }
            ?: statusDetail.text?.toString().orEmpty()
        if (text.isEmpty()) return
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(getString(R.string.opencode_boot_copy_error), text),
        )
        showSnack(getString(R.string.opencode_boot_error_copied))
    }

    private fun showSnack(
        message: String,
        duration: Int = Snackbar.LENGTH_LONG,
        actionText: String? = null,
        action: (() -> Unit)? = null,
    ) {
        if (destroyed) return
        val bar = Snackbar.make(root, message, duration)
        if (actionText != null && action != null) bar.setAction(actionText) { action() }
        bar.show()
    }

    /* ------------------------------------------------------------------ server actions */

    private fun showAbout() {
        val installed = OpenCodeBootstrap.getInstalledVersion()
            .ifEmpty { getString(R.string.opencode_about_version_unknown) }
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.opencode_about)
            .setMessage(
                getString(R.string.opencode_about_message, BuildConfig.VERSION_NAME, installed),
            )
            .setPositiveButton(android.R.string.ok, null)
            .show()
    }

    /**
     * Start the server from the drawer switch. When the transcript is already on screen the chat
     * stays visible and its event stream reconnects by itself, so the same switch can stop and
     * start the server without losing the drawer.
     */
    private fun startServerFromUi() {
        OpenCodeSettings.setStoppedByUser(this, false)
        if (pageLoaded) {
            updateStatusSubtitle(ConnectionState.STARTING)
            startServerService()
            return
        }
        // A running install means we must not start the service yet.
        waitingForInstall = !OpenCodeBootstrap.isRuntimeComplete()
        if (waitingForInstall) {
            statusRetry.visibility = View.GONE
            statusProgress.visibility = View.VISIBLE
            bootStepper.clearFailure()
            showBootStage(BootStage.ENVIRONMENT)
            showBootPanel(
                getString(R.string.opencode_preparing),
                getString(R.string.opencode_preparing_detail),
            )
            OpenCodeBootstrap.setupIfNeeded(this, null)
        } else {
            bootStepper.clearFailure()
            showBootStage(BootStage.SERVER)
            showBootPanel(
                getString(R.string.opencode_starting),
                getString(R.string.opencode_preparing_detail),
            )
            startServerService()
        }
        showStatusPane()
        updateStatusSubtitle(ConnectionState.STARTING)
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    /**
     * Stop the server from the drawer switch. The chat stays on screen with its disconnected
     * banner so the switch is still reachable and can start the server again.
     */
    private fun stopServerFromUi() {
        OpenCodeSettings.setStoppedByUser(this, true)
        try {
            val intent = Intent(this, OpenCodeService::class.java)
                .putExtra("action", OpenCodeService.ACTION_STOP)
            startForegroundService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not stop the server", e)
        }
        updateStatusSubtitle(ConnectionState.STOPPED)
        if (pageLoaded) {
            showSnack(getString(R.string.opencode_notification_stopped))
            return
        }
        viewModel.webReady = false
        viewModel.transportDown = false
        waitingForInstall = false
        loadFailures = 0
        pendingSessionId = null
        bootStepper.clearFailure()
        if (::chatScreen.isInitialized) chatScreen.hide()
        showStatusPane()
        showBootStage(BootStage.SERVER)
        showBootPanel(
            getString(R.string.opencode_notification_stopped),
            getString(R.string.opencode_notification_stopped_text),
        )
        statusProgress.visibility = View.GONE
        statusRetry.visibility = View.VISIBLE
        handler.removeCallbacks(bootTimeout)
        handler.removeCallbacks(transportWatchdog)
        handler.removeCallbacks(poll)
    }

    private fun renderSettings() {
        suppressSettingsCallbacks = true
        updatesAuto.isChecked = OpenCodeSettings.autoUpdateCheck(this)
        wakeLockSwitch.isChecked = OpenCodeSettings.wakeLockEnabled(this)
        bootStartSwitch.isChecked = OpenCodeSettings.bootStartEnabled(this)
        watchdogSwitch.isChecked = OpenCodeSettings.watchdogEnabled(this)
        editorWordWrapSwitch.isChecked = OpenCodeSettings.editorWordWrap(this)
        autoApproveSwitch.isChecked = OpenCodeSettings.autoApprovePermissions(this)
        suppressSettingsCallbacks = false

        infoAppVersion.text = BuildConfig.VERSION_NAME
        infoOpencodeVersion.text = OpenCodeBootstrap.getInstalledVersion()
            .ifEmpty { getString(R.string.opencode_about_version_unknown) }
        updatesController.render()
        wakeLockStatus.text = getString(
            if (OpenCodeSettings.wakeLockEnabled(this)) R.string.opencode_battery_wakelock_on
            else R.string.opencode_battery_wakelock_off,
        )
        batteryController.render()
    }

    private fun listMessage(message: String): View {
        val view = TextView(this)
        view.text = message
        view.setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOutline, getColor(R.color.oc_text_faint)))
        view.setTextAppearance(R.style.TextAppearance_OpenCode_BodySmall)
        view.setPadding(dp(2), dp(8), dp(2), dp(4))
        return view
    }

    /** True when the runtime and the native chat are ready to open or create a chat. */
    private fun isChatReady(): Boolean = OpenCodeBootstrap.isRuntimeComplete() && pageLoaded

    /**
     * The chat/actions that need the server cannot work while libraries are still downloading or
     * the server is not up. Return to the install/boot screen instead of leaving the user on a
     * blank screen or showing a spurious chat error.
     */
    private fun showSetupScreen() {
        if (::filesScreen.isInitialized) filesScreen.hide()
        if (::terminalScreen.isInitialized) terminalScreen.hide()
        if (::imagePreviewScreen.isInitialized) imagePreviewScreen.goBack()
        if (::gitChangesScreen.isInitialized) gitChangesScreen.hide()
        if (::githubScreen.isInitialized) githubScreen.hide()
        if (::editorScreen.isInitialized) editorScreen.goBack()
        if (settingsPanel.visibility == View.VISIBLE) closeSettings()
        if (pageLoaded) return
        if (::chatScreen.isInitialized) chatScreen.hide()
        showStatusPane()
        if (!OpenCodeBootstrap.isRuntimeComplete()) {
            if (OpenCodeBootstrap.isInstallRunning()) {
                applyState(OpenCodeBootstrap.getInstallState())
            } else {
                // Install was never started or was interrupted: start it and show progress.
                waitingForInstall = true
                statusRetry.visibility = View.GONE
                statusProgress.visibility = View.VISIBLE
                bootStepper.clearFailure()
                showBootStage(BootStage.ENVIRONMENT)
                showBootPanel(
                    getString(R.string.opencode_preparing),
                    getString(R.string.opencode_preparing_detail),
                )
                updateStatusSubtitle(ConnectionState.STARTING)
                OpenCodeBootstrap.setupIfNeeded(this, null)
            }
        } else {
            // Runtime is installed but the server/UI is not ready yet: resume the normal boot flow.
            waitingForInstall = false
            statusRetry.visibility = View.GONE
            statusProgress.visibility = View.VISIBLE
            statusProgress.isIndeterminate = true
            bootStepper.clearFailure()
            showBootStage(BootStage.SERVER)
            showBootPanel(
                getString(R.string.opencode_status_starting),
                getString(R.string.opencode_preparing_detail),
            )
            updateStatusSubtitle(ConnectionState.STARTING)
            startServerService()
            handler.removeCallbacks(poll)
            handler.post(poll)
        }
    }

    /** Create a session in [directory] so the project appears in the chat, then show it. */
    private fun openProject(directory: File) {
        if (!directory.isDirectory) return
        if (!isChatReady()) {
            showSetupScreen()
            return
        }
        if (::filesScreen.isInitialized) filesScreen.hide()
        // Remember the folder for the native terminal. The running server does not need a
        // restart: every session carries its own location, and the shell tool resolves its cwd
        // from that location instead of the process working directory.
        OpenCodeSettings.setWorkspaceDir(this, directory.absolutePath)
        showSnack(
            getString(R.string.opencode_picker_opening, directory.absolutePath),
            Snackbar.LENGTH_SHORT,
        )
        val secret = gateway.password
        backgroundExecutor.execute {
            val result = OpenCodeApi.createSession(PORT, secret, directory.absolutePath)
            handler.post {
                if (destroyed) return@post
                if (result.ok) {
                    closeSettings()
                    if (result.id != null) {
                        openSession(result.id)
                    } else {
                        chatScreen.reload()
                    }
                } else {
                    copyPath(directory.absolutePath)
                    showSnack(
                        getString(R.string.opencode_picker_open_failed, directory.absolutePath),
                        actionText = getString(R.string.opencode_files_copy_path),
                        action = { copyPath(directory.absolutePath) },
                    )
                }
            }
        }
    }

    /**
     * Open the chat of [directory]: the most recent session already located there, or a new one
     * when the folder has no chat yet. This is what the chat action of Files uses, so browsing a
     * checkout and tapping chat works in that checkout instead of returning to the last session.
     */
    private fun openChatIn(directory: File) {
        if (!directory.isDirectory) return
        if (!isChatReady()) {
            showSetupScreen()
            return
        }
        val target = directory.absoluteFile
        if (::filesScreen.isInitialized) filesScreen.hide()
        if (::terminalScreen.isInitialized) terminalScreen.hide()
        if (settingsPanel.visibility == View.VISIBLE) closeSettings()
        showSnack(
            getString(R.string.opencode_files_chat_opening, target.absolutePath),
            Snackbar.LENGTH_SHORT,
        )
        val secret = gateway.password
        backgroundExecutor.execute {
            val existing = OpenCodeApi.sessionList(PORT, secret, 3500)
                ?.firstOrNull { session -> sameDirectory(session.directory, target.absolutePath) }
            val created = if (existing == null) {
                OpenCodeApi.createSession(PORT, secret, target.absolutePath)
            } else {
                null
            }
            val id = existing?.id ?: created?.id
            handler.post {
                if (destroyed) return@post
                if (id != null) {
                    OpenCodeSettings.setWorkspaceDir(this, target.absolutePath)
                    openSession(id)
                } else {
                    if (::filesScreen.isInitialized) filesScreen.show()
                    showSnack(
                        getString(R.string.opencode_files_chat_failed, target.absolutePath),
                        actionText = getString(R.string.opencode_files_copy_path),
                        action = { copyPath(target.absolutePath) },
                    )
                }
            }
        }
    }

    /** Compare session directories even when one side reached them through a symlink. */
    private fun sameDirectory(first: String, second: String): Boolean {
        if (first.isEmpty() || second.isEmpty()) return false
        val left = File(first)
        val right = File(second)
        if (left.absolutePath == right.absolutePath) return true
        return try {
            left.canonicalPath == right.canonicalPath
        } catch (e: Exception) {
            false
        }
    }

    private fun copyPath(path: String) {
        try {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
            clipboard?.setPrimaryClip(ClipData.newPlainText("path", path))
        } catch (e: Exception) {
            // The clipboard may be unavailable; the caller shows the important message.
        }
    }

    /* ------------------------------------------------------------------ GitHub */

    /**
     * The GitHub token is passed to the server through its environment, which cannot change
     * after spawn, so a changed login still needs one intentional restart.
     */
    private fun restartServerForGitHub() {
        try {
            val intent = Intent(this, OpenCodeService::class.java)
                .putExtra("action", OpenCodeService.ACTION_RESTART)
            startForegroundService(intent)
        } catch (e: Exception) {
            Log.w(TAG, "Could not restart the server after the GitHub login", e)
        }
    }

    /* ------------------------------------------------------------------ lifecycle */

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        // Bringing the app to the front is an explicit start.
        OpenCodeSettings.setStoppedByUser(this, false)
        OpenCodeWatchdog.ensureScheduled(this)
        startServerService()
        // The notification of a running session opens exactly that session. The activity is
        // `singleTop`, so the existing native chat is reused instead of starting a second one.
        val requestedSession = consumeSessionIntent(intent)
        if (!pageLoaded) {
            if (requestedSession != null) pendingSessionId = requestedSession
            if (consumeNewSessionIntent(intent)) pendingNewSession = true
            consumeShareIntent(intent)?.let { pendingShareText = it }
            handler.removeCallbacks(poll)
            handler.post(poll)
        } else {
            if (requestedSession != null) openSession(requestedSession)
            if (consumeNewSessionIntent(intent)) pendingNewSession = true
            consumeShareIntent(intent)?.let { pendingShareText = it }
            applyPendingSystemActions()
        }
    }

    override fun onStart() {
        super.onStart()
        if (::chatScreen.isInitialized && pageLoaded) chatScreen.resume()
    }

    override fun onStop() {
        // Android can kill the process after this callback without calling onDestroy. Give the
        // editor one last chance to put an unsaved buffer into its recovery file.
        if (::editorScreen.isInitialized) editorScreen.onBackground()
        if (::terminalScreen.isInitialized) terminalScreen.onBackground()
        if (::mediaPreviewScreen.isInitialized) mediaPreviewScreen.onBackground()
        if (::chatScreen.isInitialized) chatScreen.pause()
        // While the activity is gone the notification keeps the server alive. Supervisor changes
        // are observed through [runtimeStateListener], which stays registered for the lifetime of
        // the activity, so no polling timer is needed here.
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // A tutorial server may have moved a privileged port while the app was in the background.
        // The service heartbeat also scans, but this makes the information visible immediately.
        try {
            val context = applicationContext
            backgroundExecutor.execute {
                try {
                    MovedPortNotifier.report(context)
                } catch (e: Exception) {
                    Log.w(TAG, "Could not report the moved ports", e)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule the moved-port report", e)
        }
        // The screen was off for a while: the chat polls the server again when it is resumed.
        if (::chatScreen.isInitialized && pageLoaded) chatScreen.resume()
        // Returning from "Open in another app" may leave a modified file behind.
        if (::editorScreen.isInitialized) editorScreen.onActivityResumed()
        if (::terminalScreen.isInitialized) terminalScreen.onActivityResumed()
        // The GitHub device login finishes in the browser, so check the token as soon as the
        // activity comes back instead of leaving the code screen waiting for the next poll.
        if (::githubScreen.isInitialized) githubScreen.onActivityResumed()
        // A server that was replaced while the app was in the background changed its password.
        // The supervisor is the authority: compare the connected generation with the published
        // state instead of a service-owned counter.
        val state = RuntimeStateHolder.state
        if (pageLoaded && state.generation != 0 &&
            state.generation != viewModel.pairedServerGeneration
        ) {
            reconnectToRestartedServer()
        }
        if (::settingsPanel.isInitialized && settingsPanel.visibility == View.VISIBLE) {
            batteryController.render()
        }
        if (::filesScreen.isInitialized && filesScreen.isVisible) {
            filesScreen.onStoragePermissionResult()
        }
        offerBatteryOptimizationOnce()
    }

    /**
     * Open a chat session of the server in the native chat.
     *
     * Called for the session in the notification and when the app reopens its last conversation.
     * If the runtime is not ready yet the id waits in [pendingSessionId]; the first successful
     * load hands it to the native chat.
     */
    private fun openSession(id: String) {
        val sessionId = id.trim()
        if (!sessionId.startsWith("ses_")) return
        // The gateway records the id, the tracker and the persisted last session in one step.
        gateway.remember(sessionId)
        if (::terminalScreen.isInitialized) terminalScreen.hide()
        if (settingsPanel.visibility == View.VISIBLE) closeSettings()
        if (::filesScreen.isInitialized && filesScreen.isVisible) filesScreen.hide()
        if (!pageLoaded) {
            pendingSessionId = sessionId
            return
        }
        showChatPane()
        chatScreen.openSession(sessionId)
        updateStatusSubtitle(ConnectionState.RUNNING)
    }

    /**
     * Read and clear the session id of a notification PendingIntent, so a rotation or a second
     * resume of the same intent does not reopen a session the user already left.
     */
    private fun consumeSessionIntent(intent: Intent?): String? {
        val id = intent?.getStringExtra(EXTRA_SESSION_ID)?.trim()
            ?.takeIf { it.startsWith("ses_") }
        intent?.removeExtra(EXTRA_SESSION_ID)
        return id
    }

    /** Reads the launcher shortcut's action once, so a resume does not create another session. */
    private fun consumeNewSessionIntent(intent: Intent?): Boolean {
        if (intent?.action != ACTION_NEW_SESSION) return false
        intent.action = null
        return true
    }

    /**
     * Reads text shared into the app once. The next new session opens with the text in its
     * composer, leaving the user in control of sending it.
     */
    private fun consumeShareIntent(intent: Intent?): String? {
        if (intent?.action != Intent.ACTION_SEND) return null
        val shared = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)
            ?: intent.clipData?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.text
        val text = shared?.toString()?.trim()
        intent.action = null
        intent.removeExtra(Intent.EXTRA_TEXT)
        return text?.takeIf { it.isNotEmpty() }
    }

    /**
     * Reconnect the native chat to the server that replaced the old one, keeping the session the
     * user had open. The gateway re-reads the password for the new generation.
     */
    private fun reconnectToRestartedServer() {
        if (destroyed) return
        Log.i(TAG, "The server was replaced while the app was away, reconnecting the chat")
        val sessionId = (if (::chatScreen.isInitialized) chatScreen.currentSessionId() else null)
            ?: OpenCodeSettings.lastSessionId(this)
        if (::chatScreen.isInitialized) chatScreen.hide()
        showStatusPane()
        pageLoaded = false
        viewModel.webReady = false
        viewModel.routeReported = false
        loadFailures = 0
        pendingSessionId = sessionId
        // The gateway owns the credential: rebind the session to the new server, keeping the chat id.
        gateway.reloadPassword()
        gateway.remember(sessionId)
        gateway.onGenerationChanged(RuntimeStateHolder.state.generation)
        showBootStage(BootStage.UI)
        showBootPanel(
            getString(R.string.opencode_status_starting),
            getString(R.string.opencode_reconnecting),
        )
        updateStatusSubtitle(ConnectionState.RECONNECTING)
        handler.removeCallbacks(bootTimeout)
        handler.removeCallbacks(transportWatchdog)
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    /**
     * Ask for the battery optimization exemption until it is actually granted. Without it Doze and
     * OEM ROMs (Honor/MagicOS in particular) freeze or kill the server when the screen is off, which
     * is exactly how this app is used. The old "ask once" behaviour left a fresh install broken
     * forever after a single "later", so the prompt now returns after a cooldown. The settings
     * button stays available for immediate action.
     */
    private fun offerBatteryOptimizationOnce() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return
        if (batteryController.isIgnoring()) return
        if (!OpenCodeSettings.batteryPromptDue(this)) return
        OpenCodeSettings.markBatteryPromptShown(this)
        val oem = Build.MANUFACTURER.equals("HONOR", ignoreCase = true) ||
            Build.MANUFACTURER.equals("HUAWEI", ignoreCase = true)
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.opencode_battery_prompt_title)
            .setMessage(
                if (oem) R.string.opencode_battery_prompt_message_honor
                else R.string.opencode_battery_prompt_message,
            )
            .setPositiveButton(R.string.opencode_battery_prompt_allow) { _, _ ->
                batteryController.requestIgnore()
            }
            .setNegativeButton(R.string.opencode_battery_prompt_later, null)
            .show()
    }

    /**
     * Light or dark icons on the system bars, matching the Material You surfaces.
     *
     * `android:windowLightNavigationBar` only exists from API 27 while minSdk is 26, but the
     * flag behind it is already available there, so the appearance is applied through the insets
     * controller instead of relying on the theme attribute alone.
     */
    private fun applySystemBarAppearance() {
        val mode = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        val light = mode != Configuration.UI_MODE_NIGHT_YES
        WindowCompat.getInsetsController(window, window.decorView).apply {
            isAppearanceLightStatusBars = light
            isAppearanceLightNavigationBars = light
        }
    }

    // ------------------------------------------------------------------ install state

    override fun onOpenCodeInstallStateChanged(state: OpenCodeInstallState?) {
        if (destroyed || state == null) return
        applyState(state)
    }

    private fun applyState(state: OpenCodeInstallState) {
        if (pageLoaded) return

        if (state.failed) {
            waitingForInstall = false
            showStatusPane()
            failBootStage(BootStage.ENVIRONMENT)
            val message = state.error.ifEmpty { state.message }
            showBootPanel(
                getString(R.string.opencode_install_failed),
                message,
                log = message,
            )
            statusProgress.isIndeterminate = false
            statusProgress.progress = state.overallProgress()
            statusRetry.visibility = View.VISIBLE
            updateStatusSubtitle(ConnectionState.OFFLINE)
            return
        }

        if (state.done) {
            bootStepper.clearFailure()
            showBootStage(BootStage.SERVER)
            showBootPanel(
                getString(R.string.opencode_starting),
                getString(R.string.opencode_install_done_detail),
            )
            updateStatusSubtitle(ConnectionState.STARTING)
            return
        }

        if (state.running) {
            waitingForInstall = true
            showStatusPane()
            bootStepper.clearFailure()
            showBootStage(BootStage.ENVIRONMENT)
            showBootPanel(
                getString(R.string.opencode_installing),
                listOf(state.message, state.detail).filter { it.isNotEmpty() }.joinToString(" "),
            )
            statusProgress.isIndeterminate = false
            statusProgress.progress = state.overallProgress()
            updateStatusSubtitle(ConnectionState.STARTING)
        }
    }

    /** Show the last known progress, it is useful before the first listener callback arrives. */
    private fun updateProgress() {
        // While an installer is running there is nothing to re-check; once the runtime is complete
        // the poll must fall through so it can start the service again.
        if (pageLoaded || (waitingForInstall && !OpenCodeBootstrap.isRuntimeComplete())) return
        if (OpenCodeSettings.stoppedByUser(this)) {
            // The user pressed Stop in the notification while the activity was still alive.
            handler.removeCallbacks(poll)
            waitingForInstall = false
            if (::chatScreen.isInitialized) chatScreen.hide()
            showStatusPane()
            bootStepper.clearFailure()
            showBootStage(BootStage.SERVER)
            showBootPanel(
                getString(R.string.opencode_notification_stopped),
                getString(R.string.opencode_notification_stopped_text),
            )
            statusProgress.visibility = View.GONE
            statusRetry.visibility = View.VISIBLE
            updateStatusSubtitle(ConnectionState.STOPPED)
            return
        }
        val state = OpenCodeBootstrap.getInstallState()
        applyState(state)
        if (state.failed) return

        if (OpenCodeBootstrap.isRuntimeComplete()) {
            // Installed, but the server is not answering. Ask the service to start it again (it
            // may have been killed while the app was in the background).
            //
            // Clear waitingForInstall first: an installer started by this activity has no
            // callback that starts the service, so without this the poll would wait forever and
            // the boot card would only move after the user pressed Retry.
            waitingForInstall = false
            bootStepper.clearFailure()
            showBootStage(BootStage.SERVER)
            updateStatusSubtitle(ConnectionState.STARTING)
            val now = SystemClock.uptimeMillis()
            if (now - lastServiceStart > 3000) {
                lastServiceStart = now
                probeFailures = 0
                startServerService()
            }
            return
        }

        if (!OpenCodeBootstrap.isInstallRunning()) {
            // No installer is running and the runtime is not complete (eg. the process was killed
            // right after the install started). Start it again instead of waiting forever.
            waitingForInstall = true
            OpenCodeBootstrap.setupIfNeeded(this, null)
        }
    }

    /**
     * The UI could not be loaded: show the reason and let [poll] try again. The service is
     * restarted by that loop when it is no longer reachable, and the chat connects again.
     */
    private fun failUi(title: String, detail: String) {
        if (destroyed) return
        pageLoaded = false
        viewModel.webReady = false
        viewModel.transportDown = false
        waitingForInstall = false
        if (::chatScreen.isInitialized) chatScreen.hide()
        showStatusPane()
        failBootStage(BootStage.UI)
        showBootPanel(title, detail, log = detail)
        updateStatusSubtitle(ConnectionState.OFFLINE)
        handler.removeCallbacks(bootTimeout)
        handler.removeCallbacks(transportWatchdog)
        handler.removeCallbacks(poll)
        loadFailures++
        if (loadFailures > 3) {
            // Stop the automatic loop: the user can retry by hand, otherwise a broken server
            // would reload the page every two seconds forever.
            val retryDetail = "$detail\n" + getString(R.string.opencode_retry_hint)
            statusDetail.text = retryDetail
            statusLog.text = retryDetail
            statusProgress.visibility = View.GONE
            statusRetry.visibility = View.VISIBLE
            return
        }
        handler.postDelayed(poll, 1500)
    }

    /** Start the foreground service that hosts the server, ignoring background restrictions. */
    private fun startServerService() {
        // Never override an explicit Stop from the notification. A real user action (opening the
        // activity, Retry, Restart) clears the flag before asking for a start.
        if (OpenCodeSettings.stoppedByUser(this)) return
        try {
            val intent = Intent(this, OpenCodeService::class.java)
            intent.putExtra(EXTRA_PORT, PORT)
            startForegroundService(intent)
        } catch (e: Exception) {
            // The system may refuse to start a foreground service from the background, the poll
            // retries.
        }
    }

    private fun retryInstall() {
        OpenCodeSettings.setStoppedByUser(this, false)
        bootStepper.clearFailure()
        statusRetry.visibility = View.GONE
        showBootStage(BootStage.ENVIRONMENT)
        showBootPanel(
            getString(R.string.opencode_preparing),
            getString(R.string.opencode_preparing_detail),
        )
        updateStatusSubtitle(ConnectionState.STARTING)
        viewModel.webReady = false
        handler.removeCallbacks(bootTimeout)
        handler.removeCallbacks(transportWatchdog)
        // Retry is also the way back from an explicit Stop, when the runtime is already installed.
        waitingForInstall = !OpenCodeBootstrap.isRuntimeComplete()
        if (waitingForInstall) {
            OpenCodeBootstrap.setupIfNeeded(this, null)
        } else {
            startServerService()
        }
        loadFailures = 0
        probeFailures = 0
        handler.removeCallbacks(poll)
        handler.post(poll)
    }

    /** The supervisor is healthy and the password is verified: open the native chat. */
    private fun loadUi(generation: Int, secret: String) {
        if (pageLoaded) return
        pageLoaded = true
        // These flags still describe "a usable chat is on screen", so the retained-state checks
        // in onCreate/onResume keep working after a rotation.
        viewModel.webReady = true
        viewModel.transportDown = false
        viewModel.routeReported = true
        viewModel.pairedServerGeneration = generation
        gateway.onGenerationChanged(generation)
        waitingForInstall = false
        statusRetry.visibility = View.GONE
        showChatPane()
        bootStepper.clearFailure()
        handler.removeCallbacks(bootTimeout)
        handler.removeCallbacks(poll)
        updateStatusSubtitle(ConnectionState.RUNNING)
        Log.i(TAG, "Opening the native chat client")
        chatScreen.show(
            PORT,
            secret.ifBlank { gateway.password },
            pendingSessionId,
        )
        pendingSessionId = null
        applyPendingSystemActions()
    }

    /**
     * Applies a launcher shortcut or share target that arrived before or after the chat loaded.
     * A share wins over a plain new-session request, because it already carries the prompt.
     */
    private fun applyPendingSystemActions() {
        if (!::chatScreen.isInitialized || !pageLoaded) return
        val shared = pendingShareText
        if (shared != null) {
            pendingShareText = null
            pendingNewSession = false
            chatScreen.shareText(shared)
        } else if (pendingNewSession) {
            pendingNewSession = false
            chatScreen.newSession()
        }
    }

    /**
     * Cross-fade from the boot panel to the native chat. The chat paints its own top bar and the
     * boot card carries its own status, so the activity has no second header above either of them.
     */
    private fun showChatPane() {
        OverlayMotion.swap(statusPanel, chatContainer)
    }

    /** Cross-fade from the chat back to the boot / reconnect panel. */
    private fun showStatusPane() {
        OverlayMotion.swap(chatContainer, statusPanel)
    }

    /**
     * Show one of the native boot/reconnect states.
     *
     * [log] is the expandable technical detail behind the "Xem chi tiết" action; normal boot
     * transitions leave it empty so a stale error is not shown next to a healthy start.
     */
    private fun showBootPanel(title: String, detail: String, log: String? = null) {
        OverlayMotion.reveal(statusPanel)
        statusProgress.visibility = View.VISIBLE
        statusProgress.isIndeterminate = true
        statusTitle.text = title
        statusDetail.text = detail
        statusRetry.visibility = View.GONE
        if (log.isNullOrBlank()) {
            statusLog.text = ""
            statusLog.visibility = View.GONE
            statusDetailsToggle.visibility = View.GONE
            statusCopy.visibility = View.GONE
            statusDetailsToggle.setText(R.string.opencode_boot_details_show)
        } else {
            statusLog.text = log
            statusLog.visibility = View.GONE
            statusDetailsToggle.visibility = View.VISIBLE
            statusCopy.visibility = View.VISIBLE
            statusDetailsToggle.setText(R.string.opencode_boot_details_show)
        }
    }

    override fun onDestroy() {
        destroyed = true
        if (::chatScreen.isInitialized) chatScreen.release()
        if (::filesScreen.isInitialized) filesScreen.release()
        if (::githubScreen.isInitialized) githubScreen.release()
        if (::gitChangesScreen.isInitialized) gitChangesScreen.release()
        if (::editorScreen.isInitialized) editorScreen.release()
        if (::imagePreviewScreen.isInitialized) imagePreviewScreen.release()
        if (::mediaPreviewScreen.isInitialized) mediaPreviewScreen.release()
        if (::terminalScreen.isInitialized) terminalScreen.release()
        probeExecutor.shutdownNow()
        backgroundExecutor.shutdown()
        handler.removeCallbacksAndMessages(null)
        OpenCodeBootstrap.removeInstallListener(this)
        RuntimeStateHolder.removeListener(runtimeStateListener)
        super.onDestroy()
    }

    private enum class ConnectionState {
        RUNNING,
        STARTING,
        RECONNECTING,
        OFFLINE,
        STOPPED,
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()

    companion object {
        private const val TAG = "OpenCodeWebActivity"

        const val PORT = OpenCodeService.DEFAULT_PORT

        /** Extra accepted by [OpenCodeService] to know the port it should serve. */
        const val EXTRA_PORT = "port"

        /**
         * Session that the notification wants to open. The foreground service puts it on the
         * content intent, so tapping the notification continues exactly the chat it reports.
         */
        const val EXTRA_SESSION_ID = "session_id"

        /** Action of the launcher shortcut that starts a fresh conversation. */
        const val ACTION_NEW_SESSION = "com.opencode.android.action.NEW_SESSION"

        /** How long the chat may take to reconnect after a rotation before the boot retries. */
        private const val BOOT_TIMEOUT_MS = 15_000L
    }
}
