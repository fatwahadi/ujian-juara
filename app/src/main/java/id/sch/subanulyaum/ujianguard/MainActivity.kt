package id.sch.subanulyaum.ujianguard

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputFilter
import android.text.InputType
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import java.io.File

class MainActivity : AppCompatActivity() {

    companion object {
        private const val EXAM_URL = "https://juara-cbt.vercel.app"
        private const val DEFAULT_PROCTOR_PIN = "202601"
        private const val CUSTOM_USER_AGENT_TAG = "UjianGuard-MTs-SubanulYaum/1.0"
        private const val SECRET_HANDSHAKE_HEADER = "X-UjianGuard-Gatekeeper"
        private const val SECRET_HANDSHAKE_TOKEN = "SY-MTS-LOCK-2026"
    }

    private var webView: WebView? = null
    private var lockOverlay: LinearLayout? = null
    private var txtLockReason: TextView? = null
    private var btnRelockScreen: Button? = null
    private var btnUnlockWithPin: Button? = null
    private var btnProctorExit: Button? = null

    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var isAuthorizedExit = false
    private var hasStartedPinning = false
    private var isStrictStudentMode = true
    private var dynamicProctorPin = DEFAULT_PROCTOR_PIN
    private var violationCount = 0
    private var ignoreFocusUntil = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        try {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } catch (_: Exception) {
        }

        if (isDeviceRooted()) {
            showBlockedDeviceScreen("Perangkat terdeteksi dalam kondisi ROOT / dimodifikasi. Demi keamanan ujian MTs Subanul Yaum, perangkat ini tidak diizinkan masuk.")
            return
        }

