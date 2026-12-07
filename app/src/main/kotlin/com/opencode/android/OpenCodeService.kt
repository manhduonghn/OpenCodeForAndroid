package com.opencode.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Foreground service that hosts the OpenCode server natively on Android.
 *
 * The official OpenCode CLI is a glibc binary. [OpenCodeBootstrap] installs the glibc runtime into
 * the app-private toolchain prefix and relocates its compiled-in Termux paths; the binary itself
 * keeps its interpreter and is started through the relocated loader from the APK. The server runs
 * locally and the app talks to it through the native chat UI.
 */
class OpenCodeService : Service() {

    /** The parameters of the last start request, they are passed through the intent. */
    class Params {
        var port: Int = OpenCodeService.DEFAULT_PORT
    }

    private var process: Process? = null
    private val handler = Handler(Looper.getMainLooper())
    private var port: Int = DEFAULT_PORT

    /** True once the bootstrap reports that the toolchain and the binary are installed. */
    @Volatile
    private var bootstrapReady = false

    /** True while the server is being stopped on purpose, its exit is not an error then. */
    @Volatile
    private var stopping = false

    /** Path of the binary the running server was started from. */
    @Volatile
    private var runningBinaryPath: String? = null

    /** The resolved contract of this build. Rebuilt when the runtime self-heals or updates. */
    @Volatile
    private var runtimeContract: RuntimeContract? = null

    /** Consecutive heartbeats where the port answered but `/api/info` did not. */
    @Volatile
    private var healthFailures = 0

    /** Pid of the running server, also when this process inherited it from an older app run. */
    @Volatile
    private var serverPid = -1

    /** True when the server was already running when this service was created. */
    @Volatile
    private var adopted = false

    /** Remembers that we already tried to recover from a busy port, avoids endless retries. */
    @Volatile
    private var recoveredFromBusyPort = false

    private var params = Params()

    /** PARTIAL_WAKE_LOCK that keeps the server alive while the screen is off. */
    private var wakeLock: PowerManager.WakeLock? = null

    /**
     * Wi-Fi lock that keeps the radio awake, like Termux does for `termux-wake-lock`. Without it
     * the Wi-Fi stack can go into power save after a while even when the CPU stays awake.
     */
    private var wifiLock: WifiManager.WifiLock? = null

    /** Whether [networkCallback] is registered, so onDestroy only unregisters a live callback. */
    private var networkCallbackRegistered = false

