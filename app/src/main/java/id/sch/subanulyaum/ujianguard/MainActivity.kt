package id.sch.subanulyaum.ujianguard

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.app.AlertDialog
import android.content.Context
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

        // PIN CADANGAN DEFAULT (Akan otomatis ter-update jika Web mengirim PIN baru)
        private const val DEFAULT_PROCTOR_PIN = "202601"

        private const val CUSTOM_USER_AGENT_TAG = "UjianGuard-MTs-SubanulYaum/1.0"
        private const val SECRET_HANDSHAKE_HEADER = "X-UjianGuard-Gatekeeper"
        private const val SECRET_HANDSHAKE_TOKEN = "SY-MTS-LOCK-2026"
    }

    private lateinit var webView: WebView
    private lateinit var lockOverlay: LinearLayout
    private lateinit var txtLockReason: TextView
    private lateinit var btnRelockScreen: Button
    private lateinit var btnUnlockWithPin: Button
    private lateinit var btnProctorExit: Button

    private val watchdogHandler = Handler(Looper.getMainLooper())
    private var isAuthorizedExit = false
    private var hasStartedPinning = false

    // Status penguncian: default aktif (true) sampai Web memberi tahu jika yang login adalah Guru/Admin
    private var isStrictStudentMode = true
    private var dynamicProctorPin = DEFAULT_PROCTOR_PIN

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        window.setFlags(
            WindowManager.LayoutParams.FLAG_SECURE,
            WindowManager.LayoutParams.FLAG_SECURE
        )
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        if (isDeviceRooted()) {
            showBlockedDeviceScreen("Perangkat terdeteksi dalam kondisi ROOT / dimodifikasi. Demi keamanan ujian MTs Subanul Yaum, perangkat ini tidak diizinkan masuk.")
            return
        }

        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.examWebView)
        lockOverlay = findViewById(R.id.lockOverlay)
        txtLockReason = findViewById(R.id.txtLockReason)
        btnRelockScreen = findViewById(R.id.btnRelockScreen)
        btnUnlockWithPin = findViewById(R.id.btnUnlockWithPin)
        btnProctorExit = findViewById(R.id.btnProctorExit)

        hideSystemBars()
        setupWebView()
        setupButtons()
        setupBackButtonBlocker()

        requestScreenPinning()
        startSecurityWatchdog()
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.allowFileAccess = false
        settings.allowContentAccess = false
        settings.setSupportZoom(false)
        settings.builtInZoomControls = false
        settings.displayZoomControls = false
        settings.cacheMode = WebSettings.LOAD_DEFAULT

        val defaultUA = settings.userAgentString
        settings.userAgentString = "$defaultUA $CUSTOM_USER_AGENT_TAG"

        // Jembatan komunikasi dari Web App ke APK
        webView.addJavascriptInterface(WebAppBridge(), "UjianGuardBridge")

        webView.isLongClickable = false
        webView.setOnLongClickListener { true }
        webView.isHapticFeedbackEnabled = false

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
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
        }

        val headers = mapOf(SECRET_HANDSHAKE_HEADER to SECRET_HANDSHAKE_TOKEN)
        webView.loadUrl(EXAM_URL, headers)
    }

    // Kelas Jembatan agar Web bisa mengatur mode Siswa/Guru dan mengubah PIN Pengawas secara dinamis
    inner class WebAppBridge {
        @JavascriptInterface
        fun setUserRole(role: String) {
            runOnUiThread {
                val normalized = role.trim().lowercase()
                if (normalized == "siswa" || normalized == "student" || normalized.isEmpty()) {
                    isStrictStudentMode = true
                    requestScreenPinning()
                } else {
                    // Jika Guru, Admin, atau Pengawas yang login: lepas mode penjara agar tidak merepotkan
                    isStrictStudentMode = false
                    lockOverlay.visibility = View.GONE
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
        btnProctorExit.setOnClickListener {
            if (!isStrictStudentMode) {
                // Jika Guru/Admin yang login, langsung keluar tanpa perlu PIN
                isAuthorizedExit = true
                watchdogHandler.removeCallbacksAndMessages(null)
                finishAndRemoveTask()
            } else {
                showProctorPinDialog()
            }
        }

        btnUnlockWithPin.setOnClickListener {
            showProctorPinDialog()
        }

        btnRelockScreen.setOnClickListener {
            lockOverlay.visibility = View.GONE
            hideSystemBars()
            requestScreenPinning()
        }
    }

    private fun setupBackButtonBlocker() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isStrictStudentMode && webView.canGoBack()) {
                    webView.goBack()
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

    private fun requestScreenPinning() {
        if (!isStrictStudentMode) return
        try {
            hasStartedPinning = true
            startLockTask()
        } catch (_: Exception) {
        }
    }

    private fun startSecurityWatchdog() {
        watchdogHandler.postDelayed(object : Runnable {
            override fun run() {
                if (!isAuthorizedExit) {
                    if (isStrictStudentMode) {
                        hideSystemBars()

                        val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                        val isPinned = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            am.lockTaskModeState != ActivityManager.LOCK_TASK_MODE_NONE
                        } else {
                            @Suppress("DEPRECATION")
                            am.isInLockTaskMode
                        }

                        if (hasStartedPinning && !isPinned) {
                            lockOverlay.visibility = View.VISIBLE
                            txtLockReason.text =
                                "PERINGATAN KERAS: Sematan layar (Screen Pinning) telah dilepas! Klik tombol di bawah untuk mengunci kembali layar ujian atau panggil Pengawas."
                        }
                    }
                    watchdogHandler.postDelayed(this, 1200)
                }
            }
        }, 1200)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (!isStrictStudentMode) return

        if (hasFocus) {
            hideSystemBars()
        } else if (!isAuthorizedExit) {
            lockOverlay.visibility = View.VISIBLE
            txtLockReason.text =
                "Layar ujian kehilangan fokus (terdeteksi membuka panel notifikasi atau jendela lain)."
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
    }

    private fun isDeviceRooted(): Boolean {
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
        return paths.any { File(it).exists() }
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