        try {
            setContentView(R.layout.activity_main)

            webView = findViewById(R.id.examWebView)
            lockOverlay = findViewById(R.id.lockOverlay)
            txtLockReason = findViewById(R.id.txtLockReason)
            btnRelockScreen = findViewById(R.id.btnRelockScreen)
            btnUnlockWithPin = findViewById(R.id.btnUnlockWithPin)
            btnProctorExit = findViewById(R.id.btnProctorExit)

            setupWebView()
            setupButtons()
            setupBackButtonBlocker()

            // Tunda penguncian layar & fullscreen 600ms sampai window benar-benar siap (mencegah force close di Android 11-14)
            watchdogHandler.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    hideSystemBars()
                    requestScreenPinning()
                    startSecurityWatchdog()
                }
            }, 600)
        } catch (e: Exception) {
            showBlockedDeviceScreen(
                "Gagal memuat komponen aplikasi ujian (${e.javaClass.simpleName}).\n\n" +
                "Solusi:\n" +
                "1. Buka Google Play Store.\n" +
                "2. Cari dan perbarui 'Android System WebView' serta 'Google Chrome'.\n" +
                "3. Buka kembali aplikasi ujian ini."
            )
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val wv = webView ?: return
        val settings: WebSettings = wv.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        val defaultUA = settings.userAgentString ?: ""
        settings.userAgentString = "$defaultUA $CUSTOM_USER_AGENT_TAG"

        wv.addJavascriptInterface(WebAppBridge(), "UjianGuardBridge")

        wv.isLongClickable = false
        wv.setOnLongClickListener { true }
        wv.isHapticFeedbackEnabled = false

        try {
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        } catch (_: Exception) {
        }

        wv.webChromeClient = WebChromeClient()
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val targetUrl = request?.url?.toString() ?: return false
                val allowed = targetUrl.startsWith(EXAM_URL) ||
                        targetUrl.contains("supabase.co") ||
                        targetUrl.contains("vercel.app")
                if (!allowed) {
                    Toast.makeText(
                        this@MainActivity,
                        "Akses keluar dari domain ujian diblokir!",
                        Toast.LENGTH_SHORT
                    ).show()
                    return true
                }
                return false
            }

            override fun onRenderProcessGone(
                view: WebView?,
                detail: RenderProcessGoneDetail?
            ): Boolean {
                // Mencegah aplikasi force close jika memori WebView penuh di HP RAM kecil
                view?.reload()
                return true
            }
        }

        val headers = mapOf(SECRET_HANDSHAKE_HEADER to SECRET_HANDSHAKE_TOKEN)
        wv.loadUrl(EXAM_URL, headers)
    }

    inner class WebAppBridge {
        @JavascriptInterface
        fun setUserRole(role: String) {
            runOnUiThread {
                val normalized = role.trim().lowercase()
                if (normalized == "siswa" || normalized == "student" || normalized.isEmpty()) {
                    isStrictStudentMode = true
                    // Hanya minta sematkan layar jika memang belum dalam status tersemat
                    if (!isDeviceCurrentlyPinned()) {
                        requestScreenPinning()
                    }
                } else {
                    isStrictStudentMode = false
                    hasStartedPinning = false
                    lockOverlay?.visibility = View.GONE
                    try {
                        stopLockTask()
                    } catch (_: Exception) {
                    }
                }
            }
        }

        @JavascriptInterface
        fun setProctorPin(newPin: String) {
            val cleaned = newPin.trim()
            if (cleaned.length in 4..8 && cleaned.all { it.isDigit() }) {
                dynamicProctorPin = cleaned
            }
        }
    }

    private fun setupButtons() {
        btnProctorExit?.setOnClickListener {
            if (!isStrictStudentMode) {
                isAuthorizedExit = true
                watchdogHandler.removeCallbacksAndMessages(null)
                finishAndRemoveTask()
            } else {
                showProctorPinDialog()
            }
        }

        btnUnlockWithPin?.setOnClickListener {
            showProctorPinDialog()
        }

        btnRelockScreen?.setOnClickListener {
            lockOverlay?.visibility = View.GONE
            hideSystemBars()
            requestScreenPinning()
        }
    }

    private fun setupBackButtonBlocker() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val wv = webView
                if (!isStrictStudentMode && wv != null && wv.canGoBack()) {
                    wv.goBack()
                } else if (!isStrictStudentMode) {
                    isAuthorizedExit = true
                    watchdogHandler.removeCallbacksAndMessages(null)
                    finishAndRemoveTask()
                } else {
                    Toast.makeText(
                        this@MainActivity,
                        "Tombol Kembali dikunci selama ujian berlangsung.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    private fun isDeviceCurrentlyPinned(): Boolean {
        return try {
            val am = getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager ?: return false
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
            } else {
                @Suppress("DEPRECATION")
                am.isInLockTaskMode
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun requestScreenPinning() {
        if (!isStrictStudentMode) return

        // Jangan panggil startLockTask() lagi jika layar SUDAH tersemat (mencegah pop-up muncul berulang)
        if (isDeviceCurrentlyPinned()) {
            hasStartedPinning = true
            return
        }

        try {
            // Beri jeda 2.5 detik agar pop-up izin "Sematkan aplikasi?" dari Android tidak memicu layar merah
            ignoreFocusUntil = System.currentTimeMillis() + 2500L
            startLockTask()
        } catch (_: Exception) {
            hasStartedPinning = false
        }
    }

    private fun triggerSecurityLock(reason: String) {
        val overlay = lockOverlay ?: return
        if (overlay.visibility != View.VISIBLE) {
            violationCount++
        }
        overlay.visibility = View.VISIBLE
        txtLockReason?.text = "$reason\n\n(Tercatat pelanggaran ke-$violationCount di perangkat ini)"

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            try {
                @Suppress("DEPRECATION")
                sendBroadcast(Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS))
            } catch (_: Exception) {
            }
        }
    }

    private fun startSecurityWatchdog() {
        watchdogHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!isAuthorizedExit && !isFinishing && !isDestroyed) {
                    if (isStrictStudentMode) {
                        hideSystemBars()

                        val isNowInCooldown = System.currentTimeMillis() < ignoreFocusUntil
                        val isPinned = isDeviceCurrentlyPinned()

                        // Tandai pinned aktif HANYA setelah sistem Android benar-benar mengonfirmasi
                        if (isPinned) {
                            hasStartedPinning = true
                        }

                        if (!isNowInCooldown) {
                            if (!hasWindowFocus()) {
                                triggerSecurityLock(
                                    "PERINGATAN KERAS: Terdeteksi menarik panel notifikasi atau membuka jendela sistem lain!"
                                )
                            } else if (hasStartedPinning && !isPinned) {
                                hasStartedPinning = false
                                triggerSecurityLock(
                                    "PERINGATAN KERAS: Sematan layar (Screen Pinning) telah dilepas! Klik tombol di bawah untuk mengunci kembali atau panggil Pengawas."
                                )
                            }
                        }
                    }
                    watchdogHandler.postDelayed(this, 400)
                }
            }
        }, 400)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!isStrictStudentMode) return

        if (hasFocus) {
            hideSystemBars()
        } else if (!isAuthorizedExit && System.currentTimeMillis() >= ignoreFocusUntil) {
            triggerSecurityLock(
                "PERINGATAN KERAS: Layar ujian kehilangan fokus (terdeteksi menarik panel notifikasi atau membuka menu lain)!"
            )
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (isStrictStudentMode && (
                keyCode == KeyEvent.KEYCODE_APP_SWITCH ||
                keyCode == KeyEvent.KEYCODE_MENU ||
                keyCode == KeyEvent.KEYCODE_SEARCH ||
                keyCode == KeyEvent.KEYCODE_CAMERA
            )
        ) {
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun showProctorPinDialog() {
        val input = EditText(this).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
            hint = "Masukkan PIN Pengawas"
            filters = arrayOf(InputFilter.LengthFilter(8))
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("Verifikasi Pengawas Ruang")
            .setMessage("Masukkan PIN Pengawas untuk melepas kunci layar dan keluar dari aplikasi ujian:")
            .setView(input)
            .setCancelable(true)
            .setPositiveButton("Buka Kunci & Keluar") { _, _ ->
                val enteredPin = input.text.toString().trim()
                if (enteredPin == dynamicProctorPin) {
                    isAuthorizedExit = true
                    watchdogHandler.removeCallbacksAndMessages(null)
                    try {
                        stopLockTask()
                    } catch (_: Exception) {
                    }
                    finishAndRemoveTask()
                } else {
                    Toast.makeText(this, "PIN Pengawas salah!", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun hideSystemBars() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let { controller ->
                    controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                    controller.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                )
            }
        } catch (_: Exception) {
        }
    }

    private fun isDeviceRooted(): Boolean {
        return try {
            val buildTags = Build.TAGS
            if (buildTags != null && buildTags.contains("test-keys")) return true
            val paths = arrayOf(
                "/system/app/Superuser.apk",
                "/sbin/su",
                "/system/bin/su",
                "/system/xbin/su",
                "/data/local/xbin/su",
                "/data/local/bin/su",
                "/system/sd/xbin/su"
            )
            paths.any { File(it).exists() }
        } catch (_: Exception) {
            false
        }
    }

    private fun showBlockedDeviceScreen(message: String) {
        val tv = TextView(this).apply {
            text = message
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.parseColor("#7F1D1D"))
            textSize = 16f
            setPadding(48, 48, 48, 48)
        }
        setContentView(tv)
    }

    override fun onDestroy() {
        watchdogHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