    /**
     * The resolver configuration follows the default network: Wi-Fi, mobile data and a VPN each
     * report different DNS servers. A network handover while the screen is off used to leave the
     * glibc runtime of the prefix with the dead servers of the previous network, and every host
     * lookup of the running server failed with "fetch failed".
     */
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) = refreshResolvConfInBackground()

        override fun onLost(network: Network) = refreshResolvConfInBackground()

        override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) =
            refreshResolvConfInBackground()

        override fun onLinkPropertiesChanged(network: Network, linkProperties: LinkProperties) =
            refreshResolvConfInBackground()
    }

    private fun refreshResolvConfInBackground() {
        if (sInstance !== this) return
        try {
            WORKER.execute { OpenCodeBootstrap.refreshResolvConf(applicationContext) }
        } catch (e: Exception) {
            Log.w(TAG, "Could not schedule the resolver refresh", e)
        }
    }

    private fun registerNetworkCallback() {
        if (networkCallbackRegistered) return
        try {
            val manager = getSystemService(ConnectivityManager::class.java) ?: return
            manager.registerDefaultNetworkCallback(networkCallback, handler)
            networkCallbackRegistered = true
        } catch (e: Exception) {
            Log.w(TAG, "Could not watch the default network", e)
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
            Log.w(TAG, "Could not stop watching the default network", e)
        }
    }

    /**
     * How often the server was restarted after an unexpected exit, used for the exponential
     * backoff. It is reset when the server ran long enough to count as healthy again.
     */
    @Volatile
    private var restartAttempts = 0

    /** Last status line of the server, shown when no chat session is open. */
    @Volatile
    private var serverStatusText = "Starting the OpenCode server..."

    /** The session the notification is currently about. */
    @Volatile
    private var activeSession: OpenCodeApi.Session? = null

    /** Sessions listed in the expanded notification: the active one first, then the busy ones. */
    @Volatile
    private var notificationSessions: List<OpenCodeApi.Session> = emptyList()

    /** Detects the sessions that left `/api/session/active` between two polls. */
    private val runMonitor = ChatRunMonitor()

    /** Detects questions and permission requests that appeared or disappeared between polls. */
    private val attentionMonitor = ChatAttentionMonitor()

    /**
     * The authoritative active set could not be read last time. The next successful poll only
     * primes [runMonitor], so an outage or a server restart never fabricates completions.
     */
    @Volatile
    private var runMonitorNeedsPrime = true

    /** Consecutive failed session polls; two in a row means the local server stopped answering. */
    private var sessionPollFailures = 0

    /** A lost-connection alert is currently posted, to avoid posting it on every poll. */
    private var connectionAlertPosted = false

    /**
     * Fingerprint of the last notification content. The service polls every few seconds; posting
     * an identical notification each time would wake the system for nothing. The empty string is
     * never a fingerprint, so a server without sessions still clears a stale one.
     */
    @Volatile
    private var sessionSignature = ""

    private var sessionPolling = false

    private val sessionPoll = object : Runnable {
        override fun run() {
            if (!sessionPolling) return
            WORKER.execute { refreshActiveSession() }
            handler.postDelayed(this, SESSION_POLL_INTERVAL_MS)
        }
    }

    private var heartbeatRunning = false

    /**
     * Periodic self-check of the server. The reader thread reports the exit of a spawned server,
     * but an adopted server has no reader, and an exit notification can be missed when Android
     * freezes the app process. This catches both without waiting for the 15 minute watchdog.
     */
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!heartbeatRunning) return
            WORKER.execute {
                reportMovedPorts()
                checkServerAlive()
            }
            handler.postDelayed(this, HEARTBEAT_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        sInstance = this
        createNotificationChannel()
        ChatNotificationCenter.ensureChannel(this)
        // Markers may be left over from the previous app process: report them as soon as the
        // service exists instead of waiting for the first heartbeat.
        WORKER.execute { reportMovedPorts() }
        applyWakeLock()
        startForegroundCompat(buildNotification())
        startSessionPolling()
        startHeartbeat()
        registerNetworkCallback()
        // The watchdog is persisted, but an update of the app or a disabled job can lose it.
        OpenCodeWatchdog.ensureScheduled(this)
        // Make sure the Linux toolchain and OpenCode itself are installed first, then start the
        // server. The callback runs on the UI thread, the installation itself runs in the
        // background thread of the bootstrap.
        bootstrapReady = false
        RuntimeStateHolder.bootstrapStarted()
        OpenCodeBootstrap.setupIfNeeded(this) {
            bootstrapReady = OpenCodeBootstrap.isRuntimeComplete()
            if (!bootstrapReady) {
                Log.e(TAG, "The OpenCode runtime is still incomplete: ${OpenCodeBootstrap.runtimeProblems()}")
                RuntimeStateHolder.bootstrapFailed()
                updateNotification("The installation did not finish, open the app for details.")
                return@setupIfNeeded
            }
            RuntimeStateHolder.runtimeReady()
            startServer()
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null) {
            // Android restarted the service after it killed the app process, so there is no
            // intent to repeat. Returning START_STICKY without starting anything left the port
            // dead until the 15 minute watchdog; resume the server right here instead.
            Log.i(TAG, "The service was restarted without an intent, resuming the server.")
            if (OpenCodeSettings.stoppedByUser(this)) {
                // A Stop that raced with the process death must win.
                RuntimeStateHolder.stopRequested()
                stopSelf()
                return START_NOT_STICKY
            }
            OpenCodeWatchdog.ensureScheduled(this)
            RuntimeStateHolder.startRequested()
            // onCreate may still be installing the runtime; its callback starts the server then.
            if (bootstrapReady) startServer()
            return START_STICKY
        }

        val action = intent.getStringExtra("action")
        if (action == ACTION_STOP) {
            // Remember the explicit stop: otherwise the watchdog would start the server again a
            // few minutes later and the Stop action would look broken.
            OpenCodeSettings.setStoppedByUser(this, true)
            OpenCodeWatchdog.cancel(this)
            RuntimeStateHolder.stopRequested()
            // stopServer() kills the child first and calls stopSelf() when it is gone, so the
            // server cannot survive as an orphan of a service that was destroyed immediately.
            stopServer()
            return START_NOT_STICKY
        }

        // Any real start (app, notification, watchdog, boot) overrides an earlier Stop.
        OpenCodeSettings.setStoppedByUser(this, false)
        OpenCodeWatchdog.ensureScheduled(this)
        RuntimeStateHolder.startRequested()

        if (action == ACTION_RESTART) {
            restartAttempts = 0
            restartServer()
            return START_STICKY
        }

        port = intent.getIntExtra(EXTRA_PORT, params.port)
        params.port = port
        // Never start before the bootstrap finished, otherwise the missing glibc loader or the
        // missing binary would stop the service while the installation is still running. The
        // callback of setupIfNeeded starts the server as soon as the runtime is complete.
        if (bootstrapReady) startServer()
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        stopSessionPolling()
        stopHeartbeat()
        unregisterNetworkCallback()
        handler.removeCallbacksAndMessages(null)
        stopServer()
        releaseWakeLock()
        ChatNotificationCenter.dismissConnectionLost(this)
        getSystemService(NotificationManager::class.java)?.cancel(PHANTOM_NOTIFICATION_ID)
        super.onDestroy()
        sInstance = null
    }

    override fun onTaskRemoved(intent: Intent?) {
        super.onTaskRemoved(intent)
        // Swiping the app away only removes the task, not the server: the foreground service must
        // keep running so a running chat is not interrupted. The old code called stopSelf() here,
        // which also killed the server and was the main reason a swipe ended the session.
        Log.i(TAG, "The task was removed from the recents list, keeping the server alive.")
        OpenCodeWatchdog.ensureScheduled(this)
        postNotification()
    }

    /* ------------------------------------------------------------------ server lifecycle */

    /** Start the OpenCode server, it is a no-op when a server is already running. */
    fun startServer() {
        WORKER.execute {
            reportMovedPorts()
            startServerBlocking()
        }
    }

    /**
     * Install the global instruction that keeps answers and reasoning in the user's language.
     *
     * The file is global because sessions can open any folder, and the block is managed so the
     * app never discards instructions the user added to the same file. A running server reloads it
     * through its file watcher; a server that is about to start reads it as part of its context.
     */
    private fun ensureLanguageInstructions() {
        try {
            if (LanguageInstructions.ensure()) {
                Log.i(TAG, "Updated the global language instructions.")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not write the global language instructions", e)
        }
    }

    /** The actual start procedure, it runs on [WORKER] and never on the main thread. */
    private fun startServerBlocking() {
        synchronized(SERVER_LOCK) {
            if (sInstance !== this) {
                Log.i(TAG, "Ignoring a start request of a destroyed service instance.")
                return
            }
            // The bootstrap finishes on its own thread and then calls startServer(). If the user
            // stopped the runtime while the installation was still running, that callback must not
            // resurrect the server: STOPPED is the last word until an explicit start.
            if (OpenCodeSettings.stoppedByUser(this) || RuntimeStateHolder.state.phase == RuntimePhase.STOPPED) {
                Log.i(TAG, "Ignoring a start request: the runtime was stopped by the user.")
                return
            }
            ensureLanguageInstructions()
            restartIfNewBinary()
            if (adopted && isPortOpen(port)) {
                // The adopted process already has an identity in this app process. Re-marking it
                // would mint a generation without a new server, so only do it if the current
                // state is not already tracking this process.
                val phase = RuntimeStateHolder.state.phase
                if (phase == RuntimePhase.STARTING || phase == RuntimePhase.HEALTHY ||
                    phase == RuntimePhase.DEGRADED
                ) {
                    Log.i(TAG, "The adopted OpenCode server is still running.")
                    return
                }
                markServerRunning()
                return
            }
            process?.let { running ->
                if (running.isAlive) {
                    Log.i(TAG, "The OpenCode server is already running.")
                    return
                }
                // The reader thread has not noticed the exit yet, do not reuse the dead handle.
                process = null
            }

            val loader = OpenCodeBootstrap.findGlibcLoader()
            val binary = resolveBinary()
            if (loader == null || binary == null) {
                Log.w(TAG, "The OpenCode server cannot be started: glibc runtime or binary is missing.")
                stopSelf()
                return
            }

            // One environment contract for this build. Publish the manifest before any adopt/spawn
            // decision, but do NOT overwrite the server stamp: that file records the contract the
            // running orphan was spawned with, and is exactly what the adoption check reads.
            val contract = buildContract()
            writeRuntimeContract(contract, stampServer = false)

            // A server started by an earlier app process can still own the port: Android does not
            // kill the children of a dead app process. Reuse it when it runs the current binary,
            // stop it when it is an older version, so 'serve' never fails with EADDRINUSE.
            //
            // An update of the runtime also forces a fresh server: the running one mapped the
            // glibc of the old installation, which cannot resolve a single host name (see
            // ensureGlibcRelocated), and adopting it would keep the broken resolver alive.
            val glibcRewritten = OpenCodeBootstrap.ensureGlibcRelocated()
            val inherited = findServerPid(binary)
            val adoptable = inherited > 0 && isPortOpen(port)
            // The environment of a server is fixed when it is spawned, so an orphan that was
            // started by an older app build keeps that build's terminal helper (or none at all).
            // Replace it when it does not run with the helper this build exports.
            val envCurrent = adoptable && serverEnvironmentCurrent(inherited)
            if (adoptable) {
                if (!glibcRewritten && envCurrent && acceptsCurrentPassword()) {
                    Log.i(TAG, "Reusing the OpenCode server that is already listening (pid $inherited).")
                    serverPid = inherited
                    adopted = true
                    recoveredFromBusyPort = false
                    runningBinaryPath = binary.absolutePath
                    writePidFile(inherited)
                    markServerRunning()
                    return
                }
                // A server of an earlier installation was started with another password, or it
                // still runs with the glibc of the previous installation (no DNS), or it does not
                // know the terminal helper of this build. Replace it with a fresh server.
                val reason = when {
                    glibcRewritten -> " (glibc was just relocated)"
                    !envCurrent -> " (the environment changed, eg. a new terminal helper)"
                    else -> " (another password)"
                }
                Log.w(TAG, "The inherited server is outdated$reason, restarting it.")
                killIfOurServer(inherited)
                waitForPortFree(4000)
                clearPidFile()
            }

            adopted = false
            stopping = false

            if (isPortOpen(port)) {
                Log.w(TAG, "The port $port is used by a process that is not ours.")
            }

            startProcess(binary)
        }
    }

    /** Spawn the server, the caller holds [SERVER_LOCK]. */
    private fun startProcess(binary: File) {
        // Android's java.lang.Process has no pid(), so /system/bin/sh records its own pid and
        // then exec()s the server: the pid stays valid for the server and survives app restarts
        // through the pid file. exec keeps a single process, no extra shell is left behind.
        //
        // Always run the downloaded glibc binary through the glibc loader of this prefix with the
        // path-map preload. This keeps /proc/self/exe and exec routing correct (opencode re-execs
        // itself for "serve") without requiring PT_INTERP to be patched inside the binary, so an
        // update or downgrade works as soon as the installed symlink points at the new build.
        // The command and the environment come from the same contract that produced the shell
        // script and the adoption hash; there is no second list of paths to keep in sync.
        val contract = runtimeContract ?: buildContract()
        val command = contract.launchCommand(PID_FILE)
        clearPidFile()
        // The glibc runtime of the prefix resolves names itself and cannot use the resolver of
        // Android: without resolv.conf every host lookup of the server fails with
        // "getaddrinfo", and the UI shows no models and no answers.
        OpenCodeBootstrap.refreshResolvConf(this)

        val builder = ProcessBuilder("/system/bin/sh", "-c", command)
        // The CLI takes its default location from getcwd(). Start in HOME, never in the last
        // checkout: the server's default location backs the home page and any request that omits
        // one, and pinning it here is what keeps a fresh chat from silently landing in the last
        // GitHub clone. A session still carries its own `location.directory` for the shell and
        // file tools, so opening a folder in Files continues to work in that folder.
        builder.directory(File(RuntimePaths.HOME))
        builder.redirectErrorStream(true)
        val service = this
        val gitHubToken = System.getenv("GH_TOKEN")?.takeIf { it.isNotEmpty() }
            ?: OpenCodeGitHub.storedToken()
        builder.environment().apply {
            clear()
            // One renderer for the shell that launches the server. It adds the bionic shim
            // only for this first process; the shim strips it before ld-linux starts the
            // glibc server, so there is no second list of launcher variables here.
            contract.serverProcessEnvironment(
                OpenCodeBootstrap.getServerPassword(service),
                gitHubToken,
            ).forEach { (key, value) -> put(key, value) }
        }
        // The PTY daemon creates its socket below this directory and dies with EACCES when it is
        // missing, because its default `/tmp` does not exist on Android.
        File(OpenCodeBootstrap.PTY_SOCKET_DIR).apply {
            if (!isDirectory && !mkdirs()) {
                Log.w(TAG, "Could not create the terminal socket directory $this")
            }
        }

        val started = try {
            builder.start()
        } catch (e: Exception) {
            Log.e(TAG, "Could not start the OpenCode server process", e)
            stopSelf()
            return
        }
        process = started
        val startedPid = waitForPidFile(2000)
        serverPid = startedPid
        adopted = false
        recoveredFromBusyPort = false
        runningBinaryPath = binary.absolutePath
        // This process was spawned with `contract`; record it so a future app process can decide
        // whether the orphan it finds still has the environment of this build.
        writeRuntimeContract(contract, stampServer = true)
        Log.i(TAG, "The OpenCode server process was started: $port (pid $startedPid)")
        markServerRunning()

        Thread({ watchServer(started, startedPid) }, "opencode-service-reader").apply {
            isDaemon = true
            start()
        }
    }

    /**
     * Resolve the one runtime contract of this build. The sandbox adapter lives in
     * [OpenCodeBootstrap.runtimeInputs] so the server and the generated shell script consume the
     * same resolved values; [RuntimeEnv] turns them into the process environment, the script and
     * the hash.
     */
    private fun buildContract(): RuntimeContract {
        val contract = RuntimeEnv.build(
            OpenCodeBootstrap.runtimeInputs(
                port = port,
                context = this,
                apkStamp = apkStamp(),
                packagesStamp = fileStamp(
                    "${OpenCodeBootstrap.PREFIX}/bin/opencode",
                    OpenCodeBootstrap.ENV_SCRIPT_PATH,
                    OpenCodeBootstrap.RESOLV_CONF_PATH,
                ),
                nativeStamp = fileStamp(
                    OpenCodeBootstrap.CA_BUNDLE_PATH,
                    OpenCodeBootstrap.PATHMAP_PATH,
                    OpenCodeBootstrap.OPENSSL_CONF_PATH,
                ),
            ),
        )
        runtimeContract = contract
        return contract
    }

    private fun apkStamp(): String = try {
        val info = packageManager.getPackageInfo(packageName, 0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.longVersionCode.toString()
        } else {
            @Suppress("DEPRECATION") info.versionCode.toString()
        }
    } catch (e: Exception) {
        ""
    }

    private fun fileStamp(vararg paths: String): String = paths.joinToString(",") { path ->
        val file = File(path)
        if (file.exists()) "${file.absolutePath}:${file.length()}:${file.lastModified()}" else "$path:-"
    }

    /**
     * Readiness of the contract: a socket is not enough, the server must answer `/api/info` with
     * the credential the WebView will use. This is the single health primitive for adoption, the
     * heartbeat and the Activity.
     */
    private fun serverHealthy(
        secret: String = OpenCodeBootstrap.getServerPassword(this),
        timeoutMs: Int = 2000,
    ): Boolean {
        if (!isPortOpen(port)) return false
        return LoopbackHttp.healthy(port, secret, timeoutMs)
    }

    /**
     * After a spawn/adopt, keep probing `/api/info` until this server generation is healthy.
     *
     * Cold starts on phones can take longer than a fixed 15 s window (DB bootstrap, slow I/O),
     * so timing out once must not leave the runtime stuck in DEGRADED until the next heartbeat.
     */
    private fun confirmHealthy() {
        // Bind the probe to the identity that was just spawned. A restart mints a new generation
        // immediately, so a probe of the previous process can never make the new one HEALTHY.
        val generation = RuntimeStateHolder.state.generation
        Thread({
            fun stale(): Boolean {
                val state = RuntimeStateHolder.state
                return sInstance !== this@OpenCodeService || stopping ||
                    state.generation != generation || state.phase == RuntimePhase.STOPPED
            }

            var degradedReported = false
            var attempt = 0
            while (!stale()) {
                if (serverHealthy()) {
                    handler.post { if (!stale()) RuntimeStateHolder.healthOk() }
                    return@Thread
                }
                attempt++
                // After the initial grace period, expose DEGRADED once but keep probing: the
                // heartbeat may be far away, and the UI should recover as soon as /api/info answers.
                if (!degradedReported && attempt >= 30) {
                    degradedReported = true
                    handler.post { if (!stale()) RuntimeStateHolder.healthLost() }
                }
                val delayMs = if (attempt < 30) 500L else 1000L
                try {
                    Thread.sleep(delayMs)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@Thread
                }
            }
        }, "opencode-health").apply { isDaemon = true }.start()
    }

    /**
     * Adoption decision. A server keeps the environment of its spawn, so an orphan of an older
     * build has to be replaced. The stamp written at spawn is the hash of the whole contract,
     * which removes the old hand-maintained list of expected `KEY=value` entries.
     */
    private fun serverEnvironmentCurrent(@Suppress("UNUSED_PARAMETER") pid: Int): Boolean {
        val contract = runtimeContract ?: return false
        val recorded = RuntimeContract.readHash(File(SERVER_CONTRACT_FILE))
        return recorded == contract.contractHash()
    }

    /**
     * Write the persistent manifest. [stampServer] also records the contract hash of the process
     * that owns the port; only a spawn may do that. Writing the stamp before the adoption check
     * made [serverEnvironmentCurrent] compare the current contract with itself, so an orphan of an
     * older build was always considered current.
     */
    private fun writeRuntimeContract(contract: RuntimeContract, stampServer: Boolean) {
        try {
            File(CONTRACT_FILE).apply {
                parentFile?.mkdirs()
                writeText(contract.toJson() + "\n")
            }
        } catch (e: Exception) {
            Log.w(TAG, "Could not record the runtime contract", e)
        }
        if (stampServer) {
            RuntimeContract.writeHash(File(SERVER_CONTRACT_FILE), contract.contractHash())
        }
    }

    /** Clear the explanation of an earlier phantom kill and publish the new server state. */
    private fun markServerRunning() {
        // A new server identity: the WebView drops the cookie/token of the previous generation.
        // An adopted orphan is a new identity for this process too; a spawn that follows an
        // explicit restart keeps the generation minted by RESTART_REQUESTED.
        if (adopted) RuntimeStateHolder.serverAdopted() else RuntimeStateHolder.serverSpawned()
        getSystemService(NotificationManager::class.java)?.cancel(PHANTOM_NOTIFICATION_ID)
        // Register the server in the state file that the TUI and the CLI of OpenCode discover.
        // Without it `opencode` starts a second server of its own, which then fights for the
        // port that this service already owns.
        writeServiceRegistration()
        updateNotification(getString(R.string.opencode_notification_title))
        // Show the sessions of the server that just (re)started without waiting for the next
        // four-second poll, so the notification never points at a session of the old server.
        // The active set of the old process is meaningless now: prime the run monitor instead of
        // reporting every session that was running as finished.
        runMonitorNeedsPrime = true
        runMonitor.reset()
        refreshNotificationSessionsSoon()
        confirmHealthy()
    }

    /**
     * Run the session poll now instead of waiting for the remaining interval. Called after a
     * server start, when the previous list belongs to a server that no longer exists.
     */
    private fun refreshNotificationSessionsSoon() {
        if (!sessionPolling) return
        handler.removeCallbacks(sessionPoll)
        handler.post(sessionPoll)
    }

    /**
     * Drain the output of the server (a full pipe would block it) and react to its exit.
     */
    private fun watchServer(started: Process, startedPid: Int) {
        val startedAt = SystemClock.uptimeMillis()
        var portBusy = false
        try {
            BufferedReader(InputStreamReader(started.inputStream)).use { reader ->
                while (true) {
                    val line = reader.readLine() ?: break
                    Log.i(TAG, "opencode: $line")
                    if (line.contains("Is port") && line.contains("in use")) portBusy = true
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "The OpenCode server reader stopped", e)
        }

        var exitCode = -1
        try {
            exitCode = started.waitFor()
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        val ranFor = SystemClock.uptimeMillis() - startedAt
        val current = process === started
        if (current) {
            process = null
            serverPid = -1
            adopted = false
            clearPidFile(startedPid)
            clearServiceRegistration(startedPid)
        }
        Log.w(TAG, "The OpenCode server exited with $exitCode after ${ranFor}ms")

        val intentional = stopping || !current
        if (intentional) return

        // A server that stayed up long enough is healthy again: its next death starts a fresh
        // backoff instead of continuing the delay of an earlier crash loop.
        if (ranFor >= HEALTHY_UPTIME_MS) restartAttempts = 0

        // `opencode service stop` sends SIGTERM to the registered server. That is an explicit
        // request of the user, exactly like the Stop action of the notification: the watchdog
        // must not start the server again a few minutes later.
        if (exitCode == 143) {
            Log.i(TAG, "The OpenCode server was stopped by 'opencode service stop'.")
            handleUserStop()
            return
        }
        // Android's phantom process killer (and the low memory killer) sends SIGKILL, which the
        // JVM reports as 9 or 137. A foreground service and a wake lock cannot prevent that, so
        // explain it instead of showing a generic crash and retry with a backoff.
        if (exitCode == 9 || exitCode == 137) {
            Log.w(TAG, "The OpenCode server was killed by Android (exit $exitCode).")
            handlePhantomKill()
            return
        }
        // Another instance can win the race for the port. The winner is usually our own server
        // from a previous app process, so adopt it instead of staying dead.
        if (portBusy && !recoveredFromBusyPort) {
            recoveredFromBusyPort = true
            Log.i(TAG, "The port was busy, retrying with the server that holds it.")
            handler.postDelayed({
                // The service may have been destroyed in the meantime.
                if (sInstance === this) startServer()
            }, 1500)
            return
        }
        // Every other exit (a crash, a missing library, an OOM kill of the whole cgroup) used to
        // leave the port dead until the 15 minute watchdog ran. Restart it with the same backoff.
        Log.w(TAG, "The OpenCode server stopped unexpectedly (exit $exitCode), restarting it.")
        updateNotification("The OpenCode server stopped (exit $exitCode), restarting it...")
        restartAfterExit()
    }

    /**
     * Explain a SIGKILL of the server and start it again with an exponential backoff. The delay
     * avoids a tight loop when the phantom process killer is still deciding to kill every new
     * child of the app.
     */
    private fun handlePhantomKill() {
        val explanation = getString(R.string.opencode_notification_phantom_text)
        updateNotification(explanation)
        postPhantomKillNotification()
        restartAfterExit()
    }

    /**
     * Start the server again after it died on its own, with an exponential backoff. The delay
     * avoids a tight loop when the phantom process killer is still deciding to kill every new
     * child of the app, or when a broken installation makes the binary exit right after start.
     */
    private fun restartAfterExit() {
        if (sInstance !== this || stopping) return
        val attempt = restartAttempts.coerceAtMost(6)
        val delay = (5_000L shl attempt).coerceAtMost(5 * 60_000L)
        restartAttempts++
        Log.i(TAG, "Restarting the server in ${delay}ms (attempt $restartAttempts).")
        handler.postDelayed({
            if (sInstance !== this || stopping) return@postDelayed
            if (process?.isAlive == true) return@postDelayed
            startServer()
        }, delay)
    }

    /**
     * Report the low ports that the preload library moved, see [MovedPorts]. Runs on [WORKER];
     * a notification problem must never prevent the heartbeat from checking the server.
     */
    private fun reportMovedPorts() {
        try {
            MovedPortNotifier.report(this)
        } catch (e: Exception) {
            Log.w(TAG, "Could not report the moved ports", e)
        }
    }

    /**
     * Runs on [WORKER]. A socket is not readiness: the heartbeat asks `/api/info` with the current
     * credential. A process that still listens but cannot answer is DEGRADED, and is replaced after
     * two consecutive failures. This is the same health primitive adoption and the WebView use.
     */
    private fun checkServerAlive() {
        if (sInstance !== this || stopping || !bootstrapReady) return
        if (OpenCodeSettings.stoppedByUser(this)) return
        if (serverHealthy()) {
            healthFailures = 0
            RuntimeStateHolder.healthOk()
            return
        }
        healthFailures++
        RuntimeStateHolder.healthLost()
        if (process?.isAlive == true || isPortOpen(port)) {
            if (healthFailures < 2) return
            Log.w(TAG, "The heartbeat found an unresponsive server on port $port, restarting it.")
        } else {
            Log.w(TAG, "The heartbeat found no server on port $port, starting it again.")
        }
        restartBlocking()
    }

    /**
     * Handle a stop that was requested outside the app (`opencode service stop`). It is treated
     * like the Stop action: remember the explicit stop, cancel the watchdog and remove the
     * foreground service so its notification does not claim a dead server is running.
     */
    private fun handleUserStop() {
        OpenCodeSettings.setStoppedByUser(this, true)
        OpenCodeWatchdog.cancel(this)
        RuntimeStateHolder.stopRequested()
        updateNotification("The OpenCode server was stopped.")
        handler.post {
            if (sInstance === this) stopSelf()
        }
    }

    /**
     * A separate, dismissible notification with the phantom process killer commands. The ongoing
     * notification cannot be dismissed, so the instructions would otherwise stay forever.
     */
    private fun postPhantomKillNotification() {
        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, OpenCodeWebActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val restartIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, OpenCodeService::class.java)
                .putExtra("action", ACTION_RESTART),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val text = getString(R.string.opencode_notification_phantom_big)
        val notification = Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(getString(R.string.opencode_notification_phantom_title))
            .setContentText(getString(R.string.opencode_notification_phantom_text))
            .setStyle(Notification.BigTextStyle().bigText(text))
            .setContentIntent(openIntent)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(true)
            .addAction(
                R.drawable.ic_refresh,
                getString(R.string.opencode_notification_action_restart),
                restartIntent,
            )
            .build()
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(PHANTOM_NOTIFICATION_ID, notification)
        } catch (e: Exception) {
            Log.w(TAG, "Could not post the phantom killer notification", e)
        }
    }

    /** Kill the OpenCode server process, the next start command starts it again. */
    fun stopServer() {
        WORKER.execute {
            synchronized(SERVER_LOCK) {
                restartAttempts = 0
                if (process == null && !adopted) {
                    clearServiceRegistration(serverPid)
                    clearPidFile()
                    stopSelf()
                    return@synchronized
                }
                stopping = true
                val stoppedPid = serverPid
                val running = process
                if (running != null) {
                    terminate(running)
                    process = null
                } else if (serverPid > 0) {
                    killIfOurServer(serverPid)
                }
                serverPid = -1
                adopted = false
                clearPidFile()
                clearServiceRegistration(stoppedPid)
                waitForPortFree(3000)
                stopSelf()
            }
        }
    }

    /** Restart the server in place, for example after the GitHub token changed. */
    fun restartServer() {
        WORKER.execute { restartBlocking() }
    }

    /**
     * The one restart sequence: publish the new identity, kill the old process and spawn the
     * replacement. The heartbeat, the restart action and the GitHub token change all use it; a
     * restart that skipped [stopExisting] would see the still living old process in
     * [startServerBlocking] and silently return without replacing anything.
     */
    private fun restartBlocking() {
        synchronized(SERVER_LOCK) {
            if (sInstance !== this) return@synchronized
            restartAttempts = 0
            // The replacement gets its own two-strike budget instead of inheriting the failures
            // that triggered this restart.
            healthFailures = 0
            // Publish RESTARTING immediately so the WebView hides before the port dies.
            RuntimeStateHolder.restartRequested()
            stopExisting()
            if (bootstrapReady) startServerBlocking()
        }
    }

    /** Stop the server without stopping the service, the caller holds [SERVER_LOCK]. */
    private fun stopExisting() {
        if (process == null && !adopted) return
        stopping = true
        val stoppedPid = serverPid
        process?.let {
            terminate(it)
            process = null
        }
        if (adopted && serverPid > 0) killIfOurServer(serverPid)
        serverPid = -1
        adopted = false
        clearPidFile()
        clearServiceRegistration(stoppedPid)
        waitForPortFree(4000)
        stopping = false
    }

    /* ------------------------------------------------------------------ stale process handling
     *
     * The OpenCode server is a child of the app process. Android does not always kill it when the
     * app process dies, so a later launch can find the port occupied by its own server from an
     * earlier run. Adoption is preferred over starting a second server: the orphan keeps the
     * WebView working and no state (sessions) is lost.
     */

    /**
     * Check with the Basic credentials of this app that the server that already holds the port
     * belongs to us. Retries once, a freshly started server may need a moment before it answers.
     */
    private fun acceptsCurrentPassword(): Boolean {
        val password = OpenCodeBootstrap.getServerPassword(this)
        for (attempt in 0 until 3) {
            when (LoopbackHttp.get(port, RuntimeContract.HEALTH_PATH, password, timeoutMs = 2500).code) {
                HttpURLConnection.HTTP_OK -> return true
                HttpURLConnection.HTTP_UNAUTHORIZED,
                HttpURLConnection.HTTP_FORBIDDEN,
                -> return false
            }
            try {
                Thread.sleep(400)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return false
    }

    private fun waitForPortFree(timeoutMs: Long) {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (isPortOpen(port) && SystemClock.uptimeMillis() < deadline) {
            try {
                Thread.sleep(100)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
    }

    /**
     * The pid of a server that runs the given binary and can be reused, or -1. A server of an
     * older binary is stopped, because it would serve an outdated runtime.
     */
    private fun findServerPid(binary: File): Int {
        val pid = readPidFile()
        if (isOurServer(pid, binary)) return pid
        if (pid > 0 && isOurCmdline(readCmdline(pid))) {
            Log.i(TAG, "Stopping the stale OpenCode server $pid (another binary).")
            killPid(pid)
            waitForPortFree(4000)
            clearPidFile()
        }

        // Older app versions did not write the pid file, fall back to a /proc scan.
        val entries = File("/proc").listFiles() ?: return -1
        for (entry in entries) {
            if (!entry.name.matches(Regex("[0-9]+"))) continue
            val candidate = entry.name.toInt()
            if (candidate == android.os.Process.myPid()) continue
            val cmdline = readCmdline(candidate)
            if (!isOurCmdline(cmdline)) continue
            if (isOurServer(candidate, binary)) return candidate
            Log.i(TAG, "Stopping the stale OpenCode server $candidate (another binary).")
            killPid(candidate)
            waitForPortFree(4000)
            clearPidFile()
        }
        return -1
    }

    /**
     * Stop the running server when the installed binary is not the one it was started from, so a
     * freshly downloaded update is picked up without killing the app.
     */
    private fun restartIfNewBinary() {
        if (process == null && !adopted) return
        val binary = resolveBinary() ?: return
        if (binary.absolutePath == runningBinaryPath) return
        Log.i(TAG, "The OpenCode binary changed, restarting the server.")
        // Same state transition as every other restart; the spawn below keeps the generation.
        RuntimeStateHolder.restartRequested()
        stopExisting()
    }

    private fun resolveBinary(): File? = OpenCodeBootstrap.installedBinary()

    /* ------------------------------------------------------------------ notification */

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            NOTIFICATION_CHANNEL_ID,
            getString(R.string.opencode_server_channel),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "The OpenCode server that runs natively on Android."
            setShowBadge(false)
        }
        getSystemService(NotificationManager::class.java)?.createNotificationChannel(channel)
    }

    /**
     * The notification identifies the chat session that is open in the WebView, not only the
     * server URL. [OpenCodeSessionTracker] is fed by the injected route watcher, and the service
     * polls `/api/session` for the title, the project directory and the working state. When the
     * WebView is gone the running or the last session is used, so the notification describes the
     * turn that works in the background and its content intent reopens exactly that chat.
     */
    private fun buildNotification(): Notification {
        val session = activeSession
        // Tapping the notification continues the chat it reports. The activity is `singleTop`
        // and reads the extra in `onNewIntent`, so an existing WebView is reused instead of
        // stacking a second page that would pair with the server a second time.
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, OpenCodeWebActivity::class.java).apply {
                if (session != null) {
                    putExtra(OpenCodeWebActivity.EXTRA_SESSION_ID, session.id)
                }
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OpenCodeService::class.java).putExtra("action", ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val restartIntent = PendingIntent.getService(
            this,
            2,
            Intent(this, OpenCodeService::class.java).putExtra("action", ACTION_RESTART),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        val title: String
        val text: String
        if (session != null) {
            title = session.title
            val directory = session.directory.ifEmpty { OpenCodeBootstrap.HOME }
            text = "$directory · ${sessionState(session)}"
        } else {
            title = getString(R.string.opencode_notification_title)
            text = serverStatusText
        }

        // The collapsed notification shows the session of the UI; the expanded one lists the
        // sessions that are working too, so a background turn is visible without opening the app.
        val sessions = notificationSessions
        val running = sessions.count { it.running }
        val style = Notification.InboxStyle()
            .setBigContentTitle(getString(R.string.opencode_notification_title))
        if (sessions.isEmpty()) {
            style.addLine(text)
        } else {
            for (item in sessions) {
                style.addLine(
                    getString(
                        R.string.opencode_notification_session_line,
                        item.title,
                        sessionState(item),
                    ),
                )
            }
            if (running > 1) {
                style.setSummaryText(
                    getString(R.string.opencode_notification_running_count, running),
                )
            }
        }

        return Notification.Builder(this, NOTIFICATION_CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_service_notification)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(style)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .addAction(
                R.drawable.ic_service_notification,
                getString(R.string.opencode_notification_action_open),
                openIntent,
            )
            .addAction(
                R.drawable.ic_refresh,
                getString(R.string.opencode_notification_action_restart),
                restartIntent,
            )
            .addAction(
                R.drawable.ic_close,
                getString(R.string.opencode_notification_action_stop),
                stopIntent,
            )
            .build()
    }

    /**
     * State of a session for the notification: `đang chạy · 3 phút` while the agent works,
     * `nhàn rỗi · 5 phút trước` when it does not, with a failed outcome appended.
     */
    private fun sessionState(session: OpenCodeApi.Session): String {
        val state = if (session.running) {
            val elapsed = OpenCodeApi.elapsed(session.busy)
            if (elapsed.isEmpty()) {
                getString(R.string.opencode_notification_running)
            } else {
                getString(R.string.opencode_notification_running_for, elapsed)
            }
        } else {
            val age = OpenCodeApi.relativeAge(session.updated)
            if (age.isEmpty()) {
                getString(R.string.opencode_notification_idle)
            } else {
                getString(R.string.opencode_notification_idle_ago, age)
            }
        }
        // 'succeeded' is the normal result, anything else that the server recorded is shown.
        if (!session.running && session.outcome.isNotEmpty() && session.outcome != OUTCOME_SUCCEEDED) {
            return getString(R.string.opencode_notification_failed, state)
        }
        return state
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && hasSpecialUsePermission()) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    /** @return true when the FOREGROUND_SERVICE_SPECIAL_USE permission was granted. */
    private fun hasSpecialUsePermission(): Boolean =
        checkSelfPermission("android.permission.FOREGROUND_SERVICE_SPECIAL_USE") == PackageManager.PERMISSION_GRANTED

    private fun updateNotification(text: String) {
        serverStatusText = text
        postNotification()
    }

    private fun postNotification() {
        try {
            getSystemService(NotificationManager::class.java)
                ?.notify(NOTIFICATION_ID, buildNotification())
        } catch (e: Exception) {
            Log.w(TAG, "Could not update the notification", e)
        }
    }

    /* ------------------------------------------------------------------ wake lock and session */

    /** The wake lock follows the user preference and is released when the service stops. */
    private fun applyWakeLock() {
        if (OpenCodeSettings.wakeLockEnabled(this)) {
            acquireWakeLock()
            acquireWifiLock()
        } else {
            releaseWakeLock()
        }
    }

    private fun acquireWakeLock() {
        try {
            val held = wakeLock
            if (held != null && held.isHeld) return
            val manager = getSystemService(PowerManager::class.java) ?: return
            wakeLock = manager
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "opencode:foreground")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
            Log.i(TAG, "Partial wake lock acquired")
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire the wake lock", e)
            wakeLock = null
        }
    }

    /**
     * Keep the Wi-Fi radio out of power save while the server runs. The CPU wake lock alone does
     * not do that, so a long answer could stall when the screen turns off.
     *
     * `WIFI_MODE_FULL_LOW_LATENCY` would look like the modern replacement, but the Wi-Fi stack
     * only honours it while the app is in the foreground **and the screen is on**; with the screen
     * locked it does nothing, which is exactly the situation this lock exists for. The high
     * performance mode stays effective when the screen is off (Termux uses it for the same
     * reason), so it is kept even though API 34 deprecated it.
     */
    @Suppress("DEPRECATION")
    private fun acquireWifiLock() {
        try {
            val held = wifiLock
            if (held != null && held.isHeld) return
            val manager = getSystemService(WifiManager::class.java) ?: return
            wifiLock = manager
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "opencode:foreground:wifi")
                .apply {
                    setReferenceCounted(false)
                    acquire()
                }
            Log.i(TAG, "High performance Wi-Fi lock acquired")
        } catch (e: Exception) {
            Log.w(TAG, "Could not acquire the Wi-Fi lock", e)
            wifiLock = null
        }
    }

    private fun releaseWakeLock() {
        try {
            wakeLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Could not release the wake lock", e)
        }
        wakeLock = null
        try {
            wifiLock?.takeIf { it.isHeld }?.release()
        } catch (e: Exception) {
            Log.w(TAG, "Could not release the Wi-Fi lock", e)
        }
        wifiLock = null
    }

    private fun startSessionPolling() {
        if (sessionPolling) return
        sessionPolling = true
        handler.removeCallbacks(sessionPoll)
        handler.post(sessionPoll)
    }

    private fun stopSessionPolling() {
        sessionPolling = false
        handler.removeCallbacks(sessionPoll)
    }

    private fun startHeartbeat() {
        if (heartbeatRunning) return
        heartbeatRunning = true
        handler.removeCallbacks(heartbeat)
        // The first check is delayed: the bootstrap or a start command is already starting the
        // server, and the heartbeat must not race it at service creation time.
        handler.postDelayed(heartbeat, HEARTBEAT_INTERVAL_MS)
    }

    private fun stopHeartbeat() {
        heartbeatRunning = false
        handler.removeCallbacks(heartbeat)
    }

    /**
     * Resolve the sessions of the notification and the runs that just finished. Runs on [WORKER].
     *
     * `/api/session/active` is the authority for "a run is in flight": the session list alone has
     * no reliable idle watermark. The monitor is fed that authoritative set, and the last message
     * of a session that left it decides whether the turn succeeded, hit a provider limit, lost its
     * connection or failed. This is what makes the notification describe the native chat instead of
     * guessing from timestamps or the old WebView route.
     */
    private fun refreshActiveSession() {
        if (sInstance !== this || stopping || !bootstrapReady) return
        val currentPort = port
        val secret = OpenCodeBootstrap.getServerPassword(this)
        val sessions = OpenCodeApi.sessionList(currentPort, secret, 3500)
        if (sessions == null) {
            onSessionPollFailed()
            return
        }
        val activeIds = OpenCodeApi.activeSessionIds(currentPort, secret, 3500)
        if (activeIds == null) {
            onSessionPollFailed()
            return
        }
        onSessionPollSucceeded()

        // Merge the authoritative running flag into the list before it reaches the notification.
        val known = sessions.map { it.copy(active = it.id in activeIds) }
        // The chat reports the open session. When it is gone (the activity was destroyed, the
        // process was restarted, the user is on another screen) prefer a session that is still
        // working, then the persisted last session, then the most recently updated one.
        val reported = OpenCodeSessionTracker.activeSessionId
        val active = reported?.let { id -> known.firstOrNull { it.id == id } }
            ?: known.firstOrNull { it.running }
            ?: OpenCodeSettings.lastSessionId(this)?.let { id ->
                known.firstOrNull { it.id == id }
            }
            ?: known.firstOrNull()
        // Only the native terminal follows the active session: the server process always runs in
        // HOME, and the session keeps its own location for the shell and file tools. Keeping this
        // preference in sync does not affect the server default or the home page any more.
        active?.directory?.takeIf { it.isNotEmpty() }?.let { directory ->
            OpenCodeSettings.setWorkspaceDir(this, directory)
        }
        val shown = sessionsForNotification(active, known)

        val client = ChatClient(currentPort, secret)
        val blockedSessions = refreshAttention(client, known, active)
        if (runMonitorNeedsPrime) {
            runMonitor.prime(activeIds)
            runMonitorNeedsPrime = false
        } else {
            for (id in runMonitor.update(activeIds)) {
                // Child sessions of a subagent are active too, but they are not chats the user
                // opens. Only a top-level session produces a notification.
                val session = known.firstOrNull { it.id == id } ?: continue
                // A turn that stopped only because it is waiting for the user is covered by the
                // pending-request notification, not by a "finished" one.
                if (session.id in blockedSessions) continue
                announceFinished(client, session)
            }
        }

        val signature = buildString {
            // Prefix so an empty server list still differs from the initial empty signature.
            append("sessions")
            append('|').append(active?.id.orEmpty())
            for (session in shown) {
                append('|').append(session.id)
                    .append(':').append(session.busy)
                    .append(':').append(session.idle)
                    .append(':').append(session.outcome)
                    .append(':').append(session.running)
                    .append(':').append(session.title)
                    .append(':').append(session.directory)
                // The line of an idle session shows the age of the last update, the line of a
                // running one the elapsed time. While a session runs its `updated` changes every
                // few seconds but the line does not use it, so it stays out of the fingerprint.
                if (!session.running) append(':').append(session.updated)
            }
            // Both lines show a duration, so the notification has to be refreshed once a minute
            // even when no field of a session changes.
            if (shown.isNotEmpty()) append('|').append(System.currentTimeMillis() / 60_000L)
        }
        if (signature == sessionSignature) return
        sessionSignature = signature
        activeSession = active
        notificationSessions = shown
        postNotification()
    }

    /**
     * Post the result of a run that just left the active set. The probe reads the real last message
     * (the server's error object, not a timestamp guess). A failed probe stays silent: inventing a
     * result would be worse than a missing notification.
     */
    private fun announceFinished(client: ChatClient, session: OpenCodeApi.Session) {
        if (OpenCodeSessionTracker.chatVisible &&
            OpenCodeSessionTracker.activeSessionId == session.id
        ) {
            // The user is already looking at this transcript; a heads-up would be noise.
            ChatNotificationCenter.dismiss(this, session.id)
            return
        }
        val outcome = try {
            client.turnOutcome(session.id, 5_000)
        } catch (e: Exception) {
            Log.w(TAG, "Could not classify the finished session ${session.id}", e)
            null
        } ?: return
        ChatNotificationCenter.notifyTurn(this, session.id, session.title, outcome)
    }

    /**
     * Read the questions, forms and permission requests that the agent is waiting on.
     *
     * These routes are location-scoped, so the directories of the known projects are polled, the
     * open and running ones first. A failed read keeps the previous baseline: a server that did
     * not answer must not dismiss an alert for a request that is still pending. Requests of the
     * transcript currently on screen stay silent, and a request that disappears because the user
     * answered it loses its notification. Returns the session ids that are blocked by a request.
     */
    private fun refreshAttention(
        client: ChatClient,
        sessions: List<OpenCodeApi.Session>,
        active: OpenCodeApi.Session?,
    ): Set<String> {
        val directories = attentionDirectories(sessions, active)
        if (directories.isEmpty()) {
            val change = attentionMonitor.update(emptySet())
            for (key in change.removed) ChatNotificationCenter.dismissAttention(this, key)
            return emptySet()
        }

        val current = LinkedHashMap<String, ChatAttention>()
        for (directory in directories) {
            val forms: List<FormRequest>
            val permissions: List<PermissionRequest>
            try {
                forms = client.forms(directory, ATTENTION_READ_TIMEOUT_MS)
                permissions = client.permissions(directory, ATTENTION_READ_TIMEOUT_MS)
            } catch (e: Exception) {
                Log.w(TAG, "Could not read the pending prompts of $directory", e)
                return emptySet()
            }
            for (form in forms) {
                if (form.id.isEmpty()) continue
                val attention = formAttention(form, sessions)
                current[attention.key] = attention
            }
            for (permission in permissions) {
                if (permission.id.isEmpty()) continue
                val attention = permissionAttention(permission, sessions)
                current[attention.key] = attention
            }
        }

        val change = attentionMonitor.update(current.keys)
        for (key in change.removed) ChatNotificationCenter.dismissAttention(this, key)

        val visibleSession = if (OpenCodeSessionTracker.chatVisible) {
            OpenCodeSessionTracker.activeSessionId
        } else {
            null
        }
        val visibleIds = visibleFamily(client, visibleSession, sessions, current.values)
        if (visibleSession != null) {
            for ((key, attention) in current) {
                if (attention.isVisibleIn(visibleIds)) {
                    // The user is looking at the card; an alert posted earlier is stale now.
                    ChatNotificationCenter.dismissAttention(this, key)
                    ChatNotificationCenter.dismiss(this, attention.sessionId)
                }
            }
        }
        for (key in change.added) {
            val attention = current[key] ?: continue
            if (visibleSession != null && attention.isVisibleIn(visibleIds)) continue
            // The request supersedes a result left over from the previous turn of that chat.
            ChatNotificationCenter.dismiss(this, attention.sessionId)
            ChatNotificationCenter.notifyAttention(this, attention)
        }
        return current.values
            .map { it.sessionId }
            .filterTo(LinkedHashSet<String>()) { it.startsWith("ses_") }
    }

    /**
     * The transcripts the chat shows together with [visibleSession]: the session itself and its
     * subagent descendants, because the parent transcript renders a child's question in its dock.
     * The family walk only runs when a pending request actually names another session.
     */
    private fun visibleFamily(
        client: ChatClient,
        visibleSession: String?,
        sessions: List<OpenCodeApi.Session>,
        attention: Collection<ChatAttention>,
    ): Set<String> {
        if (visibleSession == null) return emptySet()
        val topLevel = sessions.mapTo(HashSet()) { it.id }
        val hasChildRequest = attention.any {
            it.sessionId.startsWith("ses_") && it.sessionId !in topLevel
        }
        if (!hasChildRequest) return setOf(visibleSession)
        val descendants = runCatching { client.descendantSessionIds(visibleSession) }
            .getOrDefault(emptySet())
        return descendants + visibleSession
    }

    /**
     * Directories whose pending prompts are polled, capped so a user with many projects does not
     * turn every four-second poll into a flood of requests. The open session, then the running
     * ones, then the most recently updated ones have priority.
     */
    private fun attentionDirectories(
        sessions: List<OpenCodeApi.Session>,
        active: OpenCodeApi.Session?,
    ): List<String> {
        val ordered = ArrayList<OpenCodeApi.Session>(sessions.size + 1)
        if (active != null) ordered += active
        for (session in sessions) {
            if (session.running && session.id != active?.id) ordered += session
        }
        for (session in sessions) {
            if (!session.running && session.id != active?.id) ordered += session
        }
        val directories = LinkedHashSet<String>()
        for (session in ordered) {
            val directory = session.directory.trim()
            if (directory.isEmpty()) continue
            directories += directory
            if (directories.size >= MAX_ATTENTION_DIRECTORIES) break
        }
        return directories.toList()
    }

    private fun formAttention(
        form: FormRequest,
        sessions: List<OpenCodeApi.Session>,
    ): ChatAttention {
        val options = form.fields.flatMap { it.options }.map { it.label }.filter { it.isNotBlank() }
        val fields = form.fields.map { field ->
            field.title?.takeIf { it.isNotBlank() } ?: field.key
        }.filter { it.isNotBlank() }
        val items = (options.ifEmpty { fields }).distinct().take(MAX_ATTENTION_DETAIL_ITEMS)
        return ChatAttention(
            key = "form:${form.id}",
            sessionId = form.sessionID,
            sessionTitle = attentionSessionTitle(form.sessionID, sessions),
            headline = form.title.ifBlank { fields.firstOrNull().orEmpty() },
            detail = items.joinToString("\n"),
            kind = if (form.isQuestion) ChatAttention.Kind.QUESTION else ChatAttention.Kind.FORM,
        )
    }

    private fun permissionAttention(
        request: PermissionRequest,
        sessions: List<OpenCodeApi.Session>,
    ): ChatAttention {
        val resources = request.resources.filter { it.isNotBlank() }
        return ChatAttention(
            key = "permission:${request.id}",
            sessionId = request.sessionID,
            sessionTitle = attentionSessionTitle(request.sessionID, sessions),
            headline = request.action.ifBlank {
                getString(R.string.opencode_chat_attention_permission_fallback)
            },
            detail = resources.take(MAX_ATTENTION_DETAIL_ITEMS).joinToString("\n"),
            kind = ChatAttention.Kind.PERMISSION,
        )
    }

    private fun attentionSessionTitle(
        sessionId: String,
        sessions: List<OpenCodeApi.Session>,
    ): String = sessions.firstOrNull { it.id == sessionId }?.title.orEmpty()

    private fun ChatAttention.isVisibleIn(family: Set<String>): Boolean =
        sessionId == "global" || sessionId in family

    /**
     * The session poll could not read the authoritative state. Rebuild the baseline on the next
     * success, and explain a longer outage once, without turning a server restart into a false
     * completion for every running session.
     */
    private fun onSessionPollFailed() {
        runMonitorNeedsPrime = true
        runMonitor.reset()
        sessionPollFailures++
        if (sessionPollFailures < CONNECTION_ALERT_AFTER_FAILURES) return
        if (connectionAlertPosted || OpenCodeSessionTracker.chatVisible) return
        if (OpenCodeSettings.stoppedByUser(this)) return
        // A restart, a degraded server or a bootstrap already has its own foreground explanation.
        if (RuntimeStateHolder.state.phase != RuntimePhase.HEALTHY) return
        connectionAlertPosted = true
        ChatNotificationCenter.notifyConnectionLost(this)
    }

    private fun onSessionPollSucceeded() {
        sessionPollFailures = 0
        if (!connectionAlertPosted) return
        connectionAlertPosted = false
        ChatNotificationCenter.dismissConnectionLost(this)
    }

    /**
     * Sessions of the expanded notification, at most [NOTIFICATION_SESSION_LIMIT]: the one open in
     * the UI, then the ones that are working, then the most recently updated ones (the server
     * already sorts its list by the last update).
     */
    private fun sessionsForNotification(
        active: OpenCodeApi.Session?,
        sessions: List<OpenCodeApi.Session>,
    ): List<OpenCodeApi.Session> {
        val ordered = ArrayList<OpenCodeApi.Session>(NOTIFICATION_SESSION_LIMIT)
        if (active != null) ordered.add(active)
        for (session in sessions) {
            if (ordered.size >= NOTIFICATION_SESSION_LIMIT) break
            if (session.id == active?.id || !session.running) continue
            ordered.add(session)
        }
        for (session in sessions) {
            if (ordered.size >= NOTIFICATION_SESSION_LIMIT) break
            if (ordered.any { it.id == session.id }) continue
            ordered.add(session)
        }
        return ordered
    }

    companion object {
        private const val TAG = "OpenCodeService"

        /** Default port of `opencode serve`, shared with the activity and the watchdog. */
        const val DEFAULT_PORT = RuntimeContract.DEFAULT_PORT

        const val NOTIFICATION_CHANNEL_ID = "opencode_service_channel"
        const val NOTIFICATION_ID = 1340

        /** Dismissible notification that explains an Android SIGKILL of the server. */
        const val PHANTOM_NOTIFICATION_ID = 1341

        const val ACTION_START = "com.opencode.android.opencode.START"
        const val ACTION_STOP = "com.opencode.android.opencode.STOP"
        const val ACTION_RESTART = "com.opencode.android.opencode.RESTART"
        const val EXTRA_PORT = "port"

        /** How often the service refreshes the session shown in the notification. */
        private const val SESSION_POLL_INTERVAL_MS = 4000L

        /** Consecutive failed session polls before a lost-connection alert is posted. */
        private const val CONNECTION_ALERT_AFTER_FAILURES = 2

        /** Directories whose pending questions/permissions are polled each cycle. */
        private const val MAX_ATTENTION_DIRECTORIES = 5

        /** Items (options, fields, resources) listed in a pending-request notification. */
        private const val MAX_ATTENTION_DETAIL_ITEMS = 8

        /** The pending-prompt read must not hold the session poll for the full chat timeout. */
        private const val ATTENTION_READ_TIMEOUT_MS = 2_000

        /** Sessions listed in the expanded notification, the active one included. */
        private const val NOTIFICATION_SESSION_LIMIT = 5

        /** Outcome the server records for a turn that finished without an error. */
        private const val OUTCOME_SUCCEEDED = "succeeded"

        /** How often the service checks that the server it should run is still listening. */
        private const val HEARTBEAT_INTERVAL_MS = 60_000L

        /**
         * A server that ran at least this long counts as healthy, so its next unexpected exit
         * starts the restart backoff from scratch instead of continuing an earlier crash loop.
         */
        private const val HEALTHY_UPTIME_MS = 60_000L

        @Volatile
        private var sInstance: OpenCodeService? = null

        /**
         * The generation of the server that is listening right now, 0 when none ever started.
         * Kept for compatibility; the supervisor's [RuntimeStateHolder] is the single source.
         */
        @JvmStatic
        fun serverGeneration(): Int = RuntimeStateHolder.state.generation

        /**
         * Apply the wake lock preference to the running service immediately. Preferences are
         * stored either way, so the next service start uses the same value.
         */
        @JvmStatic
        fun setWakeLockEnabled(context: Context, enabled: Boolean) {
            OpenCodeSettings.setWakeLockEnabled(context, enabled)
            sInstance?.applyWakeLock()
        }

        /** True while the service holds its partial wake lock. */
        @JvmStatic
        fun isWakeLockHeld(): Boolean = sInstance?.wakeLock?.isHeld == true

        /** Serialises start/stop calls, the service can be asked to start from several places. */
        private val SERVER_LOCK = Any()

        /**
         * All socket work runs here: connecting to 127.0.0.1 on the main thread throws
         * [android.os.NetworkOnMainThreadException], which would make every port check lie.
         * A single worker is enough, there is only one service instance at a time.
         */
        private val WORKER = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "opencode-service").apply { isDaemon = true }
        }

        /** Pid of the server process, it survives app restarts so a stale server can be reused. */
        private val PID_FILE = OpenCodeBootstrap.HOME + "/.opencode/server.pid"

        /** State file with which the TUI discovers the server, see `writeServiceRegistration`. */
        private val SERVICE_STATE_DIR = OpenCodeBootstrap.HOME + "/.local/state/opencode"
        private val SERVICE_FILE = "$SERVICE_STATE_DIR/service.json"

        /** The full environment contract (never contains a secret) and the adoption hash. */
        private val CONTRACT_FILE = OpenCodeBootstrap.OC_HOME + "/runtime.json"
        private val SERVER_CONTRACT_FILE = OpenCodeBootstrap.OC_HOME + "/.server-contract"

        /** Release channel of the installed build: `latest` uses the plain `service.json`. */
        private const val SERVICE_CHANNEL = "latest"

        /** 0600: the registration contains the server password. */
        private const val SERVICE_FILE_MODE = 384

        /** True while the OpenCode server process is running. */
        @JvmStatic
        fun isRunning(): Boolean = sInstance != null

        /**
         * The watchdog's readiness probe. A listening socket is not enough: the server must answer
         * `/api/info` with the credential the WebView uses. Also publishes the result so the UI and
         * the notification observe the same health as the watchdog.
         */
        @JvmStatic
        fun ensureHealthy(context: Context): Boolean {
            if (OpenCodeSettings.stoppedByUser(context)) return false
            // Probe the port the running service actually uses; fall back to the default only
            // when no service instance exists (the watchdog can run before onCreate).
            val healthy = LoopbackHttp.healthy(
                sInstance?.port ?: DEFAULT_PORT,
                OpenCodeBootstrap.getServerPassword(context),
                2000,
            )
            if (healthy) RuntimeStateHolder.healthOk() else RuntimeStateHolder.healthLost()
            return healthy
        }

        private fun isPortOpen(port: Int): Boolean = OpenCodeHttp.isPortOpen(port)

        /** True when the command line belongs to the server we start. */
        private fun isOurCmdline(cmdline: String?): Boolean =
            // The loader may keep its own command line or replace it with the binary and its
            // arguments, the installed path is the part that is always present.
            cmdline != null && cmdline.contains("/.opencode/installed/opencode-v")

        private fun isOurServer(pid: Int, binary: File): Boolean {
            val cmdline = readCmdline(pid) ?: return false
            return isOurCmdline(cmdline) && cmdline.contains(binary.absolutePath)
        }

        /** The space separated command line of a process, null when it is not readable. */
        private fun readCmdline(pid: Int): String? {
            if (pid <= 0) return null
            return try {
                FileInputStream("/proc/$pid/cmdline").use { input ->
                    val buffer = ByteArray(8192)
                    val read = input.read(buffer)
                    if (read <= 0) return null
                    String(buffer, 0, read, StandardCharsets.UTF_8).replace('\u0000', ' ').trim()
                }
            } catch (e: Exception) {
                null
            }
        }

        private fun readPidFile(): Int {
            return try {
                FileInputStream(PID_FILE).bufferedReader().use { reader ->
                    val line = reader.readLine() ?: return -1
                    line.trim().toInt()
                }
            } catch (e: Exception) {
                -1
            }
        }

        private fun killPid(pid: Int) {
            if (pid <= 0) return
            try {
                android.os.Process.sendSignal(pid, 9)
            } catch (e: Exception) {
                Log.w(TAG, "Could not kill the process $pid", e)
            }
        }

        /** Kill a pid only when it still belongs to an OpenCode server of this app. */
        private fun killIfOurServer(pid: Int) {
            if (!isOurCmdline(readCmdline(pid))) return
            killPid(pid)
        }

        /** Stop a child process without blocking the caller for longer than a few seconds. */
        private fun terminate(target: Process) {
            try {
                target.destroy()
                if (!target.waitFor(3, TimeUnit.SECONDS)) target.destroyForcibly()
            } catch (e: Exception) {
                // The process is already gone.
            }
        }
    }

    private fun writePidFile(pid: Int) {
        val file = File(PID_FILE)
        file.parentFile?.mkdirs()
        try {
            file.writeText(pid.toString())
        } catch (e: Exception) {
            Log.w(TAG, "Could not write the server pid file", e)
        }
    }

    /**
     * Write `$XDG_STATE_HOME/opencode/service.json`, the registration that the OpenCode TUI and
     * CLI use to find a background server. `opencode` probes the URL with the password, checks
     * the pid and the version, and then attaches instead of spawning its own `serve`.
     *
     * The format is the one of the upstream service manager:
     * `{id, version, url, pid, password}`. The channel of this build is `latest`, so the file is
     * `service.json` (other channels use `service-<channel>.json`).
     */
    private fun writeServiceRegistration() {
        val pid = serverPid
        if (pid <= 0) return
        val version = OpenCodeBootstrap.getInstalledVersion()
        if (version.isEmpty()) return

        try {
            val json = JSONObject()
                .put("id", SERVICE_CHANNEL)
                .put("version", version)
                .put("url", "http://127.0.0.1:$port")
                .put("pid", pid)
                .put("password", OpenCodeBootstrap.getServerPassword(this))
                .toString()
            // Write next to the target and rename, so a reader never sees a half written file.
            OpenCodeFiles.writeTextAtomically(File(SERVICE_FILE), json, SERVICE_FILE_MODE)
            Log.i(TAG, "Registered the server for the terminal in $SERVICE_FILE")
        } catch (e: Exception) {
            Log.w(TAG, "Could not write the service registration", e)
        }
    }

    /**
     * Remove the service registration, but only when it still points at the server that is being
     * stopped. A file written by another `opencode serve --service` must survive.
     */
    private fun clearServiceRegistration(expectedPid: Int = -1) {
        val file = File(SERVICE_FILE)
        if (!file.isFile) return
        if (expectedPid > 0) {
            val registered = try {
                JSONObject(file.readText()).optInt("pid", -1)
            } catch (e: Exception) {
                -1
            }
            if (registered != expectedPid) return
        }
        try {
            if (file.delete()) Log.i(TAG, "Removed the service registration $SERVICE_FILE")
        } catch (e: Exception) {
            Log.w(TAG, "Could not remove the service registration", e)
        }
    }

    /** Wait until the shell of the freshly spawned server recorded its pid. */
    private fun waitForPidFile(timeoutMs: Long): Int {
        val deadline = SystemClock.uptimeMillis() + timeoutMs
        while (SystemClock.uptimeMillis() < deadline) {
            val pid = readPidFile()
            if (pid > 0) return pid
            try {
                Thread.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        return readPidFile()
    }

    private fun clearPidFile() {
        try {
            File(PID_FILE).delete()
        } catch (e: Exception) {
            // Not important, the pid is validated against /proc before it is used.
        }
    }

    /** Remove a pid file that still points at the given, already exited process. */
    private fun clearPidFile(pid: Int) {
        if (readPidFile() == pid) clearPidFile()
    }
}
