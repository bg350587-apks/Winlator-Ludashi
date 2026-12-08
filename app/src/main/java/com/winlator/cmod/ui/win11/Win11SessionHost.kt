package com.winlator.cmod.ui.win11

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.drawerlayout.widget.DrawerLayout
import androidx.preference.PreferenceManager
import com.winlator.cmod.R
import com.winlator.cmod.camera.Camera2WebcamService
import com.winlator.cmod.container.Container
import com.winlator.cmod.container.Shortcut
import com.winlator.cmod.core.AppUtils
import com.winlator.cmod.core.NetworkShareManager
import com.winlator.cmod.core.SocPerformanceManager
import com.winlator.cmod.core.Win11FileShareManager
import com.winlator.cmod.core.Win11XdndBridge
import com.winlator.cmod.core.WineRequestHandler
import com.winlator.cmod.core.WineThemeManager
import com.winlator.cmod.npu.HexagonNpuRuntime
import com.winlator.cmod.npu.NpuBridgeServer
import com.winlator.cmod.npu.NpuUpscalerPipeline
import com.winlator.cmod.widget.TouchpadView
import com.winlator.cmod.widget.VulkanXServerView
import com.winlator.cmod.widget.Win11TouchGestureEngine
import com.winlator.cmod.widget.XServerRendererView
import com.winlator.cmod.winhandler.WinHandler
import com.winlator.cmod.xconnector.UnixSocketConfig
import com.winlator.cmod.xenvironment.ImageFs
import com.winlator.cmod.xserver.XServer
import java.util.concurrent.Executors

/**
 * Coordinates all Samsung Galaxy S25+ Winlator 11 session subsystems for XServerDisplayActivity:
 *  - Android 17 edge-to-edge + display cutout + Predictive Back
 *  - SocPerformanceManager (ADPF, Thermal API, GameManager, 1-120 Hz adaptive refresh)
 *  - HexagonNpuRuntime + NpuUpscalerPipeline + NpuBridgeServer
 *  - NetworkShareManager (Wi-Fi/5G/Tailscale + Private DNS forwarder)
 *  - Win11FileShareManager + Win11XdndBridge + SAF Import + Photo Picker Wallpaper
 *  - Camera2WebcamService with runtime CAMERA permission flow
 *  - Hybrid Windows 11 Compose Shell Overlay + Touch-First gesture callbacks
 */
class Win11SessionHost(private val activity: AppCompatActivity) {

    private val prefs = PreferenceManager.getDefaultSharedPreferences(activity)
    private val bgExecutor = Executors.newSingleThreadExecutor()

    private var container: Container? = null
    private var imageFs: ImageFs? = null
    private var drawerLayout: DrawerLayout? = null
    private var xServerView: XServerRendererView? = null
    private var pendingWebcamSelection: Camera2WebcamService.CameraSelection? = null

    private var socPerf: SocPerformanceManager? = null
    private var npuRuntime: HexagonNpuRuntime? = null
    private var upscalerPipeline: NpuUpscalerPipeline? = null
    private var npuBridge: NpuBridgeServer? = null
    private var networkShare: NetworkShareManager? = null
    private var shellController: Win11ShellController? = null
    private var shellComposeView: ComposeView? = null

