package com.winlator.cmod.ui.win11

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.os.Handler
import android.os.Looper
import androidx.preference.PreferenceManager
import com.winlator.cmod.camera.Camera2WebcamService
import com.winlator.cmod.container.Container
import com.winlator.cmod.core.NetworkShareManager
import com.winlator.cmod.core.SocPerformanceManager
import com.winlator.cmod.core.WineThemeManager
import com.winlator.cmod.npu.HexagonNpuRuntime
import com.winlator.cmod.npu.NpuUpscalerPipeline
import com.winlator.cmod.xserver.Window
import com.winlator.cmod.xserver.WindowManager
import com.winlator.cmod.xserver.XServer
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

/**
 * Reactive state holder and window/session controller for the Hybrid Windows 11 Shell overlay.
 */
class Win11ShellController(
    private val context: Context,
    private val xServer: XServer,
    private val container: Container?,
    private val callbacks: ShellCallbacks
) {

    interface ShellCallbacks {
        fun onLaunchWineCommand(command: String)
        fun onOpenWinlatorDrawer()
        fun onToggleKeyboard()
        fun onRestartWine()
        fun onEndSession()
        fun onSetBrightness(fraction: Float)
        fun onSetPerformanceMode(enabled: Boolean)
        fun onSetUpscalerMode(mode: NpuUpscalerPipeline.UpscalerMode)
        fun onSetFrameInterpolation(enabled: Boolean)
        fun onSelectWebcam(selection: Camera2WebcamService.CameraSelection)
        fun onRunNetworkTest(callback: (NetworkShareManager.NetworkTestResult) -> Unit)
        fun onPickCustomWallpaper()
        fun onImportAndroidFiles()
    }

    enum class SnapZone(val label: String) {
        LEFT_HALF("Left Half"),
        RIGHT_HALF("Right Half"),
        TOP_LEFT("Top-Left"),
        TOP_RIGHT("Top-Right"),
        BOTTOM_LEFT("Bottom-Left"),
        BOTTOM_RIGHT("Bottom-Right"),
        MAXIMIZE("Full")
    }

    data class RunningWindowItem(
        val windowId: Int,
        val title: String,
        val className: String,
        val focused: Boolean,
        val minimized: Boolean
    )

    data class StartAppItem(
        val id: String,
        val label: String,
        val category: String,
        val command: String,
        val pinned: Boolean
    )

    data class ShellNotification(
        val id: Int,
        val title: String,
        val body: String,
        val timeLabel: String
    )

    data class TouchRipple(
        val id: Int,
        val xPx: Float,
        val yPx: Float
    )

    data class ShellUiState(
        val shellVisible: Boolean = true,
        val isGameShortcutSession: Boolean = false,
        val darkTheme: Boolean = true,
        val accentColorArgb: Int = WineThemeManager.DEFAULT_ACCENT_COLOR,
        val micaSurfaceArgb: Int = 0xE21A1C26.toInt(),
        val taskbarCentered: Boolean = true,
        val startMenuOpen: Boolean = false,
        val quickSettingsOpen: Boolean = false,
        val notificationsOpen: Boolean = false,
        val taskViewOpen: Boolean = false,
        val snapPickerWindowId: Int? = null,
        val searchQuery: String = "",
        val runningWindows: List<RunningWindowItem> = emptyList(),
        val startApps: List<StartAppItem> = emptyList(),
        val notifications: List<ShellNotification> = emptyList(),
        val clockTime: String = "",
        val clockDate: String = "",
        val batteryPercent: Int = 100,
        val batteryCharging: Boolean = false,
        val volumeFraction: Float = 0.7f,
        val brightnessFraction: Float = 0.7f,
        val networkTestRunning: Boolean = false,
        val networkTestResult: NetworkShareManager.NetworkTestResult? = null,
        val showFloatingKeyboardButton: Boolean = true,
        val touchRipple: TouchRipple? = null
    )

    companion object {
        const val PREF_TASKBAR_CENTERED = "win11_taskbar_centered"
        const val PREF_FLOATING_KB_BTN = "win11_floating_kb_button"
        private const val TASKBAR_RESERVED_PX = 52
    }

    private val prefs = PreferenceManager.getDefaultSharedPreferences(context)
    private val mainHandler = Handler(Looper.getMainLooper())
    private val notifIdGen = AtomicInteger(1)
    private val rippleIdGen = AtomicInteger(1)
    private val timeFmt = SimpleDateFormat("h:mm a", Locale.getDefault())
    private val dateFmt = SimpleDateFormat("M/d/yyyy", Locale.getDefault())

    private val _uiState = MutableStateFlow(loadInitialState())
    val uiState: StateFlow<ShellUiState> = _uiState.asStateFlow()

    private val trackedWindows = LinkedHashMap<Int, Window>()
    private var started = false

    private val windowListener = object : WindowManager.OnWindowModificationListener {
        override fun onMapWindow(window: Window) {
            if (isTrackableWindow(window)) {
                synchronized(trackedWindows) { trackedWindows[window.id] = window }
                scheduleWindowSync()
            }
        }

        override fun onUnmapWindow(window: Window) {
            scheduleWindowSync()
        }

        override fun onDestroyWindow(window: Window) {
            synchronized(trackedWindows) { trackedWindows.remove(window.id) }
            scheduleWindowSync()
        }

        override fun onModifyWindowProperty(window: Window, property: com.winlator.cmod.xserver.Property) {
            if (isTrackableWindow(window)) {
                scheduleWindowSync()
            }
        }

        override fun onChangeWindowZOrder(stackMode: Window.StackMode, window: Window, sibling: Window) {
            scheduleWindowSync()
        }
    }

    private val clockTicker = object : Runnable {
        override fun run() {
            if (!started) return
            refreshSystemTrayMetrics()
            mainHandler.postDelayed(this, 15_000L)
        }
    }

    private fun loadInitialState(): ShellUiState {
        val dark = WineThemeManager.isDarkTheme(context)
        val accent = WineThemeManager.getAccentColor(context)
        val mica = WineThemeManager.getCachedMicaTint(context, dark)
        val centered = prefs.getBoolean(PREF_TASKBAR_CENTERED, true)
        val floatKb = prefs.getBoolean(PREF_FLOATING_KB_BTN, true)
        return ShellUiState(
            darkTheme = dark,
            accentColorArgb = accent,
            micaSurfaceArgb = mica,
            taskbarCentered = centered,
            showFloatingKeyboardButton = floatKb,
            startApps = scanStartMenuApps(),
            clockTime = timeFmt.format(Date()),
            clockDate = dateFmt.format(Date())
        )
    }

    fun start(isGameShortcut: Boolean) {
        if (started) return
        started = true
        _uiState.value = _uiState.value.copy(
            isGameShortcutSession = isGameShortcut,
            shellVisible = !isGameShortcut,
            startApps = scanStartMenuApps()
        )
        xServer.windowManager.addOnWindowModificationListener(windowListener)
        refreshWindowsNow()
        refreshSystemTrayMetrics()
        mainHandler.postDelayed(clockTicker, 15_000L)
    }

    fun stop() {
        if (!started) return
        started = false
        mainHandler.removeCallbacksAndMessages(null)
        xServer.windowManager.removeOnWindowModificationListener(windowListener)
    }

    fun setShellVisible(visible: Boolean) {
        _uiState.value = _uiState.value.copy(
            shellVisible = visible,
            startMenuOpen = if (!visible) false else _uiState.value.startMenuOpen,
            quickSettingsOpen = if (!visible) false else _uiState.value.quickSettingsOpen,
            notificationsOpen = if (!visible) false else _uiState.value.notificationsOpen,
            taskViewOpen = if (!visible) false else _uiState.value.taskViewOpen,
            snapPickerWindowId = if (!visible) null else _uiState.value.snapPickerWindowId
        )
    }

    fun toggleStartMenu() {
        val cur = _uiState.value
        val next = !cur.startMenuOpen
        _uiState.value = cur.copy(
            shellVisible = true,
            startMenuOpen = next,
            quickSettingsOpen = false,
            notificationsOpen = false,
            taskViewOpen = false,
            snapPickerWindowId = null,
            searchQuery = if (next) "" else cur.searchQuery
        )
    }

    fun toggleQuickSettings() {
        val cur = _uiState.value
        val next = !cur.quickSettingsOpen
        if (next) refreshSystemTrayMetrics()
        _uiState.value = cur.copy(
            shellVisible = true,
            quickSettingsOpen = next,
            startMenuOpen = false,
            notificationsOpen = false,
            taskViewOpen = false,
            snapPickerWindowId = null
        )
    }

    fun toggleNotificationCenter() {
        val cur = _uiState.value
        val next = !cur.notificationsOpen
        _uiState.value = cur.copy(
            shellVisible = true,
            notificationsOpen = next,
            startMenuOpen = false,
            quickSettingsOpen = false,
            taskViewOpen = false,
            snapPickerWindowId = null
        )
    }

    fun toggleTaskView() {
        refreshWindowsNow()
        val cur = _uiState.value
        val next = !cur.taskViewOpen
        _uiState.value = cur.copy(
            shellVisible = true,
            taskViewOpen = next,
            startMenuOpen = false,
            quickSettingsOpen = false,
            notificationsOpen = false,
            snapPickerWindowId = null
        )
    }

    fun dismissAllFlyouts() {
        val cur = _uiState.value
        if (cur.startMenuOpen || cur.quickSettingsOpen || cur.notificationsOpen || cur.taskViewOpen || cur.snapPickerWindowId != null) {
            _uiState.value = cur.copy(
                startMenuOpen = false,
                quickSettingsOpen = false,
                notificationsOpen = false,
                taskViewOpen = false,
                snapPickerWindowId = null
            )
        }
    }

    fun openSnapPicker(windowId: Int) {
        _uiState.value = _uiState.value.copy(
            snapPickerWindowId = windowId,
            startMenuOpen = false,
            quickSettingsOpen = false,
            notificationsOpen = false
        )
    }

    fun updateSearchQuery(query: String) {
        _uiState.value = _uiState.value.copy(searchQuery = query)
    }

    fun toggleDarkTheme() {
        val nextDark = !_uiState.value.darkTheme
        prefs.edit().putBoolean(WineThemeManager.PREF_WIN11_DARK_THEME, nextDark).apply()
        val mica = WineThemeManager.getCachedMicaTint(context, nextDark)
        _uiState.value = _uiState.value.copy(darkTheme = nextDark, micaSurfaceArgb = mica)
    }

    fun refreshThemeFromPrefs() {
        val dark = WineThemeManager.isDarkTheme(context)
        val accent = WineThemeManager.getAccentColor(context)
        val mica = WineThemeManager.getCachedMicaTint(context, dark)
        val centered = prefs.getBoolean(PREF_TASKBAR_CENTERED, true)
        _uiState.value = _uiState.value.copy(
            darkTheme = dark,
            accentColorArgb = accent,
            micaSurfaceArgb = mica,
            taskbarCentered = centered
        )
    }

    fun toggleTaskbarAlignment() {
        val nextCentered = !_uiState.value.taskbarCentered
        prefs.edit().putBoolean(PREF_TASKBAR_CENTERED, nextCentered).apply()
        _uiState.value = _uiState.value.copy(taskbarCentered = nextCentered)
    }

    fun setVolume(fraction: Float) {
        val clamped = fraction.coerceIn(0f, 1f)
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        if (audio != null) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, (clamped * max).toInt(), 0)
        }
        _uiState.value = _uiState.value.copy(volumeFraction = clamped)
    }

    fun setBrightness(fraction: Float) {
        val clamped = fraction.coerceIn(0.05f, 1f)
        _uiState.value = _uiState.value.copy(brightnessFraction = clamped)
        callbacks.onSetBrightness(clamped)
    }

    fun launchApp(app: StartAppItem) {
        dismissAllFlyouts()
        callbacks.onLaunchWineCommand(app.command)
    }

    fun onWindowTaskbarClick(item: RunningWindowItem) {
        dismissAllFlyouts()
        xServer.lock(XServer.Lockable.WINDOW_MANAGER).use {
            val win = xServer.windowManager.getWindow(item.windowId) ?: return
            val focused = xServer.windowManager.focusedWindow
            if (win.attributes.isMapped && focused != null && focused.id == win.id) {
                xServer.windowManager.minimizeWindow(win)
            } else {
                xServer.windowManager.raiseAndFocusWindow(win)
            }
        }
        scheduleWindowSync()
    }

    fun showDesktop() {
        dismissAllFlyouts()
        xServer.lock(XServer.Lockable.WINDOW_MANAGER).use {
            val wins = xServer.windowManager.topLevelWindows
            for (w in wins) {
                if (w.attributes.isMapped) {
                    xServer.windowManager.minimizeWindow(w)
                }
            }
        }
        scheduleWindowSync()
    }

    fun snapWindowToZone(windowId: Int, zone: SnapZone) {
        dismissAllFlyouts()
        val screenW = xServer.screenInfo.width.toInt()
        val screenH = (xServer.screenInfo.height.toInt() - TASKBAR_RESERVED_PX).coerceAtLeast(240)
        val halfW = screenW / 2
        val halfH = screenH / 2

        val (x, y, w, h) = when (zone) {
            SnapZone.LEFT_HALF -> intArrayOf(0, 0, halfW, screenH)
            SnapZone.RIGHT_HALF -> intArrayOf(halfW, 0, screenW - halfW, screenH)
            SnapZone.TOP_LEFT -> intArrayOf(0, 0, halfW, halfH)
            SnapZone.TOP_RIGHT -> intArrayOf(halfW, 0, screenW - halfW, halfH)
            SnapZone.BOTTOM_LEFT -> intArrayOf(0, halfH, halfW, screenH - halfH)
            SnapZone.BOTTOM_RIGHT -> intArrayOf(halfW, halfH, screenW - halfW, screenH - halfH)
            SnapZone.MAXIMIZE -> intArrayOf(0, 0, screenW, screenH)
        }

        xServer.lock(XServer.Lockable.WINDOW_MANAGER).use {
            val win = xServer.windowManager.getWindow(windowId) ?: return
            xServer.windowManager.snapWindow(win, x.toShort(), y.toShort(), w.toShort(), h.toShort())
        }
        scheduleWindowSync()
    }

    fun postNotification(title: String, body: String) {
        val item = ShellNotification(
            id = notifIdGen.getAndIncrement(),
            title = title.ifBlank { "Winlator 11" },
            body = body,
            timeLabel = timeFmt.format(Date())
        )
        val list = (listOf(item) + _uiState.value.notifications).take(24)
        _uiState.value = _uiState.value.copy(notifications = list)
    }

    fun clearNotifications() {
        _uiState.value = _uiState.value.copy(notifications = emptyList())
    }

    fun showRightClickRipple(xPx: Float, yPx: Float) {
        val ripple = TouchRipple(rippleIdGen.getAndIncrement(), xPx, yPx)
        _uiState.value = _uiState.value.copy(touchRipple = ripple)
        mainHandler.postDelayed({
            if (_uiState.value.touchRipple?.id == ripple.id) {
                _uiState.value = _uiState.value.copy(touchRipple = null)
            }
        }, 380L)
    }

    fun triggerNetworkTest() {
        if (_uiState.value.networkTestRunning) return
        _uiState.value = _uiState.value.copy(networkTestRunning = true)
        callbacks.onRunNetworkTest { result ->
            mainHandler.post {
                _uiState.value = _uiState.value.copy(
                    networkTestRunning = false,
                    networkTestResult = result
                )
            }
        }
    }

    // Forwarding action hooks for Compose UI
    fun openWinlatorDrawer() { dismissAllFlyouts(); callbacks.onOpenWinlatorDrawer() }
    fun toggleKeyboard() { callbacks.onToggleKeyboard() }
    fun restartWine() { dismissAllFlyouts(); callbacks.onRestartWine() }
    fun endSession() { dismissAllFlyouts(); callbacks.onEndSession() }
    fun setPerformanceMode(enabled: Boolean) = callbacks.onSetPerformanceMode(enabled)
    fun setUpscalerMode(mode: NpuUpscalerPipeline.UpscalerMode) = callbacks.onSetUpscalerMode(mode)
    fun setFrameInterpolation(enabled: Boolean) = callbacks.onSetFrameInterpolation(enabled)
    fun selectWebcam(selection: Camera2WebcamService.CameraSelection) = callbacks.onSelectWebcam(selection)
    fun pickCustomWallpaper() { dismissAllFlyouts(); callbacks.onPickCustomWallpaper() }
    fun importAndroidFiles() { dismissAllFlyouts(); callbacks.onImportAndroidFiles() }

    private fun isTrackableWindow(window: Window): Boolean {
        if (window == xServer.windowManager.rootWindow) return false
        if (!window.isInputOutput || window.attributes.isOverrideRedirect) return false
        return window.width > 40 && window.height > 30
    }

    private fun scheduleWindowSync() {
        mainHandler.removeCallbacks(windowSyncRunnable)
        mainHandler.postDelayed(windowSyncRunnable, 80L)
    }

    private val windowSyncRunnable = Runnable { refreshWindowsNow() }

    private fun refreshWindowsNow() {
        val items = ArrayList<RunningWindowItem>()
        xServer.lock(XServer.Lockable.WINDOW_MANAGER).use {
            val focusedId = xServer.windowManager.focusedWindow?.id ?: -1
            val topLevel = xServer.windowManager.topLevelWindows
            synchronized(trackedWindows) {
                for (w in topLevel) {
                    if (isTrackableWindow(w)) trackedWindows[w.id] = w
                }
                val it = trackedWindows.entries.iterator()
                while (it.hasNext()) {
                    val entry = it.next()
                    val w = xServer.windowManager.getWindow(entry.key)
                    if (w == null) {
                        it.remove()
                        continue
                    }
                    val title = w.name.takeIf { it.isNotBlank() }
                        ?: w.className.takeIf { it.isNotBlank() }
                        ?: "Window"
                    if (title.equals("explorer.exe", ignoreCase = true) && w.width >= xServer.screenInfo.width - 4) {
                        continue // skip Wine desktop root canvas
                    }
                    items.add(
                        RunningWindowItem(
                            windowId = w.id,
                            title = title,
                            className = w.className,
                            focused = w.id == focusedId && w.attributes.isMapped,
                            minimized = !w.attributes.isMapped
                        )
                    )
                }
            }
        }
        _uiState.value = _uiState.value.copy(runningWindows = items)
    }

    private fun refreshSystemTrayMetrics() {
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, 100) ?: 100
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val pct = ((level * 100f) / scale.coerceAtLeast(1)).toInt().coerceIn(0, 100)

        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val vol = if (audio != null) {
            val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)
            audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / max.toFloat()
        } else 0.7f

        _uiState.value = _uiState.value.copy(
            clockTime = timeFmt.format(Date()),
            clockDate = dateFmt.format(Date()),
            batteryPercent = pct,
            batteryCharging = charging,
            volumeFraction = vol
        )
    }

    private fun scanStartMenuApps(): List<StartAppItem> {
        val apps = ArrayList<StartAppItem>()
        // Built-in Windows 11 desktop essentials
        apps.add(StartAppItem("explorer", "File Explorer", "Pinned", "explorer.exe", true))
        apps.add(StartAppItem("downloads", "Android Downloads (D:)", "Android Folders", "explorer.exe D:\\", true))
        apps.add(StartAppItem("documents", "Android Documents (E:)", "Android Folders", "explorer.exe E:\\Documents", true))
        apps.add(StartAppItem("pictures", "Android Pictures", "Android Folders", "explorer.exe E:\\Pictures", true))
        apps.add(StartAppItem("cmd", "Terminal (cmd)", "Pinned", "cmd.exe", true))
        apps.add(StartAppItem("notepad", "Notepad", "Pinned", "notepad.exe", true))
        apps.add(StartAppItem("taskmgr", "Task Manager", "Pinned", "taskmgr.exe", true))
        apps.add(StartAppItem("control", "Control Panel", "System", "control.exe", false))
        apps.add(StartAppItem("regedit", "Registry Editor", "System", "regedit.exe", false))
        apps.add(StartAppItem("winecfg", "Wine Configuration", "System", "winecfg.exe", false))

        // Scan container Start Menu .lnk files
        val startDir = container?.startMenuDir
        if (startDir != null && startDir.isDirectory) {
            collectLnkFiles(startDir, apps, 0)
        }
        return apps
    }

    private fun collectLnkFiles(dir: File, out: MutableList<StartAppItem>, depth: Int) {
        if (depth > 3 || out.size >= 80) return
        val files = dir.listFiles() ?: return
        for (file in files) {
            if (file.isDirectory) {
                collectLnkFiles(file, out, depth + 1)
            } else if (file.name.endsWith(".lnk", ignoreCase = true)) {
                val cleanName = file.name.substring(0, file.name.length - 4)
                val category = dir.name.ifBlank { "Programs" }
                if (out.none { it.label.equals(cleanName, ignoreCase = true) }) {
                    out.add(
                        StartAppItem(
                            id = "lnk_${file.absolutePath.hashCode()}",
                            label = cleanName,
                            category = category,
                            command = "start \"\" \"${file.absolutePath}\"",
                            pinned = false
                        )
                    )
                }
            }
        }
    }
}
