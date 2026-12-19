package com.example.twitchkeeper

import android.Manifest
import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.google.android.material.dialog.MaterialAlertDialogBuilder

class MainActivity : AppCompatActivity() {

    private lateinit var streamWebView: WebView
    private lateinit var dropsWebView: WebView
    private lateinit var urlInput: EditText
    private lateinit var statusText: TextView
    private lateinit var statusDot: View
    private lateinit var modeBadge: TextView
    private lateinit var toggleRunBtn: Button
    private lateinit var blackScreenOverlay: View

    private val handler = Handler(Looper.getMainLooper())
    private var isRunning = false
    private var cachedInjectJs: String = ""

    private val commandReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.getStringExtra(KeeperService.EXTRA_COMMAND)) {
                KeeperService.CMD_STOP -> stopKeeping()
                KeeperService.CMD_RELOAD -> reloadStream("通知栏手动刷新")
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "未授予通知权限，OriginOS 后台保活效果会下降", Toast.LENGTH_LONG).show()
        }
    }

    // 定时刷新隐藏的 Drops 背包页（默认每 5 分钟）
    private val dropsPollRunnable = object : Runnable {
        override fun run() {
            if (isRunning) {
                val prefs = getSharedPreferences(KeeperService.PREFS_NAME, Context.MODE_PRIVATE)
                if (prefs.getBoolean(KeeperService.KEY_AUTO_CLAIM_DROPS, true)) {
                    dropsWebView.loadUrl(DROPS_INVENTORY_URL)
                }
                handler.postDelayed(this, DROPS_POLL_INTERVAL_MS)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        streamWebView = findViewById(R.id.streamWebView)
        dropsWebView = findViewById(R.id.dropsWebView)
        urlInput = findViewById(R.id.urlInput)
        statusText = findViewById(R.id.statusText)
        statusDot = findViewById(R.id.statusDot)
        modeBadge = findViewById(R.id.modeBadge)
        toggleRunBtn = findViewById(R.id.toggleRunBtn)
        blackScreenOverlay = findViewById(R.id.blackScreenOverlay)

        cachedInjectJs = loadAssetScript("twitch_inject.js")

        setupWebView(streamWebView, isDropsView = false)
        setupWebView(dropsWebView, isDropsView = true)

        val prefs = getSharedPreferences(KeeperService.PREFS_NAME, Context.MODE_PRIVATE)
        val savedUrl = prefs.getString(KeeperService.KEY_CHANNEL_URL, DEFAULT_TWITCH_URL) ?: DEFAULT_TWITCH_URL
        urlInput.setText(savedUrl)

        findViewById<Button>(R.id.goBtn).setOnClickListener {
            val url = normalizeUrl(urlInput.text.toString())
            prefs.edit().putString(KeeperService.KEY_CHANNEL_URL, url).apply()
            streamWebView.loadUrl(url)
            updateStatus("正在加载: $url")
        }

        findViewById<Button>(R.id.reloadBtn).setOnClickListener {
            reloadStream("手动刷新")
        }

        findViewById<Button>(R.id.dropsBtn).setOnClickListener {
            dropsWebView.loadUrl(DROPS_INVENTORY_URL)
            updateStatus("正在检查 Drops 背包...")
        }

        findViewById<Button>(R.id.blackScreenBtn).setOnClickListener {
            blackScreenOverlay.visibility = View.VISIBLE
        }

        blackScreenOverlay.setOnLongClickListener {
            blackScreenOverlay.visibility = View.GONE
            true
        }

        findViewById<Button>(R.id.batteryBtn).setOnClickListener {
            OriginOSGuideHelper.showGuideDialog(this)
        }

        findViewById<Button>(R.id.settingsBtn).setOnClickListener {
            showKeeperSettingsDialog()
        }

        toggleRunBtn.setOnClickListener {
            if (isRunning) stopKeeping() else startKeeping()
        }

        val filter = IntentFilter(KeeperService.BROADCAST_COMMAND)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(commandReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(commandReceiver, filter)
        }

        requestNotificationPermissionIfNeeded()
        streamWebView.loadUrl(savedUrl)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(webView: WebView, isDropsView: Boolean) {
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            javaScriptCanOpenWindowsAutomatically = true
            // 开启双指缩放，隐藏原生 +/- 按钮
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = resolveUserAgent(this@MainActivity, webView.settings.userAgentString)
        }

        val bridge = TwitchJsBridge(
            onStatus = { msg -> runOnUiThread { updateStatus(msg) } },
            onRequestReload = { reason ->
                runOnUiThread {
                    if (!isDropsView && isRunning) reloadStream(reason)
                }
            },
            onDropClaimed = { detail ->
                runOnUiThread {
                    val text = "已领取 Drops: $detail"
                    updateStatus(text)
                    Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
                }
            }
        )
        webView.addJavascriptInterface(bridge, "TwitchKeeperBridge")

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean = false

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url?.contains("twitch.tv") == true && cachedInjectJs.isNotBlank()) {
                    view?.evaluateJavascript(buildConfigSnippet(isDropsView) + "\n" + cachedInjectJs, null)
                }
            }
        }
    }

    private fun buildConfigSnippet(isDropsView: Boolean): String {
        val prefs = getSharedPreferences(KeeperService.PREFS_NAME, Context.MODE_PRIVATE)
        val lowQuality = prefs.getBoolean(KeeperService.KEY_LOW_QUALITY, true)
        val autoMute = prefs.getBoolean(KeeperService.KEY_AUTO_MUTE, true)
        val autoClaim = prefs.getBoolean(KeeperService.KEY_AUTO_CLAIM_DROPS, true)
        return """
            window.__TK_CONFIG__ = {
                isDropsPage: $isDropsView,
                lowQuality: $lowQuality,
                autoMute: $autoMute,
                autoClaimDrops: $autoClaim,
                stallTimeoutSec: 60
            };
        """.trimIndent()
    }

    private fun startKeeping() {
        isRunning = true
        toggleRunBtn.text = "停止挂机"
        toggleRunBtn.backgroundTintList = ColorStateList.valueOf(0xFFC93B54.toInt())
        statusDot.setBackgroundResource(R.drawable.bg_dot_running)
        modeBadge.text = "挂机中"
        modeBadge.setTextColor(ContextCompat.getColor(this, R.color.tk_green))
        KeeperService.start(this, "后台挂机运行中")
        handler.removeCallbacks(dropsPollRunnable)
        handler.postDelayed(dropsPollRunnable, 15_000L)
        updateStatus("已启动后台保活服务")
    }

    private fun stopKeeping() {
        isRunning = false
        toggleRunBtn.text = "开始挂机"
        toggleRunBtn.backgroundTintList = ColorStateList.valueOf(ContextCompat.getColor(this, R.color.tk_purple))
        statusDot.setBackgroundResource(R.drawable.bg_dot_idle)
        modeBadge.text = "待机"
        modeBadge.setTextColor(ContextCompat.getColor(this, R.color.tk_cyan))
        handler.removeCallbacks(dropsPollRunnable)
        KeeperService.stop(this)
        updateStatus("已停止后台保活")
    }

    private fun showKeeperSettingsDialog() {
        val prefs = getSharedPreferences(KeeperService.PREFS_NAME, Context.MODE_PRIVATE)
        val labels = arrayOf(
            "自动切换最低画质（160p 省流）",
            "自动静音播放器",
            "自动扫描并领取 Drops 掉宝",
            "启用 24 小时 WakeLock 自动续期保活",
            "使用桌面版网页（关掉则用手机版，登录/搜索更稳）"
        )
        val checked = booleanArrayOf(
            prefs.getBoolean(KeeperService.KEY_LOW_QUALITY, true),
            prefs.getBoolean(KeeperService.KEY_AUTO_MUTE, true),
            prefs.getBoolean(KeeperService.KEY_AUTO_CLAIM_DROPS, true),
            prefs.getBoolean(KeeperService.KEY_WAKELOCK_ENABLED, true),
            prefs.getBoolean(KEY_USE_DESKTOP_UA, false)
        )

        MaterialAlertDialogBuilder(this)
            .setTitle("挂机功能开关")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("保存并生效") { _, _ ->
                val uaChanged = prefs.getBoolean(KEY_USE_DESKTOP_UA, false) != checked[4]
                prefs.edit()
                    .putBoolean(KeeperService.KEY_LOW_QUALITY, checked[0])
                    .putBoolean(KeeperService.KEY_AUTO_MUTE, checked[1])
                    .putBoolean(KeeperService.KEY_AUTO_CLAIM_DROPS, checked[2])
                    .putBoolean(KeeperService.KEY_WAKELOCK_ENABLED, checked[3])
                    .putBoolean(KEY_USE_DESKTOP_UA, checked[4])
                    .apply()
                if (isRunning) {
                    KeeperService.setWakeLockEnabled(this, checked[3])
                }
                if (uaChanged) {
                    streamWebView.settings.userAgentString = resolveUserAgent(
                        this,
                        WebSettings.getDefaultUserAgent(this)
                    )
                    dropsWebView.settings.userAgentString = resolveUserAgent(
                        this,
                        WebSettings.getDefaultUserAgent(this)
                    )
                    streamWebView.reload()
                }
                Toast.makeText(this, "已保存，刷新直播间后新设置立即生效", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun reloadStream(reason: String) {
        updateStatus("刷新直播间: $reason")
        streamWebView.reload()
    }

    private fun updateStatus(text: String) {
        statusText.text = text
        if (isRunning) {
            KeeperService.updateStatus(this, text)
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    private fun resolveUserAgent(context: Context, defaultUa: String): String {
        val prefs = context.getSharedPreferences(KeeperService.PREFS_NAME, Context.MODE_PRIVATE)
        val useDesktop = prefs.getBoolean(KEY_USE_DESKTOP_UA, false)
        // 移除 "; wv" 标记，但保留手机真实的 Chromium 版本号，避免 UA 与 Client Hints 冲突
        val cleanMobileUa = defaultUa
            .replace("; wv", "")
            .replace("Version/4.0 ", "")
        if (!useDesktop) {
            return cleanMobileUa
        }
        val chromeMatch = Regex("Chrome/([\\d.]+)").find(defaultUa)
        val chromeVersion = chromeMatch?.groupValues?.get(1) ?: "131.0.0.0"
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$chromeVersion Safari/537.36"
    }

    private fun normalizeUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return DEFAULT_TWITCH_URL
        if (trimmed.startsWith("http://") || trimmed.startsWith("https://")) return trimmed
        if (trimmed.contains("twitch.tv")) return "https://$trimmed"
        return "https://www.twitch.tv/$trimmed"
    }

    private fun loadAssetScript(fileName: String): String {
        return try {
            assets.open(fileName).bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            ""
        }
    }

    override fun onDestroy() {
        handler.removeCallbacks(dropsPollRunnable)
        try {
            unregisterReceiver(commandReceiver)
        } catch (_: Exception) {
        }
        streamWebView.destroy()
        dropsWebView.destroy()
        super.onDestroy()
    }

    companion object {
        private const val DEFAULT_TWITCH_URL = "https://www.twitch.tv/"
        private const val DROPS_INVENTORY_URL = "https://www.twitch.tv/drops/inventory"
        private const val DROPS_POLL_INTERVAL_MS = 5 * 60 * 1000L
        private const val KEY_USE_DESKTOP_UA = "use_desktop_ua"
    }
}
