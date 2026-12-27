package com.example

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import android.net.http.SslError
import android.os.Build
import android.os.Bundle
import android.os.Message
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.SslErrorHandler
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.example.databinding.ActivityMainBinding
import com.example.databinding.DialogAdminPinBinding
import com.example.databinding.DialogAdminSettingsBinding
import com.example.databinding.DialogChangePinBinding
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var prefs: ExamPreferences
    private val apiClient = ExamApiClient()

    private var currentBaseUrl: String = ExamPreferences.DEFAULT_BASE_URL
    private var currentPageUrl: String? = null

    private var isExamPage: Boolean = false
    private var isExitPage: Boolean = false
    private var isLoginPage: Boolean = true
    private var jsExamLocked: Boolean = false
    private var lockTaskAttemptedForSession: Boolean = false
    private var exitDialogShown: Boolean = false

    private var hasMainFrameError: Boolean = false
    private var initialLoadCompleted: Boolean = false

    private var violationCount: Int = 0
    private var isViolationLocked: Boolean = false
    private var lockedByServer: Boolean = false
    private var pendingViolationLock: Boolean = false
    private var pendingViolationWarning: Boolean = false
    private var isLaunchingSystemChooser: Boolean = false
    private var isEmergencyExiting: Boolean = false
    private var isAdminDialogOpen: Boolean = false
    private var activeWarningDialog: AlertDialog? = null

    private var statusPollingJob: Job? = null

    // Video / iframe fullscreen support
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    // File upload support (Google Form / Microsoft Forms / Quizizz)
    private var filePathCallback: ValueCallback<Array<Uri>>? = null
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        isLaunchingSystemChooser = false
        val uris = extractChooserUris(result.resultCode, result.data)
        filePathCallback?.onReceiveValue(uris)
        filePathCallback = null
    }

    // Hidden 5-tap admin hotspot tracking
    private var adminTapCount: Int = 0
    private var lastAdminTapTime: Long = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Layar selalu menyala; FLAG_SECURE diaktifkan otomatis saat mode ujian aktif
        // agar tampilan awal/login tetap terlihat di preview emulator maupun proyektor teknisi.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        configureEdgeToEdgeAndCutout()

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        prefs = ExamPreferences(this)
        currentBaseUrl = prefs.getBaseUrl()
        violationCount = prefs.getViolationCount()
        isViolationLocked = prefs.isViolationLocked()
        lockedByServer = prefs.isLockedByServer()

        setupWindowInsets()
        setupSwipeRefresh()
        setupButtonsAndHotspot()
        setupBackPressBlocker()
        configureWebView()

        loadEntryScreen()
        if (!prefs.isPlaceholderUrl(currentBaseUrl) && isViolationLocked) {
            showViolationLockScreen(byServer = lockedByServer)
        }
    }

    private fun configureEdgeToEdgeAndCutout() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
    }

    private fun setupWindowInsets() {
        ViewCompat.setOnApplyWindowInsetsListener(binding.rootContainer) { _, insets ->
            val systemBars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            )
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())
            if (isExamLockedEffective()) {
                // Mode ujian fullscreen: konten tetap aman dari notch saat keyboard terbuka
                val bottomInset = maxOf(0, imeInsets.bottom)
                binding.contentContainer.setPadding(0, 0, 0, bottomInset)
            } else {
                // Mode normal (login / error / setup): aman dari notch, status bar, nav bar, keyboard
                val bottomInset = maxOf(systemBars.bottom, imeInsets.bottom)
                binding.contentContainer.setPadding(
                    systemBars.left,
                    systemBars.top,
                    systemBars.right,
                    bottomInset
                )
            }
            insets
        }
    }

    private fun setupSwipeRefresh() {
        binding.swipeRefreshLayout.setColorSchemeResources(
            R.color.sparta_navy,
            R.color.sparta_teal
        )
        binding.swipeRefreshLayout.isEnabled = true
        binding.swipeRefreshLayout.setOnChildScrollUpCallback { _, _ ->
            !isLoginPage || isExamLockedEffective() || binding.webView.scrollY > 0
        }
        binding.swipeRefreshLayout.setOnRefreshListener {
            if (!isExamLockedEffective() && isLoginPage) {
                hasMainFrameError = false
                binding.errorOverlay.isVisible = false
                binding.webView.reload()
            } else {
                binding.swipeRefreshLayout.isRefreshing = false
            }
        }
    }

    private fun setupButtonsAndHotspot() {
        binding.btnRetry.setOnClickListener {
            reloadServerHome()
        }
        binding.btnErrorSettings.setOnClickListener {
            showAdminPinDialog()
        }
        binding.btnSetupServer.setOnClickListener {
            showAdminPinDialog()
        }
        binding.btnCheckUnlockStatus.setOnClickListener {
            checkServerStatusManually()
        }
        binding.btnViolationAdminUnlock.setOnClickListener {
            showAdminPinDialog()
        }
        binding.adminHotspot.setOnClickListener {
            val now = SystemClock.elapsedRealtime()
            if (now - lastAdminTapTime > ADMIN_TAP_WINDOW_MS) {
                adminTapCount = 0
            }
            lastAdminTapTime = now
            adminTapCount++
            if (adminTapCount >= ADMIN_TAP_THRESHOLD) {
                adminTapCount = 0
                showAdminPinDialog()
            }
        }
    }

    private fun setupBackPressBlocker() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    hideCustomVideoView()
                    return
                }
                if (isExamLockedEffective()) {
                    Toast.makeText(
                        this@MainActivity,
                        getString(R.string.exam_back_blocked_toast),
                        Toast.LENGTH_SHORT
                    ).show()
                    return
                }
                if (binding.webView.isVisible && binding.webView.canGoBack() &&
                    !binding.errorOverlay.isVisible && !binding.setupOverlay.isVisible
                ) {
                    binding.webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                    isEnabled = true
                }
            }
        })
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView() {
        val webView = binding.webView
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        with(webView.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            @Suppress("DEPRECATION")
            databaseEnabled = true
            javaScriptCanOpenWindowsAutomatically = true
            setSupportMultipleWindows(true)

            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = false
            displayZoomControls = false
            setSupportZoom(false)

            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            cacheMode = WebSettings.LOAD_DEFAULT
            mediaPlaybackRequiresUserGesture = false

            // Pengamanan file access sambil tetap mengizinkan picker upload file
            allowFileAccess = false
            allowContentAccess = true
            @Suppress("DEPRECATION")
            allowFileAccessFromFileURLs = false
            @Suppress("DEPRECATION")
            allowUniversalAccessFromFileURLs = false

            // Append penanda ringan agar server dapat mengenali aplikasi jika diperlukan
            userAgentString = "$userAgentString SpartaExamAndroid/1.0"
        }

        webView.addJavascriptInterface(SpartaAndroidBridge(), JS_BRIDGE_NAME)
        webView.webViewClient = ExamWebViewClient()
        webView.webChromeClient = ExamWebChromeClient()
    }

    private fun loadEntryScreen() {
        if (prefs.isPlaceholderUrl(currentBaseUrl)) {
            stopStatusPolling()
            applyExamSecurityFlags()
            applyNormalSystemBars()
            binding.loadingOverlay.isVisible = false
            binding.errorOverlay.isVisible = false
            binding.swipeRefreshLayout.isVisible = false
            binding.setupOverlay.isVisible = true
            return
        }

        binding.setupOverlay.isVisible = false
        binding.errorOverlay.isVisible = false
        binding.swipeRefreshLayout.isVisible = true
        binding.loadingOverlay.isVisible = !initialLoadCompleted
        hasMainFrameError = false

        val normalized = ExamPreferences.normalizeBaseUrl(currentBaseUrl)
        currentBaseUrl = normalized
        binding.webView.loadUrl(normalized)
    }

    private fun reloadServerHome() {
        hasMainFrameError = false
        exitDialogShown = false
        binding.errorOverlay.isVisible = false
        binding.setupOverlay.isVisible = false
        binding.swipeRefreshLayout.isVisible = true
        binding.loadingOverlay.isVisible = true

        if (prefs.isPlaceholderUrl(currentBaseUrl)) {
            loadEntryScreen()
            return
        }
        val target = currentPageUrl?.takeIf {
            ExamPreferences.isSameOriginAsServer(it, currentBaseUrl)
        } ?: ExamPreferences.normalizeBaseUrl(currentBaseUrl)
        binding.webView.loadUrl(target)
    }

    private fun isExamLockedEffective(): Boolean = isExamPage || jsExamLocked || isViolationLocked

    private fun updateExamStateForUrl(url: String?) {
        currentPageUrl = url
        val sameOrigin = ExamPreferences.isSameOriginAsServer(url, currentBaseUrl)
        val lowerPath = url?.let { Uri.parse(it).path?.lowercase(Locale.ROOT).orEmpty() }.orEmpty()

        val wasExitPage = isExitPage
        val wasLocked = isExamLockedEffective()

        val onPetunjuk = sameOrigin && lowerPath.contains(PATH_PETUNJUK)
        val onUjian = sameOrigin && lowerPath.contains(PATH_UJIAN)
        val onKeluar = sameOrigin && lowerPath.contains(PATH_KELUAR)
        val basePath = Uri.parse(ExamPreferences.normalizeBaseUrl(currentBaseUrl))
            .path?.lowercase(Locale.ROOT)?.trimEnd('/').orEmpty()
        val trimmedPath = lowerPath.trimEnd('/')
        val onIndex = sameOrigin && (
            trimmedPath.isEmpty() ||
                trimmedPath == basePath ||
                lowerPath.endsWith(PATH_INDEX) ||
                lowerPath.endsWith("/sparta-browser/") ||
                lowerPath.endsWith("/sparta-browser")
            )

        isExamPage = onPetunjuk || onUjian || onKeluar
        isExitPage = onKeluar
        isLoginPage = (!isExamPage && !jsExamLocked) && (onIndex || sameOrigin)

        // Reset session lock flag jika peserta sudah kembali ke halaman login (bukan sedang terkunci)
        if (!isExamPage && !jsExamLocked && !isViolationLocked && onIndex) {
            lockTaskAttemptedForSession = false
            exitDialogShown = false
            violationCount = 0
            prefs.clearViolationState()
        }

        // Pull-to-refresh hanya aktif di halaman login
        binding.swipeRefreshLayout.isEnabled = isLoginPage && !isExamLockedEffective()
        if (!binding.swipeRefreshLayout.isEnabled) {
            binding.swipeRefreshLayout.isRefreshing = false
        }

        // Immersive fullscreen, FLAG_SECURE & Screen Pinning
        applyExamSecurityFlags()
        val shouldLock = isExamLockedEffective()
        if (shouldLock) {
            applyImmersiveStickyMode()
            if ((onPetunjuk || onUjian || jsExamLocked || isViolationLocked) &&
                !lockTaskAttemptedForSession
            ) {
                startLockTaskSafely()
            }
        } else if (wasLocked) {
            applyNormalSystemBars()
        }

        // Polling status setiap 5 detik saat di peserta/keluar.php atau saat sesi terkunci
        if (shouldPollServerStatus()) {
            startStatusPolling()
        } else if (!isExitPage && wasExitPage && !isViolationLocked) {
            stopStatusPolling()
        }
    }

    private fun shouldPollServerStatus(): Boolean {
        return !prefs.isPlaceholderUrl(currentBaseUrl) &&
            !exitDialogShown &&
            (isExitPage || isViolationLocked)
    }

    private fun applyExamSecurityFlags() {
        if (isExamLockedEffective()) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    private fun applyImmersiveStickyMode() {
        val controller = WindowCompat.getInsetsController(window, binding.rootContainer)
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun applyNormalSystemBars() {
        val controller = WindowCompat.getInsetsController(window, binding.rootContainer)
        controller.show(WindowInsetsCompat.Type.systemBars())
        controller.isAppearanceLightStatusBars = false
        controller.isAppearanceLightNavigationBars = false
        ViewCompat.requestApplyInsets(binding.rootContainer)
    }

    private fun startLockTaskSafely() {
        lockTaskAttemptedForSession = true
        if (isInLockTaskMode()) return
        try {
            startLockTask()
        } catch (_: Exception) {
            // Sebagian perangkat/launcher kustom dapat menolak pin tanpa dukungan sistem
        }
    }

    private fun stopLockTaskSafely() {
        if (!isInLockTaskMode()) return
        try {
            stopLockTask()
        } catch (_: Exception) {
            // Aman diabaikan bila task sudah tidak di-pin
        }
    }

    private fun isInLockTaskMode(): Boolean {
        val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
        return am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
    }

    private fun getServerCookie(): String? {
        val cm = CookieManager.getInstance()
        val pageCookie = currentPageUrl
            ?.takeIf { ExamPreferences.isSameOriginAsServer(it, currentBaseUrl) }
            ?.let { cm.getCookie(it) }
        return if (!pageCookie.isNullOrBlank()) pageCookie else cm.getCookie(currentBaseUrl)
    }

    private fun startStatusPolling() {
        if (statusPollingJob?.isActive == true || !shouldPollServerStatus()) return
        statusPollingJob = lifecycleScope.launch {
            while (isActive && shouldPollServerStatus()) {
                val cookie = getServerCookie()
                val status = apiClient.fetchExamStatus(currentBaseUrl, cookie)
                if (status != null) {
                    applyServerStatusResponse(status, manualCheck = false)
                    if (!shouldPollServerStatus()) break
                }
                delay(POLL_INTERVAL_MS)
            }
        }
    }

    private fun checkServerStatusManually() {
        if (prefs.isPlaceholderUrl(currentBaseUrl)) return
        binding.btnCheckUnlockStatus.isEnabled = false
        binding.tvViolationLockStatus.text = getString(R.string.violation_lock_checking)
        lifecycleScope.launch {
            val cookie = getServerCookie()
            val status = apiClient.fetchExamStatus(currentBaseUrl, cookie)
            binding.btnCheckUnlockStatus.isEnabled = true
            if (status == null) {
                binding.tvViolationLockStatus.text = getString(R.string.violation_lock_still_locked)
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.error_title),
                    Toast.LENGTH_SHORT
                ).show()
                return@launch
            }
            val unlocked = applyServerStatusResponse(status, manualCheck = true)
            if (!unlocked && isViolationLocked) {
                binding.tvViolationLockStatus.text = getString(R.string.violation_lock_still_locked)
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.violation_lock_still_locked),
                    Toast.LENGTH_SHORT
                ).show()
            }
        }
    }

    private fun applyServerStatusResponse(
        status: ExamStatusResponse,
        manualCheck: Boolean
    ): Boolean {
        val serverCount = status.violationCount
        if (serverCount != null && serverCount > violationCount) {
            violationCount = serverCount
            prefs.setViolationCount(violationCount)
            if (isViolationLocked) updateViolationLockMessage()
        }

        if (status.exitUnlocked && status.status == "exited") {
            handleExitUnlockedBySupervisor()
            return true
        }

        if (isViolationLocked) {
            if (status.hasExplicitLockState && !status.isLocked) {
                unlockViolationSession(fromServer = true)
                return true
            }
            if (manualCheck) {
                binding.tvViolationLockStatus.text = getString(R.string.violation_lock_waiting)
            }
        } else if (status.isLocked && (isExamPage || jsExamLocked)) {
            engageViolationLock(byServer = true)
        }
        return false
    }

    private fun stopStatusPolling() {
        statusPollingJob?.cancel()
        statusPollingJob = null
    }

    private fun engageViolationLock(byServer: Boolean) {
        isViolationLocked = true
        lockedByServer = byServer
        prefs.setViolationLocked(true, byServer = byServer)
        pendingViolationWarning = false
        activeWarningDialog?.dismiss()
        activeWarningDialog = null
        showViolationLockScreen(byServer = byServer)
    }

    private fun showViolationLockScreen(byServer: Boolean) {
        if (isFinishing || isDestroyed) return
        isViolationLocked = true
        lockedByServer = byServer
        updateViolationLockMessage()
        binding.tvViolationLockStatus.text = getString(R.string.violation_lock_waiting)
        binding.violationLockOverlay.isVisible = true
        binding.swipeRefreshLayout.isEnabled = false
        binding.swipeRefreshLayout.isRefreshing = false
        applyExamSecurityFlags()
        applyImmersiveStickyMode()
        if (!lockTaskAttemptedForSession) {
            startLockTaskSafely()
        }
        startStatusPolling()
    }

    private fun updateViolationLockMessage() {
        binding.tvViolationLockMessage.text = if (lockedByServer) {
            getString(R.string.violation_lock_server_reason, violationCount)
        } else {
            getString(
                R.string.violation_lock_message,
                violationCount,
                prefs.getMaxViolations()
            )
        }
    }

    private fun unlockViolationSession(fromServer: Boolean) {
        isViolationLocked = false
        lockedByServer = false
        pendingViolationLock = false
        pendingViolationWarning = false
        violationCount = 0
        prefs.clearViolationState()
        binding.violationLockOverlay.isVisible = false
        applyExamSecurityFlags()
        if (isExamPage || jsExamLocked) {
            applyImmersiveStickyMode()
        } else {
            applyNormalSystemBars()
            binding.swipeRefreshLayout.isEnabled = isLoginPage
        }
        if (!isExitPage) {
            stopStatusPolling()
        }
        val toastRes = if (fromServer) {
            R.string.violation_lock_unlocked_toast
        } else {
            R.string.admin_unlock_session_done
        }
        Toast.makeText(this, toastRes, Toast.LENGTH_SHORT).show()
    }

    private fun handleExitUnlockedBySupervisor() {
        if (exitDialogShown || isFinishing || isDestroyed) return
        exitDialogShown = true
        stopStatusPolling()
        jsExamLocked = false
        isExamPage = false
        isExitPage = false
        isViolationLocked = false
        lockedByServer = false
        pendingViolationLock = false
        pendingViolationWarning = false
        violationCount = 0
        prefs.clearViolationState()
        lockTaskAttemptedForSession = false
        binding.violationLockOverlay.isVisible = false
        stopLockTaskSafely()
        applyExamSecurityFlags()
        applyNormalSystemBars()
        binding.swipeRefreshLayout.isEnabled = true

        MaterialAlertDialogBuilder(this, R.style.Theme_SpartaExam_Dialog)
            .setTitle(R.string.exam_exit_unlocked_title)
            .setMessage(R.string.exam_exit_unlocked_message)
            .setCancelable(false)
            .setPositiveButton(R.string.action_back_to_login) { _, _ ->
                returnToLoginPage()
            }
            .setNegativeButton(R.string.action_close_app) { _, _ ->
                closeAppSafely()
            }
            .show()
    }

    private fun returnToLoginPage() {
        jsExamLocked = false
        isExamPage = false
        isExitPage = false
        isViolationLocked = false
        lockedByServer = false
        pendingViolationLock = false
        pendingViolationWarning = false
        lockTaskAttemptedForSession = false
        exitDialogShown = false
        violationCount = 0
        prefs.clearViolationState()
        stopStatusPolling()
        stopLockTaskSafely()
        applyExamSecurityFlags()
        applyNormalSystemBars()
        binding.violationLockOverlay.isVisible = false
        binding.errorOverlay.isVisible = false
        binding.setupOverlay.isVisible = false
        binding.swipeRefreshLayout.isVisible = true
        binding.swipeRefreshLayout.isEnabled = true
        binding.webView.clearHistory()
        binding.webView.loadUrl(ExamPreferences.normalizeBaseUrl(currentBaseUrl))
    }

    private fun closeAppSafely() {
        isEmergencyExiting = true
        stopStatusPolling()
        stopLockTaskSafely()
        CookieManager.getInstance().flush()
        finishAndRemoveTask()
    }

    private fun showAdminPinDialog() {
        if (isAdminDialogOpen || isFinishing || isDestroyed) return
        isAdminDialogOpen = true

        val pinBinding = DialogAdminPinBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_SpartaExam_Dialog)
            .setTitle(R.string.admin_pin_title)
            .setView(pinBinding.root)
            .setPositiveButton(R.string.action_verify, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        dialog.setOnDismissListener {
            isAdminDialogOpen = false
            if (isExamLockedEffective()) applyImmersiveStickyMode()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val input = pinBinding.etPin.text?.toString()?.trim().orEmpty()
                if (prefs.verifyAdminPin(input)) {
                    pinBinding.tilPin.error = null
                    dialog.dismiss()
                    showAdminSettingsDialog()
                } else {
                    pinBinding.tilPin.error = getString(R.string.admin_pin_wrong)
                    pinBinding.etPin.selectAll()
                }
            }
        }
        dialog.show()
    }

    private fun showAdminSettingsDialog() {
        if (isFinishing || isDestroyed) return
        isAdminDialogOpen = true

        val settingsBinding = DialogAdminSettingsBinding.inflate(layoutInflater)
        settingsBinding.etServerUrl.setText(currentBaseUrl)
        settingsBinding.etMaxViolations.setText(prefs.getMaxViolations().toString())
        settingsBinding.btnUnlockSession.isVisible = isViolationLocked || violationCount > 0

        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_SpartaExam_Dialog)
            .setTitle(R.string.admin_settings_title)
            .setView(settingsBinding.root)
            .setPositiveButton(R.string.action_save_reload, null)
            .setNegativeButton(R.string.action_cancel, null)
            .setNeutralButton(R.string.action_emergency_exit) { _, _ ->
                showEmergencyExitConfirmation()
            }
            .create()

        settingsBinding.btnUnlockSession.setOnClickListener {
            unlockViolationSession(fromServer = false)
            settingsBinding.btnUnlockSession.isVisible = false
            dialog.dismiss()
        }

        settingsBinding.btnChangePin.setOnClickListener {
            dialog.dismiss()
            showChangePinDialog()
        }

        dialog.setOnDismissListener {
            isAdminDialogOpen = false
            if (isExamLockedEffective()) applyImmersiveStickyMode()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val rawUrl = settingsBinding.etServerUrl.text?.toString()?.trim().orEmpty()
                if (!ExamPreferences.isValidHttpUrl(rawUrl)) {
                    settingsBinding.tilServerUrl.error = getString(R.string.admin_url_invalid)
                    return@setOnClickListener
                }
                val maxViolationsRaw = settingsBinding.etMaxViolations.text?.toString()?.trim().orEmpty()
                val parsedMax = maxViolationsRaw.toIntOrNull()
                if (parsedMax == null || parsedMax !in ExamPreferences.MIN_VIOLATIONS..ExamPreferences.MAX_VIOLATIONS_LIMIT) {
                    settingsBinding.tilServerUrl.error = null
                    settingsBinding.tilMaxViolations.error = getString(R.string.admin_max_violations_invalid)
                    return@setOnClickListener
                }
                settingsBinding.tilServerUrl.error = null
                settingsBinding.tilMaxViolations.error = null
                val previousUrl = currentBaseUrl
                prefs.setMaxViolations(parsedMax)
                currentBaseUrl = prefs.setBaseUrl(rawUrl)
                Toast.makeText(this, R.string.admin_url_saved, Toast.LENGTH_SHORT).show()
                dialog.dismiss()
                if (previousUrl != currentBaseUrl) {
                    returnToLoginPage()
                } else if (isViolationLocked) {
                    updateViolationLockMessage()
                }
            }
        }
        dialog.show()
    }

    private fun showChangePinDialog() {
        if (isFinishing || isDestroyed) return
        isAdminDialogOpen = true

        val changeBinding = DialogChangePinBinding.inflate(layoutInflater)
        val dialog = MaterialAlertDialogBuilder(this, R.style.Theme_SpartaExam_Dialog)
            .setTitle(R.string.admin_pin_change_title)
            .setView(changeBinding.root)
            .setPositiveButton(R.string.action_save_reload, null)
            .setNegativeButton(R.string.action_cancel, null)
            .create()

        dialog.setOnDismissListener {
            isAdminDialogOpen = false
            if (isExamLockedEffective()) applyImmersiveStickyMode()
        }
        dialog.setOnShowListener {
            dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val newPin = changeBinding.etNewPin.text?.toString()?.trim().orEmpty()
                val confirm = changeBinding.etConfirmPin.text?.toString()?.trim().orEmpty()
                when {
                    newPin.length < 4 -> {
                        changeBinding.tilNewPin.error = getString(R.string.admin_pin_too_short)
                    }
                    newPin != confirm -> {
                        changeBinding.tilNewPin.error = null
                        changeBinding.tilConfirmPin.error = getString(R.string.admin_pin_mismatch)
                    }
                    else -> {
                        changeBinding.tilNewPin.error = null
                        changeBinding.tilConfirmPin.error = null
                        prefs.setAdminPin(newPin)
                        Toast.makeText(this, R.string.admin_pin_changed, Toast.LENGTH_SHORT).show()
                        dialog.dismiss()
                    }
                }
            }
        }
        dialog.show()
    }

    private fun showEmergencyExitConfirmation() {
        MaterialAlertDialogBuilder(this, R.style.Theme_SpartaExam_Dialog)
            .setTitle(R.string.admin_emergency_confirm_title)
            .setMessage(R.string.admin_emergency_confirm_message)
            .setPositiveButton(R.string.action_close_app) { _, _ ->
                closeAppSafely()
            }
            .setNegativeButton(R.string.action_cancel, null)
            .show()
    }

    private fun showViolationWarningDialog() {
        if (activeWarningDialog?.isShowing == true || isFinishing || isDestroyed) return
        activeWarningDialog = MaterialAlertDialogBuilder(this, R.style.Theme_SpartaExam_Dialog)
            .setTitle(R.string.exam_pause_warning_title)
            .setMessage(getString(R.string.exam_pause_warning_message, violationCount))
            .setCancelable(false)
            .setPositiveButton(R.string.exam_pause_warning_button) { _, _ ->
                activeWarningDialog = null
                if (isExamLockedEffective()) applyImmersiveStickyMode()
            }
            .show()
    }

    private fun showFriendlyErrorScreen() {
        hasMainFrameError = true
        binding.loadingOverlay.isVisible = false
        binding.swipeRefreshLayout.isRefreshing = false
        binding.setupOverlay.isVisible = false
        if (isViolationLocked) {
            // Jangan izinkan mode pesawat/error jaringan menutupi layar kunci pelanggaran
            binding.errorOverlay.isVisible = false
            binding.violationLockOverlay.isVisible = true
            applyExamSecurityFlags()
            applyImmersiveStickyMode()
            return
        }
        binding.errorOverlay.isVisible = true
        binding.swipeRefreshLayout.isVisible = false
        applyExamSecurityFlags()
        applyNormalSystemBars()
    }

    private fun hideCustomVideoView() {
        val view = customView ?: return
        binding.fullscreenContainer.removeView(view)
        binding.fullscreenContainer.isVisible = false
        binding.contentContainer.isVisible = true
        customViewCallback?.onCustomViewHidden()
        customView = null
        customViewCallback = null
        if (isExamLockedEffective()) applyImmersiveStickyMode() else applyNormalSystemBars()
    }

    private fun extractChooserUris(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != RESULT_OK || data == null) return null
        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            return Array(clipData.itemCount) { i -> clipData.getItemAt(i).uri }
        }
        val singleUri = data.data
        return if (singleUri != null) arrayOf(singleUri) else null
    }

    override fun onPause() {
        super.onPause()
        CookieManager.getInstance().flush()
        if ((isExamPage || jsExamLocked) && !isViolationLocked &&
            !isLaunchingSystemChooser && !isEmergencyExiting &&
            !isFinishing && !isAdminDialogOpen && !exitDialogShown
        ) {
            violationCount++
            prefs.setViolationCount(violationCount)
            val maxViolations = prefs.getMaxViolations()
            val shouldLockLocally = violationCount >= maxViolations
            if (shouldLockLocally) {
                isViolationLocked = true
                lockedByServer = false
                prefs.setViolationLocked(true, byServer = false)
                pendingViolationLock = true
                pendingViolationWarning = false
            } else {
                pendingViolationWarning = true
            }

            val cookie = getServerCookie()
            val page = currentPageUrl
            val count = violationCount
            lifecycleScope.launch {
                val serverResp = apiClient.reportViolation(
                    baseUrl = currentBaseUrl,
                    cookieHeader = cookie,
                    reason = "Aplikasi kehilangan fokus saat halaman ujian aktif",
                    violationCount = count,
                    maxViolations = maxViolations,
                    locallyLocked = shouldLockLocally,
                    currentPage = page
                )
                if (serverResp != null) {
                    val serverCount = serverResp.violationCount
                    if (serverCount != null && serverCount > violationCount) {
                        violationCount = serverCount
                        prefs.setViolationCount(violationCount)
                    }
                    if (serverResp.isLocked && !exitDialogShown) {
                        engageViolationLock(byServer = true)
                    }
                }
            }
        }
        binding.webView.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.webView.onResume()
        if (isExamLockedEffective()) {
            applyExamSecurityFlags()
            applyImmersiveStickyMode()
        }
        if ((pendingViolationLock || isViolationLocked) && !exitDialogShown) {
            pendingViolationLock = false
            showViolationLockScreen(byServer = lockedByServer)
        } else if (pendingViolationWarning && (isExamPage || jsExamLocked) && !exitDialogShown) {
            pendingViolationWarning = false
            showViolationWarningDialog()
        }
        if (shouldPollServerStatus()) {
            startStatusPolling()
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && isExamLockedEffective()) {
            applyImmersiveStickyMode()
        }
    }

    override fun onDestroy() {
        stopStatusPolling()
        activeWarningDialog?.dismiss()
        activeWarningDialog = null
        filePathCallback?.onReceiveValue(null)
        filePathCallback = null
        binding.webView.apply {
            removeJavascriptInterface(JS_BRIDGE_NAME)
            stopLoading()
            destroy()
        }
        super.onDestroy()
    }

    private inner class SpartaAndroidBridge {

        @JavascriptInterface
        fun setExamLocked(locked: Boolean) {
            runOnUiThread {
                val trusted = ExamPreferences.isSameOriginAsServer(currentPageUrl, currentBaseUrl)
                if (!locked && !trusted) return@runOnUiThread

                jsExamLocked = locked
                applyExamSecurityFlags()
                if (locked) {
                    exitDialogShown = false
                    binding.swipeRefreshLayout.isEnabled = false
                    binding.swipeRefreshLayout.isRefreshing = false
                    applyImmersiveStickyMode()
                    if (!lockTaskAttemptedForSession) {
                        startLockTaskSafely()
                    }
                } else {
                    lockTaskAttemptedForSession = false
                    stopLockTaskSafely()
                    if (!isExamPage) {
                        applyNormalSystemBars()
                        binding.swipeRefreshLayout.isEnabled = isLoginPage
                    }
                }
            }
        }

        @JavascriptInterface
        fun exitExamApp() {
            runOnUiThread {
                val trusted = ExamPreferences.isSameOriginAsServer(currentPageUrl, currentBaseUrl)
                if (!trusted) return@runOnUiThread
                closeAppSafely()
            }
        }

        @JavascriptInterface
        fun isAndroidApp(): Boolean = true

        @JavascriptInterface
        fun getViolationCount(): Int = violationCount

        @JavascriptInterface
        fun isExamViolationLocked(): Boolean = isViolationLocked
    }

    private inner class ExamWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            return handleUrlOverride(request.url)
        }

        @Suppress("DEPRECATION")
        override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean {
            return handleUrlOverride(Uri.parse(url))
        }

        private fun handleUrlOverride(uri: Uri?): Boolean {
            val scheme = uri?.scheme?.lowercase(Locale.ROOT) ?: return true
            return when (scheme) {
                "http", "https" -> false // Tetap muat di dalam WebView (tidak lempar ke Chrome)
                else -> true // Blokir intent/javascript/skema eksternal saat mode ujian
            }
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            super.onPageStarted(view, url, favicon)
            hasMainFrameError = false
            updateExamStateForUrl(url)
            binding.progressBar.isVisible = true
        }

        override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
            super.doUpdateVisitedHistory(view, url, isReload)
            updateExamStateForUrl(url)
        }

        override fun onPageFinished(view: WebView, url: String?) {
            super.onPageFinished(view, url)
            initialLoadCompleted = true
            binding.loadingOverlay.isVisible = false
            binding.swipeRefreshLayout.isRefreshing = false
            binding.progressBar.isVisible = false
            CookieManager.getInstance().flush()
            if (!hasMainFrameError) {
                binding.errorOverlay.isVisible = false
                binding.swipeRefreshLayout.isVisible = true
                updateExamStateForUrl(url)
            }
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            super.onReceivedError(view, request, error)
            if (request.isForMainFrame) {
                showFriendlyErrorScreen()
            }
        }

        override fun onReceivedHttpError(
            view: WebView,
            request: WebResourceRequest,
            errorResponse: WebResourceResponse
        ) {
            super.onReceivedHttpError(view, request, errorResponse)
            if (request.isForMainFrame && errorResponse.statusCode >= 500) {
                showFriendlyErrorScreen()
            }
        }

        override fun onReceivedSslError(
            view: WebView,
            handler: SslErrorHandler,
            error: SslError
        ) {
            handler.cancel()
            if (!isFinishing && !isDestroyed) {
                MaterialAlertDialogBuilder(this@MainActivity, R.style.Theme_SpartaExam_Dialog)
                    .setTitle(R.string.ssl_error_title)
                    .setMessage(R.string.ssl_error_message)
                    .setPositiveButton(R.string.ssl_error_close, null)
                    .show()
            }
        }
    }

    private inner class ExamWebChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            super.onProgressChanged(view, newProgress)
            if (newProgress in 1..99) {
                binding.progressBar.isVisible = true
                binding.progressBar.progress = newProgress
            } else {
                binding.progressBar.isVisible = false
            }
        }

        override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
            if (customView != null) {
                callback?.onCustomViewHidden()
                return
            }
            customView = view
            customViewCallback = callback
            binding.contentContainer.isVisible = false
            binding.fullscreenContainer.addView(
                view,
                ViewGroup.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            binding.fullscreenContainer.isVisible = true
            applyImmersiveStickyMode()
        }

        override fun onHideCustomView() {
            hideCustomVideoView()
        }

        override fun onCreateWindow(
            view: WebView?,
            isDialog: Boolean,
            isUserGesture: Boolean,
            resultMsg: Message?
        ): Boolean {
            val transport = resultMsg?.obj as? WebView.WebViewTransport ?: return false
            val tempWebView = WebView(this@MainActivity)
            tempWebView.webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(
                    innerView: WebView,
                    request: WebResourceRequest
                ): Boolean {
                    val uri = request.url
                    val scheme = uri.scheme?.lowercase(Locale.ROOT)
                    if (scheme == "http" || scheme == "https") {
                        binding.webView.loadUrl(uri.toString())
                    }
                    binding.webView.post { innerView.destroy() }
                    return true
                }
            }
            transport.webView = tempWebView
            resultMsg.sendToTarget()
            return true
        }

        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            this@MainActivity.filePathCallback?.onReceiveValue(null)
            this@MainActivity.filePathCallback = filePathCallback

            val acceptTypes = fileChooserParams?.acceptTypes
                ?.filter { !it.isNullOrBlank() }
                ?.toTypedArray()
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                if (acceptTypes != null && acceptTypes.size == 1) {
                    type = acceptTypes[0]
                } else {
                    type = "*/*"
                    if (!acceptTypes.isNullOrEmpty()) {
                        putExtra(Intent.EXTRA_MIME_TYPES, acceptTypes)
                    }
                }
                if (fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE) {
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
                }
            }

            return try {
                isLaunchingSystemChooser = true
                fileChooserLauncher.launch(
                    Intent.createChooser(intent, getString(R.string.file_chooser_title))
                )
                true
            } catch (_: ActivityNotFoundException) {
                isLaunchingSystemChooser = false
                this@MainActivity.filePathCallback = null
                Toast.makeText(
                    this@MainActivity,
                    getString(R.string.file_chooser_error),
                    Toast.LENGTH_SHORT
                ).show()
                false
            }
        }
    }

    companion object {
        private const val JS_BRIDGE_NAME = "SpartaAndroid"
        private const val PATH_INDEX = "/index.php"
        private const val PATH_PETUNJUK = "/peserta/petunjuk.php"
        private const val PATH_UJIAN = "/peserta/ujian.php"
        private const val PATH_KELUAR = "/peserta/keluar.php"

        private const val POLL_INTERVAL_MS = 5_000L
        private const val ADMIN_TAP_THRESHOLD = 5
        private const val ADMIN_TAP_WINDOW_MS = 2_500L
    }
}
