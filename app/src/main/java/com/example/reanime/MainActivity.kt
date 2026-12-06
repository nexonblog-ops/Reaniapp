package com.example.reanime

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {

    private val GEMINI_MODEL = "gemini-3-flash-preview"
    private val PREFS_NAME = "reanime_prefs"
    private val KEY_GEMINI_API = "gemini_api_key"

    data class SubtitleCue(val startSec: Double, val endSec: Double, val text: String)

    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var tvNativeSubtitle: TextView
    private lateinit var tvSyncOffset: TextView
    private lateinit var menuContainer: LinearLayout
    private lateinit var btnToggleMenu: Button
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var rawAssContent: String = ""
    @Volatile private var activeCues: List<SubtitleCue> = emptyList()
    @Volatile private var latestVideoTimeSec: Double = -1.0
    @Volatile private var syncOffsetSec: Double = 0.0
    @Volatile private var playerBottomCssPx: Float = -1f
    @Volatile private var playerHeightCssPx: Float = -1f

    private val detectedSubtitleUrls = linkedSetOf<String>()
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .build()

    private val adBlockHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adnxs.com", "adsafeprotected.com", "exoclick.com", "popads.net",
        "popcash.net", "propellerads.com", "juicyads.com", "trafficjunky.com",
        "taboola.com", "outbrain.com", "yandex.ru/ads", "mc.yandex.ru",
        "adsterra.com", "hilltopads.net", "mgid.com", "adskeeper.com"
    )

    private val openAssLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        uri?.let {
            try {
                val bytes = contentResolver.openInputStream(it)?.use { stream -> stream.readBytes() }
                    ?: throw Exception("파일을 읽을 수 없습니다.")

                val decoded = decodeSubtitleBytes(bytes)
                val normalizedAss = if (decoded.contains("Dialogue:", ignoreCase = true)) {
                    decoded
                } else {
                    convertVttOrSrtToAss(decoded)
                }

                val parsed = parseAssToCues(normalizedAss)
                if (parsed.isEmpty()) {
                    Toast.makeText(this, "자막 대사를 찾지 못했습니다. (.ass 또는 .srt 파일인지 확인해 주세요)", Toast.LENGTH_LONG).show()
                    return@let
                }

                rawAssContent = normalizedAss
                activeCues = parsed
                enableHideOriginalSubtitlesFlag()

                Toast.makeText(this, "자막 적용 완료 (총 ${parsed.size}줄)", Toast.LENGTH_SHORT).show()
            } catch (e: Exception) {
                Toast.makeText(this, "자막 파일 읽기 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun decodeSubtitleBytes(bytes: ByteArray): String {
        val utf8Str = String(bytes, Charsets.UTF_8).removePrefix("\uFEFF")
        return if (utf8Str.count { it == '\uFFFD' } > 3) {
            String(bytes, Charset.forName("CP949")).removePrefix("\uFEFF")
        } else {
            utf8Str
        }
    }

    inner class NativeBridge {
        @JavascriptInterface
        fun onVideoTime(timeSec: Double) {
            latestVideoTimeSec = timeSec
        }

        @JavascriptInterface
        fun onPlayerRect(bottomCssPx: Float, heightCssPx: Float) {
            playerBottomCssPx = bottomCssPx
            playerHeightCssPx = heightCssPx
        }

        @JavascriptInterface
        fun onSubtitleUrlFound(url: String) {
            if (url.startsWith("http")) {
                synchronized(detectedSubtitleUrls) {
                    detectedSubtitleUrls.add(url)
                }
            }
        }

        @JavascriptInterface
        fun hasCustomSubtitle(): Boolean {
            return activeCues.isNotEmpty()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        webView = findViewById(R.id.webView)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        tvNativeSubtitle = findViewById(R.id.tvNativeSubtitle)
        tvSyncOffset = findViewById(R.id.tvSyncOffset)
        menuContainer = findViewById(R.id.menuContainer)
        btnToggleMenu = findViewById(R.id.btnToggleMenu)

        tvNativeSubtitle.setShadowLayer(6f, 2f, 2f, Color.BLACK)

        webView.addJavascriptInterface(NativeBridge(), "AndroidBridge")
        registerUniversalIframeScript()

        btnToggleMenu.setOnClickListener {
            if (menuContainer.visibility == View.VISIBLE) {
                closeMenu()
            } else {
                menuContainer.visibility = View.VISIBLE
                btnToggleMenu.text = "×"
            }
        }

        findViewById<Button>(R.id.btnApiKey).setOnClickListener {
            closeMenu()
            showApiKeyDialog()
        }

        findViewById<Button>(R.id.btnLoadAss).setOnClickListener {
            closeMenu()
            openAssLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.btnAiTranslate).setOnClickListener {
            closeMenu()
            if (getSavedApiKey().isBlank()) {
                Toast.makeText(this, "먼저 Gemini API 키를 입력해 주세요.", Toast.LENGTH_SHORT).show()
                showApiKeyDialog()
                return@setOnClickListener
            }

            if (rawAssContent.isNotEmpty()) {
                translateAssWithGemini(rawAssContent)
            } else {
                detectAllSubtitlesAndPrompt()
            }
        }

        // 자막 싱크 조절 버튼 (-0.1초 / +0.1초 / -1초 / +1초 / 클릭 초기화)
        findViewById<Button>(R.id.btnSyncMinus01).setOnClickListener { adjustSync(-0.1) }
        findViewById<Button>(R.id.btnSyncPlus01).setOnClickListener { adjustSync(0.1) }
        findViewById<Button>(R.id.btnSyncMinus1).setOnClickListener { adjustSync(-1.0) }
        findViewById<Button>(R.id.btnSyncPlus1).setOnClickListener { adjustSync(1.0) }
        tvSyncOffset.setOnClickListener {
            syncOffsetSec = 0.0
            updateSyncLabel()
            Toast.makeText(this, "자막 싱크가 0.0초로 초기화되었습니다.", Toast.LENGTH_SHORT).show()
        }

        val cookieManager = CookieManager.getInstance()
        cookieManager.setAcceptCookie(true)
        cookieManager.setAcceptThirdPartyCookies(webView, true)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = true
            allowContentAccess = true
            loadWithOverviewMode = true
            useWideViewPort = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        }

        webView.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                val url = request?.url?.toString() ?: return super.shouldInterceptRequest(view, request)
                val lowerUrl = url.lowercase()

                if (adBlockHosts.any { lowerUrl.contains(it) }) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }

                if (lowerUrl.contains(".vtt") || lowerUrl.contains(".srt") || lowerUrl.contains(".ass")) {
                    synchronized(detectedSubtitleUrls) {
                        detectedSubtitleUrls.add(url)
                    }
                    if (activeCues.isNotEmpty()) {
                        return WebResourceResponse("text/vtt", "UTF-8", ByteArrayInputStream("WEBVTT\n\n".toByteArray()))
                    }
                }

                return super.shouldInterceptRequest(view, request)
            }

            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val targetHost = request?.url?.host ?: return false
                if (adBlockHosts.any { targetHost.contains(it) }) {
                    return true
                }
                return false
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectTopMessageReceiver()
                if (activeCues.isNotEmpty()) {
                    enableHideOriginalSubtitlesFlag()
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback

                fullscreenContainer.visibility = View.VISIBLE
                fullscreenContainer.addView(view)

                tvNativeSubtitle.bringToFront()
                findViewById<View>(R.id.controlOverlay).bringToFront()

                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                hideSystemUI()
            }

            override fun onHideCustomView() {
                if (customView == null) return

                fullscreenContainer.removeView(customView)
                fullscreenContainer.visibility = View.GONE

                customView = null
                customViewCallback?.onCustomViewHidden()

                tvNativeSubtitle.bringToFront()
                findViewById<View>(R.id.controlOverlay).bringToFront()

                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                showSystemUI()
            }
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (menuContainer.visibility == View.VISIBLE) {
                    closeMenu()
                } else if (customView != null) {
                    webView.webChromeClient?.onHideCustomView()
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        startNativeSubtitleRenderLoop()
        webView.loadUrl("https://reanime.cz/")
    }

    private fun adjustSync(deltaSec: Double) {
        // 부동소수점 오차 방지를 위해 소수점 첫째 자리로 반올림
        val raw = syncOffsetSec + deltaSec
        syncOffsetSec = (raw * 10.0).roundToLong() / 10.0
        updateSyncLabel()
    }

    private fun updateSyncLabel() {
        val sign = if (syncOffsetSec > 0) "+" else ""
        tvSyncOffset.text = String.format(Locale.US, "싱크: %s%.1fs (초기화)", sign, syncOffsetSec)
    }

    private fun registerUniversalIframeScript() {
        val universalJs = """
            (function() {
                window.__reanimeHideSub = false;
                window.__reanimeAutoClickedOff = false;

                const hideCssText = `
                    video::cue { opacity: 0 !important; color: transparent !important; background: transparent !important; text-shadow: none !important; }
                    video::-webkit-media-text-track-container { display: none !important; opacity: 0 !important; }
                    video::-webkit-media-text-track-display { display: none !important; opacity: 0 !important; }
                    .art-subtitle, .art-subtitle-line,
                    .jw-captions, .jw-text-track-display,
                    .vjs-text-track-display, .plyr__captions,
                    .shaka-text-container, .dplayer-subtitle,
                    .libassjs-canvas-parent, .subtitles-octopus, canvas.libassjs-canvas {
                        display: none !important;
                        opacity: 0 !important;
                        visibility: hidden !important;
                    }
                `;

                function injectHideCssToRoot(root) {
                    try {
                        if (!root) return;
                        if (!root.querySelector('#reanime-hide-orig-sub')) {
                            const st = document.createElement('style');
                            st.id = 'reanime-hide-orig-sub';
                            st.textContent = hideCssText;
                            (root.head || root).appendChild(st);
                        }
                        root.querySelectorAll('*').forEach(function(el) {
                            if (el.shadowRoot) {
                                injectHideCssToRoot(el.shadowRoot);
                            }
                        });
                    } catch(e) {}
                }

                function autoTurnOffPlayerCaptionButton() {
                    if (window.__reanimeAutoClickedOff) return;
                    try {
                        const activeCcBtns = document.querySelectorAll(
                            '.art-control-subtitle.art-state-show, .plyr__control[data-plyr="captions"][aria-pressed="true"], .jw-icon-cc[aria-checked="true"]'
                        );
                        if (activeCcBtns.length > 0) {
                            activeCcBtns.forEach(function(btn) { btn.click(); });
                            window.__reanimeAutoClickedOff = true;
                        }
                    } catch(e) {}
                }

                function applyHideSubtitlesInCurrentFrame() {
                    try {
                        injectHideCssToRoot(document);
                        autoTurnOffPlayerCaptionButton();

                        document.querySelectorAll('video').forEach(function(v) {
                            if (v.textTracks) {
                                for (let i = 0; i < v.textTracks.length; i++) {
                                    if (v.textTracks[i].mode !== 'disabled') {
                                        v.textTracks[i].mode = 'disabled';
                                    }
                                }
                            }
                        });

                        document.querySelectorAll('[class*="subtitle"], [class*="caption"], [id*="subtitle"], [id*="caption"]').forEach(function(el) {
                            const tag = el.tagName;
                            if (tag === 'IFRAME' || tag === 'VIDEO' || tag === 'BUTTON' || tag === 'INPUT') return;
                            if (el.closest('[class*="control"], [class*="setting"], [class*="menu"], [class*="bar"]')) return;
                            el.style.setProperty('display', 'none', 'important');
                            el.style.setProperty('opacity', '0', 'important');
                        });
                    } catch(e) {}
                }

                if (window === window.top) {
                    window.addEventListener('message', function(e) {
                        try {
                            if (!e.data) return;
                            if (e.data.__reanimeTime !== undefined && window.AndroidBridge) {
                                window.AndroidBridge.onVideoTime(Number(e.data.__reanimeTime));
                            }
                            if (e.data.__reanimeSubUrl && window.AndroidBridge) {
                                window.AndroidBridge.onSubtitleUrlFound(String(e.data.__reanimeSubUrl));
                            }
                            if (e.data.__reanimeRequestHideState && window.AndroidBridge && window.AndroidBridge.hasCustomSubtitle()) {
                                window.__reanimeHideSub = true;
                                if (e.source) {
                                    e.source.postMessage({ __reanimeSetHideSub: true }, '*');
                                }
                            }
                        } catch(err) {}
                    });
                } else {
                    window.addEventListener('message', function(e) {
                        if (e.data && e.data.__reanimeSetHideSub === true) {
                            window.__reanimeHideSub = true;
                            applyHideSubtitlesInCurrentFrame();
                        }
                    });
                }

                setInterval(function() {
                    try {
                        if (window === window.top) {
                            let targetEl = null;
                            const iframes = document.querySelectorAll('iframe');
                            for (let i = 0; i < iframes.length; i++) {
                                const r = iframes[i].getBoundingClientRect();
                                if (r.width > 200 && r.height > 120) {
                                    targetEl = iframes[i];
                                    break;
                                }
                            }
                            if (!targetEl) {
                                const v = document.querySelector('video');
                                if (v) targetEl = v;
                            }
                            if (targetEl && window.AndroidBridge) {
                                const rect = targetEl.getBoundingClientRect();
                                window.AndroidBridge.onPlayerRect(rect.bottom, rect.height);
                            }

                            if (window.AndroidBridge && window.AndroidBridge.hasCustomSubtitle()) {
                                window.__reanimeHideSub = true;
                                applyHideSubtitlesInCurrentFrame();
                                iframes.forEach(function(f) {
                                    try { f.contentWindow.postMessage({ __reanimeSetHideSub: true }, '*'); } catch(e) {}
                                });
                            }
                        } else {
                            if (window.top) {
                                window.top.postMessage({ __reanimeRequestHideState: true }, '*');
                            }
                            if (window.__reanimeHideSub) {
                                applyHideSubtitlesInCurrentFrame();
                            }
                        }

                        const vids = document.querySelectorAll('video');
                        for (let i = 0; i < vids.length; i++) {
                            const v = vids[i];
                            if (v.readyState > 0 && !isNaN(v.currentTime) && v.duration > 0) {
                                if (window.AndroidBridge) {
                                    window.AndroidBridge.onVideoTime(v.currentTime);
                                } else if (window.top) {
                                    window.top.postMessage({ __reanimeTime: v.currentTime }, '*');
                                }
                                break;
                            }
                        }
                        document.querySelectorAll('video track[src]').forEach(function(tr) {
                            if (tr.src) {
                                if (window.AndroidBridge) {
                                    window.AndroidBridge.onSubtitleUrlFound(tr.src);
                                } else if (window.top) {
                                    window.top.postMessage({ __reanimeSubUrl: tr.src }, '*');
                                }
                            }
                        });
                    } catch(e) {}
                }, 150);
            })();
        """.trimIndent()

        if (WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) {
            WebViewCompat.addDocumentStartJavaScript(webView, universalJs, setOf("*"))
        }
    }

    private fun enableHideOriginalSubtitlesFlag() {
        val js = """
            (function() {
                window.__reanimeHideSub = true;
                document.querySelectorAll('iframe').forEach(function(f) {
                    try { f.contentWindow.postMessage({ __reanimeSetHideSub: true }, '*'); } catch(e) {}
                });
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun injectTopMessageReceiver() {
        val js = """
            (function() {
                const adStyle = document.createElement('style');
                adStyle.innerHTML = '.adsbygoogle, [id*="popunder"], [class*="overlay-ad"] { display: none !important; visibility: hidden !important; height: 0 !important; }';
                document.head.appendChild(adStyle);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun updateSubtitlePositionAndSize(isFullscreen: Boolean) {
        val lp = tvNativeSubtitle.layoutParams as FrameLayout.LayoutParams
        val density = resources.displayMetrics.density

        if (isFullscreen) {
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            lp.topMargin = 0
            lp.bottomMargin = (18 * density).toInt()
            tvNativeSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20f)
        } else {
            val scale = webView.scale.takeIf { it > 0f } ?: density
            val playerBottomPx = (playerBottomCssPx * scale).toInt()
            val insetPx = (12 * density).toInt()

            if (playerBottomPx > (80 * density).toInt()) {
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                lp.bottomMargin = 0
                val textHeight = tvNativeSubtitle.height.takeIf { it > 0 } ?: (36 * density).toInt()
                lp.topMargin = (playerBottomPx - textHeight - insetPx).coerceAtLeast(0)
            } else {
                lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                lp.topMargin = (220 * density).toInt()
            }
            tvNativeSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14.5f)
        }
        tvNativeSubtitle.layoutParams = lp
    }

    private fun startNativeSubtitleRenderLoop() {
        scope.launch(Dispatchers.Main) {
            while (isActive) {
                val cues = activeCues
                if (cues.isEmpty()) {
                    if (tvNativeSubtitle.visibility != View.GONE) {
                        tvNativeSubtitle.visibility = View.GONE
                    }
                } else {
                    val now = latestVideoTimeSec
                    if (now >= 0) {
                        // +offset이면 자막이 더 일찍 나오고, -offset이면 자막이 더 늦게 나오도록 보정
                        val targetTime = now + syncOffsetSec
                        val matched = cues.filter { targetTime >= it.startSec && targetTime <= it.endSec }
                        if (matched.isNotEmpty()) {
                            val combined = matched.joinToString("\n") { it.text }
                            if (tvNativeSubtitle.text.toString() != combined) {
                                tvNativeSubtitle.text = combined
                            }
                            if (tvNativeSubtitle.visibility != View.VISIBLE) {
                                tvNativeSubtitle.visibility = View.VISIBLE
                            }
                            updateSubtitlePositionAndSize(customView != null)
                            tvNativeSubtitle.bringToFront()
                            findViewById<View>(R.id.controlOverlay).bringToFront()
                        } else if (tvNativeSubtitle.visibility != View.GONE) {
                            tvNativeSubtitle.visibility = View.GONE
                        }
                    }
                }
                delay(100)
            }
        }
    }

    private fun closeMenu() {
        menuContainer.visibility = View.GONE
        btnToggleMenu.text = "+"
    }

    private fun getSavedApiKey(): String {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return prefs.getString(KEY_GEMINI_API, "")?.replace("\\s".toRegex(), "") ?: ""
    }

    private fun saveApiKey(key: String) {
        val cleanedKey = key.replace("\\s".toRegex(), "")
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_GEMINI_API, cleanedKey).apply()
    }

    private fun showApiKeyDialog() {
        val input = EditText(this).apply {
            hint = "AIzaSy..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(getSavedApiKey())
            setSelection(text.length)
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("Google Gemini API 키 설정")
            .setMessage("Google AI Studio(aistudio.google.com)에서 발급받은 무료 API 키(AIza...)를 붙여넣으세요.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val entered = input.text.toString().replace("\\s".toRegex(), "")
                saveApiKey(entered)
                if (entered.isNotEmpty()) {
                    Toast.makeText(this, "Gemini API 키가 저장되었습니다.", Toast.LENGTH_SHORT).show()
                } else {
                    Toast.makeText(this, "API 키가 삭제되었습니다.", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun detectAllSubtitlesAndPrompt() {
        val scanJs = """
            (function() {
                const tracks = [];
                document.querySelectorAll('video track').forEach((t, idx) => {
                    if (t.src) {
                        tracks.push({
                            label: (t.label || t.srclang || ('자막 트랙 ' + (idx + 1))),
                            src: t.src
                        });
                    }
                });
                return JSON.stringify(tracks);
            })();
        """.trimIndent()

        webView.evaluateJavascript(scanJs) { rawResult ->
            try {
                val jsonStr = JSONObject("{\"v\":$rawResult}").getString("v")
                val tracksArr = JSONArray(jsonStr)

                val labels = mutableListOf<String>()
                val urls = mutableListOf<String>()

                for (i in 0 until tracksArr.length()) {
                    val item = tracksArr.getJSONObject(i)
                    val src = item.getString("src")
                    if (!urls.contains(src)) {
                        labels.add("자막: ${item.getString("label")}")
                        urls.add(src)
                    }
                }

                synchronized(detectedSubtitleUrls) {
                    for (u in detectedSubtitleUrls) {
                        if (!urls.contains(u)) {
                            val fileName = u.substringAfterLast('/').substringBefore('?')
                            labels.add("감지된 자막: $fileName")
                            urls.add(u)
                        }
                    }
                }

                when {
                    urls.isEmpty() -> {
                        Toast.makeText(
                            this,
                            "자막이 감지되지 않았습니다. 영상 재생 후 플레이어 자막(CC)을 한 번 켜거나 .ASS/.SRT 파일을 첨부해 주세요.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    urls.size == 1 -> {
                        downloadSubtitleAndTranslate(urls[0])
                    }
                    else -> {
                        AlertDialog.Builder(this)
                            .setTitle("한국어로 번역할 원본 자막 선택")
                            .setItems(labels.toTypedArray()) { _, which ->
                                downloadSubtitleAndTranslate(urls[which])
                            }
                            .setNegativeButton("취소", null)
                            .show()
                    }
                }
            } catch (e: Exception) {
                Toast.makeText(this, "자막 탐색 오류: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun downloadSubtitleAndTranslate(subUrl: String) {
        Toast.makeText(this, "자막 다운로드 중...", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(subUrl).build()
                val rawSub = httpClient.newCall(req).execute().use { it.body?.string() ?: "" }
                val assConverted = if (rawSub.contains("Dialogue:", ignoreCase = true)) rawSub else convertVttOrSrtToAss(rawSub)
                if (!assConverted.contains("Dialogue:")) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "선택한 항목에 자막 대사가 없습니다. .ass 또는 .vtt 자막 항목을 선택해 주세요.", Toast.LENGTH_LONG).show()
                    }
                    return@launch
                }
                rawAssContent = assConverted
                withContext(Dispatchers.Main) {
                    translateAssWithGemini(assConverted)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "자막 다운로드 실패: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun convertVttOrSrtToAss(content: String): String {
        val sb = StringBuilder("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        val normalized = content.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")
        val blocks = normalized.split(Regex("\n{2,}"))
        val timeRegex = Regex("""(\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3}\s*-->\s*(\d{1,2}:)?\d{1,2}:\d{2}[.,]\d{1,3}""")

        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLineIdx = lines.indexOfFirst { timeRegex.containsMatchIn(it) }
            if (timeLineIdx != -1 && timeLineIdx + 1 < lines.size) {
                val times = lines[timeLineIdx].split("-->").map { it.trim().replace(",", ".") }
                val start = normalizeTime(times[0])
                val end = normalizeTime(times[1].split(" ")[0])
                val text = lines.subList(timeLineIdx + 1, lines.size)
                    .joinToString("\\N")
                    .replace(Regex("<[^>]*>"), "")
                sb.appendLine("Dialogue: 0,$start,$end,Default,,0,0,0,,$text")
            }
        }
        return sb.toString()
    }

    private fun normalizeTime(t: String): String {
        val clean = t.trim()
        val parts = clean.split(":")
        return when (parts.size) {
            2 -> {
                val m = parts[0].padStart(2, '0')
                val secParts = parts[1].split(".")
                val s = secParts[0].padStart(2, '0')
                val cs = (secParts.getOrElse(1) { "00" } + "00").take(2)
                "0:$m:$s.$cs"
            }
            3 -> {
                val h = parts[0].trimStart('0').ifEmpty { "0" }
                val m = parts[1].padStart(2, '0')
                val secParts = parts[2].split(".")
                val s = secParts[0].padStart(2, '0')
                val cs = (secParts.getOrElse(1) { "00" } + "00").take(2)
                "$h:$m:$s.$cs"
            }
            else -> "0:00:00.00"
        }
    }

    private fun parseAssToCues(assContent: String): List<SubtitleCue> {
        val result = mutableListOf<SubtitleCue>()
        for (line in assContent.lines()) {
            val trimmed = line.trimStart()
            if (trimmed.startsWith("Dialogue:")) {
                val cols = trimmed.substring(9).split(",")
                if (cols.size >= 10) {
                    val start = parseAssTimeToSec(cols[1])
                    val end = parseAssTimeToSec(cols[2])
                    val cleanText = cols.subList(9, cols.size).joinToString(",")
                        .replace(Regex("""\{[^}]*\}"""), "")
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .trim()
                    if (cleanText.isNotEmpty()) {
                        result.add(SubtitleCue(start, end, cleanText))
                    }
                }
            }
        }
        return result
    }

    private fun parseAssTimeToSec(t: String): Double {
        val parts = t.trim().split(":")
        if (parts.size != 3) return 0.0
        val h = parts[0].toDoubleOrNull() ?: 0.0
        val m = parts[1].toDoubleOrNull() ?: 0.0
        val s = parts[2].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + m * 60.0 + s
    }

    private fun translateAssWithGemini(assContent: String) {
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            showApiKeyDialog()
            return
        }

        Toast.makeText(this, "한국어 자막 번역 중...", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            try {
                val lines = assContent.lines().toMutableList()
                val dialogueIndices = mutableListOf<Int>()
                val originalTexts = mutableListOf<String>()

                for (i in lines.indices) {
                    val trimmed = lines[i].trimStart()
                    if (trimmed.startsWith("Dialogue:")) {
                        val cols = trimmed.substring(9).split(",")
                        if (cols.size >= 10) {
                            dialogueIndices.add(i)
                            originalTexts.add(cols.subList(9, cols.size).joinToString(","))
                        }
                    }
                }

                if (originalTexts.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "번역할 자막 대사를 찾지 못했습니다.", Toast.LENGTH_SHORT).show()
                    }
                    return@launch
                }

                val systemPrompt = """
                    You are a professional anime subtitle translator translating from ANY source language (English, Japanese, Chinese, Spanish, etc.) into natural Korean.
                    Follow these strict rules:
                    1. Faithful yet natural dialogue: Translate the original meaning accurately without excessive paraphrasing, using natural Korean conversational tone (구어체) fitting the character's context and relationship.
                    2. East Asian Name Order: For Japanese or Korean character names written in Western order (Given Name + Family Name), convert them to Family Name + Given Name order (e.g., "Tanjiro Kamado" -> "카마도 탄지로", "Satoru Gojo" -> "고죠 사토루"). Preserve honorifics naturally when appropriate (e.g., -san -> ~씨, -kun -> ~군, -chan -> ~짱, senpai -> 선배).
                    3. Formatting: Keep ASS tags such as {\i1} or \N intact.
                    4. Output ONLY a valid JSON array of translated Korean strings matching the exact count and order of the input array.
                """.trimIndent()

                val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$GEMINI_MODEL:generateContent"

                val chunkSize = 120
                for (startIdx in originalTexts.indices step chunkSize) {
                    val endIdx = minOf(startIdx + chunkSize, originalTexts.size)
                    val batch = originalTexts.subList(startIdx, endIdx)

                    val requestJson = JSONObject().apply {
                        put("systemInstruction", JSONObject().apply {
                            put("parts", JSONArray().apply {
                                put(JSONObject().put("text", systemPrompt))
                            })
                        })
                        put("contents", JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("parts", JSONArray().apply {
                                    put(JSONObject().put("text", JSONArray(batch).toString()))
                                })
                            })
                        })
                        put("generationConfig", JSONObject().apply {
                            put("temperature", 0.2)
                            put("responseMimeType", "application/json")
                        })
                    }

                    val req = Request.Builder()
                        .url(endpoint)
                        .addHeader("x-goog-api-key", apiKey)
                        .addHeader("Content-Type", "application/json")
                        .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                    val responseStr = executeWithRetry(req)

                    val contentStr = JSONObject(responseStr)
                        .getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                        .trim()
                        .removePrefix("```json")
                        .removeSuffix("```")
                        .trim()

                    val translatedArray = JSONArray(contentStr)

                    for (j in 0 until translatedArray.length()) {
                        if (startIdx + j < dialogueIndices.size) {
                            val lineIdx = dialogueIndices[startIdx + j]
                            val cols = lines[lineIdx].trimStart().substring(9).split(",").toMutableList()
                            val head = cols.subList(0, 9).joinToString(",")
                            lines[lineIdx] = "Dialogue:$head,${translatedArray.getString(j)}"
                        }
                    }

                    val partialAss = lines.joinToString("\n")
                    val parsedPartial = parseAssToCues(partialAss)
                    withContext(Dispatchers.Main) {
                        activeCues = parsedPartial
                        enableHideOriginalSubtitlesFlag()
                    }

                    if (endIdx < originalTexts.size) {
                        delay(4000)
                    }
                }

                rawAssContent = lines.joinToString("\n")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "한국어 자막 번역 완료! (총 ${originalTexts.size}줄)", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "번역 오류: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private suspend fun executeWithRetry(req: Request): String {
        var lastError = ""
        for (attempt in 1..3) {
            httpClient.newCall(req).execute().use { resp ->
                val bodyText = resp.body?.string() ?: ""
                if (resp.isSuccessful) return bodyText

                val apiErrMsg = try {
                    JSONObject(bodyText).getJSONObject("error").getString("message")
                } catch (_: Exception) {
                    resp.message
                }
                lastError = "HTTP ${resp.code}: $apiErrMsg"

                if (resp.code == 429 && attempt < 3) {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "무료 한도 대기로 15초 후 자동 재시도합니다... ($attempt/3)", Toast.LENGTH_SHORT).show()
                    }
                    delay(15000)
                } else {
                    throw Exception(lastError)
                }
            }
        }
        throw Exception(lastError)
    }

    private fun hideSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, fullscreenContainer).let { controller ->
            controller.hide(WindowInsetsCompat.Type.systemBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun showSystemUI() {
        WindowCompat.setDecorFitsSystemWindows(window, true)
        WindowInsetsControllerCompat(window, fullscreenContainer)
            .show(WindowInsetsCompat.Type.systemBars())
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