    // Registered in onCreate before STARTED
    private val cameraPermissionLauncher: ActivityResultLauncher<String> =
        activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            val selection = pendingWebcamSelection ?: Camera2WebcamService.CameraSelection.OFF
            pendingWebcamSelection = null
            if (granted) {
                startWebcamService(selection)
            } else {
                Toast.makeText(activity, "Camera permission denied — webcam bridge disabled", Toast.LENGTH_SHORT).show()
            }
        }

    private val importFilesLauncher: ActivityResultLauncher<Array<String>> =
        activity.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            val targetContainer = container ?: return@registerForActivityResult
            if (uris.isNullOrEmpty()) return@registerForActivityResult
            bgExecutor.execute {
                val imported = Win11FileShareManager.importUrisToDesktop(activity, targetContainer, uris)
                activity.runOnUiThread {
                    val msg = if (imported.isNotEmpty()) {
                        "Imported ${imported.size} file(s) to Wine Desktop"
                    } else {
                        "No files were imported"
                    }
                    Toast.makeText(activity, msg, Toast.LENGTH_SHORT).show()
                    shellController?.postNotification("Files Imported", msg)
                }
            }
        }

    private val wallpaperPickerLauncher: ActivityResultLauncher<PickVisualMediaRequest> =
        activity.registerForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
            if (uri == null) return@registerForActivityResult
            bgExecutor.execute {
                val ok = WineThemeManager.saveUserWallpaper(activity, uri)
                activity.runOnUiThread {
                    if (ok) {
                        shellController?.refreshThemeFromPrefs()
                        Toast.makeText(activity, "Custom wallpaper saved (applies on next boot or refresh)", Toast.LENGTH_SHORT).show()
                        shellController?.postNotification("Wallpaper Updated", "Cached Mica surface refreshed from your photo.")
                    } else {
                        Toast.makeText(activity, "Could not load selected image", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }

    /**
     * Enables Android 17 edge-to-edge + display cutout + Predictive Back callback in onCreate.
     */
    fun setupWindowAndPredictiveBack(drawerProvider: () -> DrawerLayout?) {
        WindowCompat.setDecorFitsSystemWindows(activity.window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val lp = activity.window.attributes
            lp.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            activity.window.attributes = lp
        }

        activity.onBackPressedDispatcher.addCallback(
            activity,
            object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    val shell = shellController
                    if (shell != null) {
                        val s = shell.uiState.value
                        if (s.startMenuOpen || s.quickSettingsOpen || s.notificationsOpen ||
                            s.taskViewOpen || s.snapPickerWindowId != null
                        ) {
                            shell.dismissAllFlyouts()
                            return
                        }
                    }
                    val drawer = drawerProvider() ?: drawerLayout
                    if (drawer != null) {
                        if (!drawer.isDrawerOpen(GravityCompat.START)) {
                            drawer.openDrawer(GravityCompat.START)
                        } else {
                            drawer.closeDrawers()
                        }
                    }
                }
            }
        )
    }

    /**
     * Attaches all Winlator 11 session services and mounts the Hybrid Windows 11 Compose Shell.
     */
    fun attachSession(
        rootView: FrameLayout,
        xServer: XServer,
        rendererView: XServerRendererView?,
        touchpadView: TouchpadView?,
        drawer: DrawerLayout?,
        activeContainer: Container,
        fs: ImageFs,
        shortcut: Shortcut?,
        winHandler: WinHandler?,
        wineRequestHandler: WineRequestHandler?,
        onRestartWine: Runnable,
        onEndSession: Runnable
    ) {
        this.container = activeContainer
        this.imageFs = fs
        this.drawerLayout = drawer
        this.xServerView = rendererView

        // 1. Two-way file sharing (auto D:/E:, symlinks, Start Menu Android Folders, Explorer "Share to Android")
        bgExecutor.execute {
            Win11FileShareManager.syncContainerFileSharing(activity, activeContainer)
        }
        Win11XdndBridge.attachDropTarget(rootView, activity, activeContainer) { files ->
            activity.runOnUiThread {
                shellController?.postNotification("Dropped to Desktop", "${files.size} file(s) copied to Wine Desktop.")
            }
        }

        // 2. Full-chip ADPF / Thermal / GameManager / 1-120 Hz controller
        val perf = SocPerformanceManager(activity).also { socPerf = it }
        val perfModeDefault = prefs.getBoolean("win11_performance_mode", shortcut != null)
        perf.start(perfModeDefault)
        if (rendererView is VulkanXServerView) {
            rendererView.post {
                val surf = rendererView.displaySurface
                if (surf != null) perf.bindDisplaySurface(surf)
            }
        }

        // 3. Hexagon NPU Runtime + Super-Resolution pipeline + Wine NPU IPC bridge
        val npu = HexagonNpuRuntime.getInstance(activity).also { npuRuntime = it }
        val upscaler = NpuUpscalerPipeline(activity, npu).also { upscalerPipeline = it }
        val savedUpscaler = NpuUpscalerPipeline.UpscalerMode.fromId(
            prefs.getString("win11_upscaler_mode", NpuUpscalerPipeline.UpscalerMode.VULKAN_FSR.id)
        )
        upscaler.setMode(savedUpscaler)
        upscaler.setExperimentalFrameInterpolation(
            prefs.getBoolean("win11_npu_frame_interp", false)
        )

        val npuSockPath = fs.rootDir.absolutePath + UnixSocketConfig.NPU_BRIDGE_PATH
        val bridge = NpuBridgeServer(activity, npuSockPath).also { npuBridge = it }
        bridge.start()

        // 4. Automatic Internet & Tailscale VPN sharing
        val net = NetworkShareManager(activity, fs, activeContainer).also { networkShare = it }
        net.start()

        // 5. Wire WineRequestHandler (Explorer Share to Android, Wine notifications, IME auto-keyboard)
        wineRequestHandler?.setActiveContainer(activeContainer)
        wineRequestHandler?.setSessionBridgeListener(object : WineRequestHandler.SessionBridgeListener {
            override fun onWineNotification(title: String, message: String) {
                activity.runOnUiThread {
                    shellController?.postNotification(title, message)
                }
            }

            override fun onWineImeFocusChanged(focused: Boolean) {
                if (focused) {
                    activity.runOnUiThread { AppUtils.showKeyboard(activity) }
                }
            }
        })

        // 6. Hybrid Windows 11 Desktop Shell Controller & ComposeView Overlay
        val controller = Win11ShellController(
            context = activity,
            xServer = xServer,
            container = activeContainer,
            callbacks = object : Win11ShellController.ShellCallbacks {
                override fun onLaunchWineCommand(command: String) {
                    winHandler?.exec(command)
                }

                override fun onOpenWinlatorDrawer() {
                    drawerLayout?.openDrawer(GravityCompat.START)
                }

                override fun onToggleKeyboard() {
                    AppUtils.showKeyboard(activity)
                }

                override fun onRestartWine() {
                    onRestartWine.run()
                }

                override fun onEndSession() {
                    onEndSession.run()
                }

                override fun onSetBrightness(fraction: Float) {
                    val lp = activity.window.attributes
                    lp.screenBrightness = fraction.coerceIn(0.05f, 1f)
                    activity.window.attributes = lp
                }

                override fun onSetPerformanceMode(enabled: Boolean) {
                    prefs.edit().putBoolean("win11_performance_mode", enabled).apply()
                    socPerf?.setPerformanceMode(enabled)
                }

                override fun onSetUpscalerMode(mode: NpuUpscalerPipeline.UpscalerMode) {
                    prefs.edit().putString("win11_upscaler_mode", mode.id).apply()
                    upscalerPipeline?.setMode(mode)
                    if (rendererView is VulkanXServerView) {
                        val filterMode = when (mode) {
                            NpuUpscalerPipeline.UpscalerMode.OFF -> 1 // Linear
                            NpuUpscalerPipeline.UpscalerMode.VULKAN_FSR -> 3 // FSR Compute EASU+RCAS
                            NpuUpscalerPipeline.UpscalerMode.NPU_AI -> 3 // FSR fallback / post-sharpen
                        }
                        rendererView.setFilterMode(filterMode)
                    }
                }

                override fun onSetFrameInterpolation(enabled: Boolean) {
                    prefs.edit().putBoolean("win11_npu_frame_interp", enabled).apply()
                    upscalerPipeline?.setExperimentalFrameInterpolation(enabled)
                }

                override fun onSelectWebcam(selection: Camera2WebcamService.CameraSelection) {
                    requestWebcamSelection(selection)
                }

                override fun onRunNetworkTest(callback: (NetworkShareManager.NetworkTestResult) -> Unit) {
                    networkShare?.runNetworkTest(callback)
                }

                override fun onPickCustomWallpaper() {
                    launchWallpaperPicker()
                }

                override fun onImportAndroidFiles() {
                    launchImportFilesPicker()
                }
            }
        ).also { shellController = it }

        val isGameShortcut = shortcut != null
        controller.start(isGameShortcut)

        val composeOverlay = ComposeView(activity).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
            setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
            setContent {
                Win11ShellOverlay(
                    controller = controller,
                    networkStatusFlow = net.status,
                    socTelemetryFlow = perf.telemetry,
                    npuStatusFlow = npu.status,
                    upscalerStateFlow = upscaler.state,
                    webcamStateFlow = Camera2WebcamService.state
                )
            }
        }
        shellComposeView = composeOverlay
        rootView.addView(composeOverlay)

        // 7. Connect Touch-First gesture callbacks (right-click ripple, 3-finger & edge swipes, ADPF activity)
        touchpadView?.setWin11GestureCallbacks(object : Win11TouchGestureEngine.ShellGestureCallbacks {
            override fun onRightClickRipple(viewX: Float, viewY: Float) {
                controller.showRightClickRipple(viewX, viewY)
            }

            override fun onSwipeTaskView() {
                controller.toggleTaskView()
            }

            override fun onSwipeShowDesktop() {
                controller.showDesktop()
            }

            override fun onEdgeSwipeStartMenu() {
                controller.toggleStartMenu()
            }

            override fun onEdgeSwipeNotifications() {
                controller.toggleNotificationCenter()
            }

            override fun onEdgeSwipeDrawer() {
                drawerLayout?.openDrawer(GravityCompat.START)
            }

            override fun onUserTouchActivity() {
                socPerf?.notifyUserActivity()
            }
        })

        // 8. Programmatically append Winlator 11 quick toggles into Drawer -> Input Controls (LLSubInput)
        appendDrawerControls(activity)
    }

    fun onResume() {
        socPerf?.setForeground(true)
        shellController?.refreshThemeFromPrefs()
    }

    fun onPause() {
        socPerf?.setForeground(false)
    }

    fun onDestroy() {
        Camera2WebcamService.stopWebcam(activity)
        shellController?.stop()
        networkShare?.stop()
        npuBridge?.stop()
        socPerf?.stop()
        bgExecutor.shutdownNow()
    }

    fun launchImportFilesPicker() {
        importFilesLauncher.launch(arrayOf("*/*"))
    }

    fun launchWallpaperPicker() {
        wallpaperPickerLauncher.launch(
            PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
        )
    }

    private fun requestWebcamSelection(selection: Camera2WebcamService.CameraSelection) {
        if (selection == Camera2WebcamService.CameraSelection.OFF) {
            Camera2WebcamService.stopWebcam(activity)
            return
        }
        val granted = ContextCompat.checkSelfPermission(activity, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED
        if (granted) {
            startWebcamService(selection)
        } else {
            pendingWebcamSelection = selection
            cameraPermissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    private fun startWebcamService(selection: Camera2WebcamService.CameraSelection) {
        val fs = imageFs ?: return
        val sockPath = fs.rootDir.absolutePath + UnixSocketConfig.WEBCAM_BRIDGE_PATH
        Camera2WebcamService.startWebcam(activity, selection, sockPath)
    }

    private fun appendDrawerControls(ctx: Context) {
        val subInput = activity.findViewById<LinearLayout>(R.id.LLSubInput) ?: return
        if (subInput.findViewWithTag<android.view.View>("win11_drawer_controls") != null) return

        val containerBox = LinearLayout(ctx).apply {
            tag = "win11_drawer_controls"
            orientation = LinearLayout.VERTICAL
            setPadding(12, 12, 12, 12)
        }

        // Touch-First Direct Mode toggle (default ON)
        val touchRow = createDrawerSwitchRow(
            ctx,
            label = "Touch-First Direct Input",
            checked = prefs.getBoolean("touchscreen_toggle", true)
        ) { isChecked ->
            prefs.edit().putBoolean("touchscreen_toggle", isChecked).apply()
        }
        containerBox.addView(touchRow)

        // Show / Auto-Hide Windows 11 Taskbar toggle
        val taskbarRow = createDrawerSwitchRow(
            ctx,
            label = "Windows 11 Taskbar",
            checked = shellController?.uiState?.value?.shellVisible ?: true
        ) { isChecked ->
            shellController?.setShellVisible(isChecked)
        }
        containerBox.addView(taskbarRow)

        // Import Files (SAF -> Wine Desktop)
        containerBox.addView(createDrawerActionButton(ctx, "Import Android Files to Desktop") {
            drawerLayout?.closeDrawers()
            launchImportFilesPicker()
        })

        // Custom Wallpaper (Android Photo Picker)
        containerBox.addView(createDrawerActionButton(ctx, "Choose Custom Wallpaper") {
            drawerLayout?.closeDrawers()
            launchWallpaperPicker()
        })

        subInput.addView(containerBox)
    }

    private fun createDrawerSwitchRow(
        ctx: Context,
        label: String,
        checked: Boolean,
        onToggle: (Boolean) -> Unit
    ): LinearLayout {
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(4, 10, 4, 10)
            val tv = TextView(ctx).apply {
                text = label
                textSize = 13f
                setTextColor(Color.WHITE)
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val sw = Switch(ctx).apply {
                isChecked = checked
                setOnCheckedChangeListener { _, v -> onToggle(v) }
            }
            addView(tv)
            addView(sw)
        }
    }

    private fun createDrawerActionButton(
        ctx: Context,
        label: String,
        onClick: () -> Unit
    ): TextView {
        return TextView(ctx).apply {
            text = label
            textSize = 13f
            setTextColor(Color.parseColor("#C4B5FD"))
            setPadding(8, 16, 8, 16)
            minHeight = (48 * ctx.resources.displayMetrics.density).toInt()
            gravity = Gravity.CENTER_VERTICAL
            setOnClickListener { onClick() }
        }
    }
}
