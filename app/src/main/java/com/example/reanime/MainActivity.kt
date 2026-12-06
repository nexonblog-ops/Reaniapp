package com.example.reanime

import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Html
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "reanime_prefs"
        private const val START_URL = "https://reanime.cz/"
        private const val ANICIA_URL = "https://anicia.kr/"
        private const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"
        private const val PICK_SUBTITLE_REQUEST = 9001

        private const val KEY_SUB_ENABLED = "sub_enabled"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_SUB_FONT_SP = "sub_font_sp"
        private const val KEY_SUB_OFFSET_MS = "sub_offset_ms"
        private const val KEY_SUB_Y_OFFSET_DP = "sub_y_offset_dp"
        private const val KEY_AUTO_CLOSE_SEC = "auto_close_sec"
        private const val KEY_RECENT_SUBS = "recent_subs_json"
    }

    data class SubtitleCue(
        val index: Int,
        val startMs: Long,
        val endMs: Long,
        val originalText: String
    )

    data class RecentSubtitleItem(
        val title: String,
        val sourceUrlOrUri: String,
        val cueCount: Int
    )

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newCachedThreadPool()

    private lateinit var prefs: SharedPreferences
    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var subtitleOverlay: TextView
    private lateinit var plusButton: TextView
    private lateinit var controlPanelCard: LinearLayout

    private lateinit var statusHeaderText: TextView
    private lateinit var subSourceSummaryText: TextView
    private lateinit var subToggleBtn: TextView
    private lateinit var recentBtn: TextView
    private lateinit var aiStatusText: TextView
    private lateinit var syncValueText: TextView
    private lateinit var sizePosValueText: TextView

    private var customVideoView: View? = null
    private var customVideoCallback: WebChromeClient.CustomViewCallback? = null

    private var currentSubEnabled = true
    private var currentApiKey = ""
    private var currentGeminiModel = DEFAULT_GEMINI_MODEL
    private var currentSubFontSp = 20f
    private var currentSubOffsetMs = 0
    private var currentSubYOffsetDp = 0
    private var currentAutoCloseSec = 5
    private var systemBottomInsetPx = 0

    private var isPanelOpen = false
    private var currentPageIndex = 0
    private val pageContainers = arrayOfNulls<View>(3)
    private val tabButtons = arrayOfNulls<TextView>(3)

    private var currentCues: List<SubtitleCue> = emptyList()
    private var currentTrackKey: String = ""
    private var currentSubtitleSourceLabel: String = "적용된 자막 없음 (.ass / .srt / .smi / .zip)"
    private var lastPageUrl: String = ""
    private var lastAppliedCueText: String = ""
    private var lastVideoTimeMs: Long = 0L
    private var lastVideoPlaying: Boolean = false
    private var lastPollWallMs: Long = 0L

    private val recentSubtitles = mutableListOf<RecentSubtitleItem>()
    private val translatedCache = mutableMapOf<String, String>()
    private val retranslatedOnceKeys = mutableSetOf<String>()
    private val pendingBatchKeys = mutableSetOf<String>()

    private val autoCloseRunnable = Runnable {
        if (isPanelOpen) {
            setPanelOpen(false)
        }
    }

    private val subtitleTickerRunnable = object : Runnable {
        override fun run() {
            if (currentSubEnabled && currentCues.isNotEmpty()) {
                val nowWall = System.currentTimeMillis()
                val elapsed = if (lastVideoPlaying && lastPollWallMs > 0L) {
                    (nowWall - lastPollWallMs).coerceAtLeast(0L)
                } else {
                    0L
                }
                renderSubtitleAt(lastVideoTimeMs + elapsed + currentSubOffsetMs)
            } else if (!currentSubEnabled || currentCues.isEmpty()) {
                if (currentCues.isEmpty()) hideSubtitleText()
            }
            mainHandler.postDelayed(this, 100L)
        }
    }

    private val mediaPollRunnable = object : Runnable {
        override fun run() {
            if (::webView.isInitialized) {
                webView.evaluateJavascript(
                    """
                    (function() {
                        try {
                            var href = location.href || '';
                            var vids = Array.prototype.slice.call(document.querySelectorAll('video'));
                            vids.sort(function(a, b) {
                                var ra = a.getBoundingClientRect();
                                var rb = b.getBoundingClientRect();
                                return (rb.width * rb.height) - (ra.width * ra.height);
                            });
                            var v = vids[0] || null;
                            var tracks = [];
                            var allTracks = Array.prototype.slice.call(document.querySelectorAll('track'));
                            for (var i = 0; i < allTracks.length; i++) {
                                var t = allTracks[i];
                                var activeCue = '';
                                if (t.track && t.track.activeCues && t.track.activeCues.length > 0) {
                                    var parts = [];
                                    for (var c = 0; c < t.track.activeCues.length; c++) {
                                        if (t.track.activeCues[c].text) parts.push(t.track.activeCues[c].text);
                                    }
                                    activeCue = parts.join('\n');
                                }
                                tracks.push({
                                    src: t.src || (t.track && t.track.src) || '',
                                    label: t.label || (t.track && t.track.label) || '',
                                    srclang: t.srclang || (t.track && t.track.language) || '',
                                    mode: t.track ? t.track.mode : '',
                                    activeCue: activeCue
                                });
                            }
                            if (!v) {
                                return JSON.stringify({ href: href, hasVideo: false, tracks: tracks });
                            }
                            return JSON.stringify({
                                href: href,
                                hasVideo: true,
                                currentTime: v.currentTime || 0,
                                paused: !!v.paused,
                                src: v.currentSrc || v.src || '',
                                tracks: tracks
                            });
                        } catch (e) {
                            return JSON.stringify({ hasVideo: false, error: String(e) });
                        }
                    })();
                    """.trimIndent()
                ) { raw ->
                    handleMediaPollResult(raw)
                }
            }
            mainHandler.postDelayed(this, 500L)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        loadPreferences()

        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            setBackgroundColor(Color.BLACK)
        }

        setupWebView(webView)
        rootContainer.addView(webView)

        subtitleOverlay = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                bottomMargin = dp(104)
                leftMargin = dp(18)
                rightMargin = dp(18)
            }
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, currentSubFontSp)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = createRoundRectBackground(Color.argb(188, 10, 12, 16), Color.TRANSPARENT, 10f)
            visibility = View.GONE
            elevation = dp(6).toFloat()
        }
        rootContainer.addView(subtitleOverlay)

        plusButton = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(60),
                dp(60),
                Gravity.BOTTOM or Gravity.END
            ).apply {
                bottomMargin = dp(24)
                rightMargin = dp(18)
            }
            text = "+"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            background = createCircleBackground(Color.parseColor("#E0181A20"), Color.parseColor("#66FFFFFF"))
            elevation = dp(14).toFloat()
            setOnClickListener {
                setPanelOpen(!isPanelOpen)
            }
        }
        rootContainer.addView(plusButton)

        buildControlPanel()
        rootContainer.addView(controlPanelCard)

        setContentView(rootContainer)
        applySystemBarsBehavior()
        applySubtitlePosition()

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            systemBottomInsetPx = sysBars.bottom
            (plusButton.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = sysBars.bottom + dp(20)
                rightMargin = sysBars.right + dp(16)
                plusButton.layoutParams = this
            }
            (controlPanelCard.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = sysBars.bottom + dp(90)
                controlPanelCard.layoutParams = this
            }
            applySubtitlePosition(sysBars.bottom)
            insets
        }

        val targetUrl = intent?.dataString?.takeIf { it.startsWith("http") } ?: START_URL
        lastPageUrl = targetUrl
        webView.loadUrl(targetUrl)

        mainHandler.post(mediaPollRunnable)
        mainHandler.post(subtitleTickerRunnable)
    }

    private fun loadPreferences() {
        currentSubEnabled = prefs.getBoolean(KEY_SUB_ENABLED, true)
        currentApiKey = prefs.getString(KEY_API_KEY, "") ?: ""
        currentGeminiModel = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL
        currentSubFontSp = prefs.getFloat(KEY_SUB_FONT_SP, 20f).coerceIn(12f, 32f)
        currentSubOffsetMs = prefs.getInt(KEY_SUB_OFFSET_MS, 0).coerceIn(-30000, 30000)
        currentSubYOffsetDp = prefs.getInt(KEY_SUB_Y_OFFSET_DP, 0).coerceIn(-220, 40)
        currentAutoCloseSec = prefs.getInt(KEY_AUTO_CLOSE_SEC, 5).coerceIn(3, 10)

        recentSubtitles.clear()
        val recentRaw = prefs.getString(KEY_RECENT_SUBS, "[]") ?: "[]"
        try {
            val arr = JSONArray(recentRaw)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val title = item.optString("title", "")
                val src = item.optString("src", "")
                val count = item.optInt("count", 0)
                if (title.isNotBlank() && src.isNotBlank()) {
                    recentSubtitles.add(RecentSubtitleItem(title, src, count))
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun savePreferences() {
        val arr = JSONArray()
        for (item in recentSubtitles.take(10)) {
            arr.put(JSONObject().apply {
                put("title", item.title)
                put("src", item.sourceUrlOrUri)
                put("count", item.cueCount)
            })
        }
        prefs.edit()
            .putBoolean(KEY_SUB_ENABLED, currentSubEnabled)
            .putString(KEY_API_KEY, currentApiKey)
            .putString(KEY_GEMINI_MODEL, currentGeminiModel)
            .putFloat(KEY_SUB_FONT_SP, currentSubFontSp)
            .putInt(KEY_SUB_OFFSET_MS, currentSubOffsetMs)
            .putInt(KEY_SUB_Y_OFFSET_DP, currentSubYOffsetDp)
            .putInt(KEY_AUTO_CLOSE_SEC, currentAutoCloseSec)
            .putString(KEY_RECENT_SUBS, arr.toString())
            .apply()
    }

    private fun recordRecentSubtitle(title: String, source: String, cueCount: Int) {
        recentSubtitles.removeAll { it.sourceUrlOrUri == source }
        recentSubtitles.add(0, RecentSubtitleItem(title, source, cueCount))
        if (recentSubtitles.size > 10) {
            recentSubtitles.subList(10, recentSubtitles.size).clear()
        }
        savePreferences()
        updateSubtitleUiLabels()
    }

    private fun applySubtitlePosition(extraBottom: Int = 0) {
        if (!::subtitleOverlay.isInitialized) return
        val sysBottom = extraBottom.takeIf { it > 0 } ?: systemBottomInsetPx
        (subtitleOverlay.layoutParams as FrameLayout.LayoutParams).apply {
            bottomMargin = (sysBottom + dp(104) - dp(currentSubYOffsetDp)).coerceAtLeast(dp(16))
            subtitleOverlay.layoutParams = this
        }
        if (::sizePosValueText.isInitialized) {
            val yLabel = if (currentSubYOffsetDp >= 0) "+${currentSubYOffsetDp}dp" else "${currentSubYOffsetDp}dp"
            sizePosValueText.text = "크기: ${currentSubFontSp.roundToInt()}sp | 위치: $yLabel (초기화)"
        }
    }

    private fun updateSyncValueLabel() {
        if (!::syncValueText.isInitialized) return
        val sec = currentSubOffsetMs / 1000.0
        val sign = if (sec > 0.0) "+" else ""
        val formatted = if (kotlin.math.abs(sec) < 0.05) "0.0" else String.format("%.1f", sec)
        syncValueText.text = "싱크: $sign${formatted}s (터치 시 초기화)"
    }

    private fun updateSubtitleUiLabels() {
        if (::subToggleBtn.isInitialized) {
            subToggleBtn.text = if (currentSubEnabled) "끄기" else "켜기"
            subToggleBtn.background = createRoundRectBackground(
                if (currentSubEnabled) Color.parseColor("#8C2D2D") else Color.parseColor("#1D4ED8"),
                Color.parseColor("#33FFFFFF"),
                6f
            )
        }
        if (::recentBtn.isInitialized) {
            recentBtn.text = "최근(${recentSubtitles.size})"
        }
        if (::subSourceSummaryText.isInitialized) {
            subSourceSummaryText.text = if (currentSubEnabled) {
                currentSubtitleSourceLabel
            } else {
                "자막 오버레이 꺼짐 (.ass / .srt / .smi / .zip)"
            }
        }
        if (::aiStatusText.isInitialized) {
            aiStatusText.text = if (currentApiKey.isNotBlank()) {
                "Gemini API 연결됨 ($currentGeminiModel)"
            } else {
                "Reanime 자막 자동 감지 대기중"
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView(wv: WebView) {
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mediaPlaybackRequiresUserGesture = false
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            cacheMode = WebSettings.LOAD_DEFAULT
            userAgentString = userAgentString.replace("; wv", "")
        }

        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)

        wv.addJavascriptInterface(SubtitleBridge(), "AndroidSubBridge")

        wv.webChromeClient = object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customVideoView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customVideoView = view
                customVideoCallback = callback
                rootContainer.addView(
                    view,
                    FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                )
                controlPanelCard.bringToFront()
                plusButton.bringToFront()
                subtitleOverlay.bringToFront()
                setSystemBarsHidden(true)
            }

            override fun onHideCustomView() {
                customVideoView?.let { rootContainer.removeView(it) }
                customVideoView = null
                customVideoCallback?.onCustomViewHidden()
                customVideoCallback = null
                setSystemBarsHidden(false)
            }
        }

        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") {
                    return false
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    true
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectTrackHookScript()
            }
        }
    }

    private fun injectTrackHookScript() {
        if (!::webView.isInitialized) return
        webView.evaluateJavascript(
            """
            (function() {
                if (window.__reanimeTrackHooked) return;
                window.__reanimeTrackHooked = true;
                function notifyTrack(url, label, lang) {
                    if (!url || !window.AndroidSubBridge) return;
                    try {
                        window.AndroidSubBridge.onSubtitleTrackDetected(String(url), String(label || ''), String(lang || ''));
                    } catch (e) {}
                }
                var origSetAttribute = Element.prototype.setAttribute;
                Element.prototype.setAttribute = function(name, value) {
                    var res = origSetAttribute.apply(this, arguments);
                    if (this.tagName === 'TRACK' && String(name).toLowerCase() === 'src') {
                        notifyTrack(value, this.label, this.srclang);
                    }
                    return res;
                };
                var observer = new MutationObserver(function(mutations) {
                    mutations.forEach(function(m) {
                        m.addedNodes.forEach(function(node) {
                            if (node.tagName === 'TRACK' && node.src) {
                                notifyTrack(node.src, node.label, node.srclang);
                            } else if (node.querySelectorAll) {
                                var ts = node.querySelectorAll('track[src]');
                                for (var i = 0; i < ts.length; i++) {
                                    notifyTrack(ts[i].src, ts[i].label, ts[i].srclang);
                                }
                            }
                        });
                    });
                });
                if (document.documentElement) {
                    observer.observe(document.documentElement, { childList: true, subtree: true });
                }
            })();
            """.trimIndent(),
            null
        )
    }

    private inner class SubtitleBridge {
        @JavascriptInterface
        fun onSubtitleTrackDetected(url: String, label: String, lang: String) {
            if (!currentSubEnabled || url.isBlank()) return
            val fullUrl = resolveUrl(START_URL, url)
            if (fullUrl == currentTrackKey) return
            currentTrackKey = fullUrl
            fetchAndParseSubtitleUrl(fullUrl, "웹 자막 감지됨")
        }
    }

    private fun handleMediaPollResult(rawJson: String?) {
        if (rawJson.isNullOrBlank() || rawJson == "null") return
        val clean = rawJson.trim().removeSurrounding("\"")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
        try {
            val obj = JSONObject(clean)
            val href = obj.optString("href", "")
            if (href.isNotBlank() && lastPageUrl.isNotBlank() && href != lastPageUrl && currentCues.isNotEmpty()) {
                currentCues = emptyList()
                currentTrackKey = ""
                retranslatedOnceKeys.clear()
                currentSubtitleSourceLabel = "새 페이지 이동 — 자막 초기화됨"
                if (::statusHeaderText.isInitialized) {
                    statusHeaderText.text = "준비 완료"
                }
                hideSubtitleText()
                updateSubtitleUiLabels()
            }
            if (href.isNotBlank()) {
                lastPageUrl = href
            }

            if (!obj.optBoolean("hasVideo", false)) {
                lastVideoPlaying = false
                return
            }
            val posSec = obj.optDouble("currentTime", 0.0)
            lastVideoTimeMs = (posSec * 1000.0).toLong()
            lastVideoPlaying = !obj.optBoolean("paused", true)
            lastPollWallMs = System.currentTimeMillis()

            val tracks = obj.optJSONArray("tracks") ?: JSONArray()
            var pickedUrl: String? = null
            var fallbackActiveCue = ""

            for (i in 0 until tracks.length()) {
                val t = tracks.optJSONObject(i) ?: continue
                val src = t.optString("src", "")
                val mode = t.optString("mode", "")
                val activeCue = t.optString("activeCue", "")
                if (activeCue.isNotBlank() && fallbackActiveCue.isBlank()) {
                    fallbackActiveCue = activeCue
                }
                if (src.isNotBlank() && (mode == "showing" || pickedUrl == null)) {
                    pickedUrl = resolveUrl(START_URL, src)
                    if (mode == "showing") break
                }
            }

            if (!pickedUrl.isNullOrBlank() && pickedUrl != currentTrackKey) {
                currentTrackKey = pickedUrl
                fetchAndParseSubtitleUrl(pickedUrl, "트랙 자막 불러옴")
            } else if (currentCues.isEmpty() && fallbackActiveCue.isNotBlank() && currentSubEnabled) {
                val normalized = cleanSubtitleLine(fallbackActiveCue)
                if (hasResidualEnglish(normalized) && currentApiKey.isNotBlank()) {
                    requestGeminiTranslation(listOf(normalized), isRetranslate = false) { map ->
                        mainHandler.post {
                            showSubtitleText(map[normalized] ?: normalized)
                        }
                    }
                } else {
                    showSubtitleText(normalized)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun loadSubtitleFromAnicia() {
        currentSubEnabled = true
        savePreferences()
        updateSubtitleUiLabels()
        statusHeaderText.text = "애니시아 검색 중..."
        subSourceSummaryText.text = "애니시아 자막(.ass/.srt/.smi/.zip) 탐색 중..."

        ioExecutor.execute {
            try {
                var pageTitle = ""
                val candidateUrls = linkedSetOf<String>()
                val latch = CountDownLatch(1)

                mainHandler.post {
                    if (::webView.isInitialized) {
                        webView.evaluateJavascript(
                            """
                            (function() {
                                var title = document.title || '';
                                var h1 = document.querySelector('h1, h2, .anime-title, .title');
                                if (h1 && h1.textContent) title = h1.textContent.trim() || title;
                                var urls = [];
                                var els = document.querySelectorAll('a[href], track[src], source[src], video[src]');
                                for (var i = 0; i < els.length; i++) {
                                    var u = els[i].href || els[i].src || '';
                                    if (!u) continue;
                                    if (/anicia|\.vtt|\.srt|\.ass|\.smi|\.zip/i.test(u)) {
                                        urls.push(u);
                                    }
                                }
                                return JSON.stringify({ title: title, urls: urls });
                            })();
                            """.trimIndent()
                        ) { raw ->
                            try {
                                val c = raw?.trim()?.removeSurrounding("\"")
                                    ?.replace("\\\"", "\"")?.replace("\\\\", "\\").orEmpty()
                                val obj = JSONObject(c)
                                pageTitle = obj.optString("title", "")
                                val arr = obj.optJSONArray("urls") ?: JSONArray()
                                for (k in 0 until arr.length()) {
                                    val u = arr.optString(k, "")
                                    if (u.isNotBlank()) candidateUrls.add(resolveUrl(START_URL, u))
                                }
                            } catch (_: Exception) {
                            } finally {
                                latch.countDown()
                            }
                        }
                    } else {
                        latch.countDown()
                    }
                }
                latch.await(3, TimeUnit.SECONDS)

                for (u in candidateUrls) {
                    if (Regex(".*\\.(vtt|srt|ass|ssa|smi|zip)(\\?.*)?$", RegexOption.IGNORE_CASE).matches(u)) {
                        fetchAndParseSubtitleUrl(u, "애니시아 자막 적용됨")
                        return@execute
                    }
                }

                val searchBase = if (pageTitle.isNotBlank()) {
                    "$ANICIA_URL?s=${URLEncoder.encode(pageTitle, "UTF-8")}"
                } else {
                    candidateUrls.firstOrNull() ?: ANICIA_URL
                }

                val html = httpGetText(searchBase) ?: httpGetText(ANICIA_URL)
                if (!html.isNullOrBlank()) {
                    val directSubRegex = Regex(
                        """https?://[^\s"'<>]+\.(?:ass|srt|vtt|smi|zip)(?:\?[^\s"'<>]*)?|["'](/[^"'<>]+\.(?:ass|srt|vtt|smi|zip)(?:\?[^"'<>]*)?)["']""",
                        RegexOption.IGNORE_CASE
                    )
                    val directMatch = directSubRegex.find(html)
                    if (directMatch != null) {
                        val rawUrl = directMatch.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                            ?: directMatch.value
                        val resolved = resolveUrl(ANICIA_URL, rawUrl)
                        fetchAndParseSubtitleUrl(resolved, "애니시아 자막 적용됨")
                        return@execute
                    }

                    val postLink = Regex("""href=["'](https?://anicia\.kr/[^"'#?]+|/[^"'#?]+)["']""", RegexOption.IGNORE_CASE)
                        .findAll(html)
                        .map { it.groupValues[1] }
                        .firstOrNull { !it.contains("/wp-admin") && !it.contains("/tag/") && !it.contains("/category/") }
                    if (!postLink.isNullOrBlank()) {
                        val postHtml = httpGetText(resolveUrl(ANICIA_URL, postLink))
                        if (!postHtml.isNullOrBlank()) {
                            val subMatch = directSubRegex.find(postHtml)
                            if (subMatch != null) {
                                val rawUrl = subMatch.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
                                    ?: subMatch.value
                                fetchAndParseSubtitleUrl(resolveUrl(ANICIA_URL, rawUrl), "애니시아 자막 적용됨")
                                return@execute
                            }
                        }
                    }
                }

                mainHandler.post {
                    statusHeaderText.text = "자막 없음"
                    currentSubtitleSourceLabel = "애니시아 자막 없음 ('파일' 또는 'AI 번역 시작' 사용)"
                    updateSubtitleUiLabels()
                    Toast.makeText(
                        this@MainActivity,
                        "애니시아에서 자막(.ass/.srt/.smi/.zip)을 찾지 못했습니다.",
                        Toast.LENGTH_SHORT
                    ).show()
                }
            } catch (_: Exception) {
                mainHandler.post {
                    statusHeaderText.text = "연결 오류"
                    currentSubtitleSourceLabel = "애니시아 연결 실패 — '파일' 또는 'AI 번역 시작' 사용"
                    updateSubtitleUiLabels()
                }
            }
        }
    }

    private fun showRecentSubtitlesDialog() {
        if (recentSubtitles.isEmpty()) {
            Toast.makeText(this, "최근 불러온 자막이 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        val labels = recentSubtitles.map { "${it.title} (${it.cueCount}줄)" }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("최근 자막")
            .setItems(labels) { _, which ->
                val item = recentSubtitles.getOrNull(which) ?: return@setItems
                if (item.sourceUrlOrUri.startsWith("http")) {
                    fetchAndParseSubtitleUrl(item.sourceUrlOrUri, item.title)
                } else {
                    val parsedUri = Uri.parse(item.sourceUrlOrUri) ?: return@setItems
                    loadSubtitleFromUri(parsedUri, recordHistory = false)
                }
            }
            .setNegativeButton("닫기", null)
            .show()
    }

    private fun startSubtitleFilePicker() {
        val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = "*/*"
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, PICK_SUBTITLE_REQUEST)
        } catch (_: Exception) {
            Toast.makeText(this, "파일 선택기를 열 수 없습니다.", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == PICK_SUBTITLE_REQUEST && resultCode == Activity.RESULT_OK) {
            val uri: Uri = data?.data ?: return
            try {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (_: Exception) {
            }
            loadSubtitleFromUri(uri, recordHistory = true)
        }
    }

    private fun loadSubtitleFromUri(uri: Uri, recordHistory: Boolean) {
        ioExecutor.execute {
            try {
                val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@execute
                val rawName = uri.lastPathSegment.orEmpty().substringAfterLast('/').substringAfterLast(':')
                val fileName = if (rawName.isNotBlank()) rawName else "자막파일"
                val parsed = parseSubtitleBytes(bytes, fileName.lowercase())
                mainHandler.post {
                    if (parsed.isNotEmpty()) {
                        currentCues = parsed
                        currentSubEnabled = true
                        currentSubtitleSourceLabel = "$fileName (${parsed.size}줄)"
                        statusHeaderText.text = "자막 적용됨"
                        savePreferences()
                        updateSubtitleUiLabels()
                        if (recordHistory) {
                            recordRecentSubtitle(fileName, uri.toString(), parsed.size)
                        }
                        triggerTranslationIfNeeded(parsed)
                        Toast.makeText(this, "$fileName (${parsed.size}줄) 적용 완료", Toast.LENGTH_SHORT).show()
                    } else {
                        Toast.makeText(this, "지원하지 않거나 비어 있는 자막 파일입니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (_: Exception) {
                mainHandler.post {
                    Toast.makeText(this, "자막 파일을 읽지 못했습니다.", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun fetchAndParseSubtitleUrl(trackUrl: String, sourceLabel: String) {
        ioExecutor.execute {
            try {
                val bytes = httpGetBytes(trackUrl) ?: return@execute
                val parsed = parseSubtitleBytes(bytes, trackUrl.lowercase())
                if (parsed.isEmpty()) return@execute

                val fileName = trackUrl.substringBefore('?').substringAfterLast('/').ifBlank { sourceLabel }
                mainHandler.post {
                    currentCues = parsed
                    currentSubEnabled = true
                    currentSubtitleSourceLabel = "$fileName (${parsed.size}줄)"
                    statusHeaderText.text = "자막 적용됨"
                    savePreferences()
                    updateSubtitleUiLabels()
                    recordRecentSubtitle(fileName, trackUrl, parsed.size)
                    triggerTranslationIfNeeded(parsed)
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun triggerTranslationIfNeeded(cues: List<SubtitleCue>) {
        if (currentApiKey.isNotBlank()) {
            val needKo = cues.map { it.originalText }
                .filter { hasResidualEnglish(it) }
                .distinct()
            if (needKo.isNotEmpty()) {
                translateCuesInBatches(needKo, isRetranslate = false)
            }
        }
    }

    private fun parseSubtitleBytes(bytes: ByteArray, hintName: String): List<SubtitleCue> {
        if (hintName.endsWith(".zip") || (bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte())) {
            val entries = mutableListOf<Pair<String, ByteArray>>()
            ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    if (!entry.isDirectory) {
                        val name = entry.name.lowercase()
                        if (name.endsWith(".ass") || name.endsWith(".ssa") || name.endsWith(".srt") ||
                            name.endsWith(".vtt") || name.endsWith(".smi")
                        ) {
                            entries.add(name to zis.readBytes())
                        }
                    }
                    entry = zis.nextEntry
                }
            }
            entries.sortBy { (name, _) ->
                when {
                    name.contains("kor") || name.contains("ko") || name.contains("한글") || name.contains("한국") -> 0
                    name.endsWith(".ass") || name.endsWith(".ssa") -> 1
                    name.endsWith(".srt") -> 2
                    name.endsWith(".smi") -> 3
                    else -> 4
                }
            }
            for ((name, data) in entries) {
                val txt = decodeBytesSmart(data)
                val cues = normalizeAndSortCues(parseSubtitleText(txt, name))
                if (cues.isNotEmpty()) return cues
            }
            return emptyList()
        }
        val text = decodeBytesSmart(bytes)
        return normalizeAndSortCues(parseSubtitleText(text, hintName))
    }

    private fun decodeBytesSmart(bytes: ByteArray): String {
        val utf8 = String(bytes, StandardCharsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return try {
            String(bytes, charset("EUC-KR"))
        } catch (_: Exception) {
            utf8
        }
    }

    private fun parseSubtitleText(content: String, hintName: String): List<SubtitleCue> {
        val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
        if (hintName.endsWith(".ass") || hintName.endsWith(".ssa") || normalized.contains("[Events]")) {
            return parseAss(normalized)
        }
        if (hintName.endsWith(".smi") || normalized.contains("<SYNC", ignoreCase = true)) {
            return parseSmi(normalized)
        }
        return parseVttOrSrt(normalized)
    }

    private fun parseAss(content: String): List<SubtitleCue> {
        val cues = mutableListOf<SubtitleCue>()
        var idx = 0
        for (line in content.lines()) {
            if (!line.startsWith("Dialogue:")) continue
            val payload = line.removePrefix("Dialogue:")
            val parts = payload.split(",", limit = 10)
            if (parts.size < 10) continue
            val startMs = parseAssTimeMs(parts[1].trim()) ?: continue
            val endMs = parseAssTimeMs(parts[2].trim()) ?: continue
            val text = cleanSubtitleLine(parts[9].replace("\\N", "\n").replace("\\n", "\n"))
            if (text.isNotEmpty() && endMs > startMs) {
                cues.add(SubtitleCue(idx++, startMs, endMs, text))
            }
        }
        return cues
    }

    private fun parseAssTimeMs(raw: String): Long? {
        val m = Regex("(\\d+):(\\d{2}):(\\d{2})[.:](\\d{1,2})").find(raw) ?: return null
        val h = m.groupValues[1].toLongOrNull() ?: 0L
        val min = m.groupValues[2].toLongOrNull() ?: 0L
        val s = m.groupValues[3].toLongOrNull() ?: 0L
        val cs = m.groupValues[4].padEnd(2, '0').take(2).toLongOrNull() ?: 0L
        return ((h * 3600L) + (min * 60L) + s) * 1000L + cs * 10L
    }

    private fun parseSmi(content: String): List<SubtitleCue> {
        val syncRegex = Regex("<SYNC\\s+Start=(\\d+)[^>]*>(.*?)(?=(<SYNC|$))", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
        val matches = syncRegex.findAll(content).toList()
        val cues = mutableListOf<SubtitleCue>()
        var idx = 0
        for (i in matches.indices) {
            val startMs = matches[i].groupValues[1].toLongOrNull() ?: continue
            val endMs = if (i + 1 < matches.size) {
                matches[i + 1].groupValues[1].toLongOrNull() ?: (startMs + 3000L)
            } else {
                startMs + 3000L
            }
            val rawBody = matches[i].groupValues[2]
                .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
            val text = cleanSubtitleLine(rawBody)
            if (text.isNotEmpty() && text != "&nbsp;" && endMs > startMs) {
                cues.add(SubtitleCue(idx++, startMs, endMs, text))
            }
        }
        return cues
    }

    private fun parseVttOrSrt(content: String): List<SubtitleCue> {
        val blocks = content.split(Regex("\n\\s*\n"))
        val cues = mutableListOf<SubtitleCue>()
        val timeRangeRegex = Regex(
            "(\\d{1,2}:)?(\\d{2}):(\\d{2})[.,](\\d{1,3})\\s*-->\\s*(\\d{1,2}:)?(\\d{2}):(\\d{2})[.,](\\d{1,3})"
        )

        var idx = 0
        for (block in blocks) {
            val lines = block.lines().map { it.trimEnd() }.filter { it.isNotBlank() }
            if (lines.isEmpty()) continue
            if (lines[0].startsWith("WEBVTT") || lines[0].startsWith("NOTE") || lines[0].startsWith("STYLE")) {
                continue
            }

            var timeLineIndex = -1
            for (i in lines.indices) {
                if (timeRangeRegex.containsMatchIn(lines[i])) {
                    timeLineIndex = i
                    break
                }
            }
            if (timeLineIndex == -1 || timeLineIndex >= lines.lastIndex) continue

            val match = timeRangeRegex.find(lines[timeLineIndex]) ?: continue
            val startMs = toMillis(
                match.groupValues[1].removeSuffix(":").toLongOrNull() ?: 0L,
                match.groupValues[2].toLongOrNull() ?: 0L,
                match.groupValues[3].toLongOrNull() ?: 0L,
                match.groupValues[4].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
            )
            val endMs = toMillis(
                match.groupValues[5].removeSuffix(":").toLongOrNull() ?: 0L,
                match.groupValues[6].toLongOrNull() ?: 0L,
                match.groupValues[7].toLongOrNull() ?: 0L,
                match.groupValues[8].padEnd(3, '0').take(3).toLongOrNull() ?: 0L
            )

            val text = lines.subList(timeLineIndex + 1, lines.size)
                .joinToString("\n") { cleanSubtitleLine(it) }
                .trim()
            if (text.isNotEmpty() && endMs > startMs) {
                cues.add(SubtitleCue(idx++, startMs, endMs, text))
            }
        }
        return cues
    }

    private fun normalizeAndSortCues(rawCues: List<SubtitleCue>): List<SubtitleCue> {
        val sorted = rawCues.sortedWith(compareBy<SubtitleCue> { it.startMs }.thenBy { it.endMs })
        val result = mutableListOf<SubtitleCue>()
        var prev: SubtitleCue? = null
        var seq = 0
        for (cue in sorted) {
            var start = cue.startMs
            val end = cue.endMs.coerceAtLeast(start + 100L)
            if (prev != null && start < prev.endMs) {
                val overlap = prev.endMs - start
                if (overlap <= 150L) {
                    start = prev.endMs + 10L
                }
            }
            if (end > start) {
                val fixed = SubtitleCue(seq++, start, end, cue.originalText)
                result.add(fixed)
                prev = fixed
            }
        }
        return result
    }

    private fun toMillis(hours: Long, minutes: Long, seconds: Long, millis: Long): Long {
        return ((hours * 3600L) + (minutes * 60L) + seconds) * 1000L + millis
    }

    private fun hasResidualEnglish(text: String): Boolean {
        val stripped = text.replace(Regex("<[^>]*>"), "").trim()
        if (stripped.isEmpty()) return false
        val englishWords = Regex("[A-Za-z]{2,}").findAll(stripped).map { it.value.lowercase() }.toList()
        if (englishWords.isEmpty()) return false
        val hasHangul = stripped.any { it in '\uAC00'..'\uD7A3' }
        if (!hasHangul) return true
        val nonAllowed = englishWords.filter { it !in setOf("ai", "tv", "bgm", "ost", "op", "ed") }
        return nonAllowed.isNotEmpty()
    }

    private fun cleanSubtitleLine(raw: String): String {
        val plain = Html.fromHtml(raw, Html.FROM_HTML_MODE_LEGACY).toString()
        return plain
            .replace(Regex("<[^>]*>"), "")
            .replace(Regex("\\{\\\\[^}]*\\}"), "")
            .trim()
    }

    private fun renderSubtitleAt(posMs: Long) {
        val active = currentCues.filter { posMs >= it.startMs && posMs <= it.endMs }
        if (active.isEmpty()) {
            hideSubtitleText()
            return
        }

        val combinedOriginal = active.joinToString("\n") { it.originalText }.trim()
        val resolvedLines = active.map { cue ->
            val candidate = translatedCache[cue.originalText] ?: cue.originalText
            if (hasResidualEnglish(candidate) && currentApiKey.isNotBlank()) {
                val reKey = "re:${cue.originalText}"
                if (!retranslatedOnceKeys.contains(reKey)) {
                    retranslatedOnceKeys.add(reKey)
                    requestGeminiTranslation(listOf(candidate.ifBlank { cue.originalText }), isRetranslate = true) { map ->
                        val fixed = map[candidate.ifBlank { cue.originalText }]
                        if (!fixed.isNullOrBlank()) {
                            translatedCache[cue.originalText] = fixed
                            mainHandler.post {
                                val updated = active.joinToString("\n") { c ->
                                    translatedCache[c.originalText] ?: c.originalText
                                }.trim()
                                showSubtitleText(updated)
                            }
                        }
                    }
                }
            }
            candidate
        }

        val display = resolvedLines.joinToString("\n").trim().ifEmpty { combinedOriginal }
        showSubtitleText(display)
    }

    private fun translateCuesInBatches(lines: List<String>, isRetranslate: Boolean) {
        val batchSize = 25
        var i = 0
        while (i < lines.size) {
            val chunk = lines.subList(i, minOf(i + batchSize, lines.size))
                .filter { line ->
                    val cacheKey = if (isRetranslate) "re:$line" else line
                    !pendingBatchKeys.contains(cacheKey) &&
                        (isRetranslate || !translatedCache.containsKey(line) || hasResidualEnglish(translatedCache[line]!!))
                }
            if (chunk.isNotEmpty()) {
                requestGeminiTranslation(chunk, isRetranslate, null)
            }
            i += batchSize
        }
    }

    private fun requestGeminiTranslation(
        lines: List<String>,
        isRetranslate: Boolean,
        onComplete: ((Map<String, String>) -> Unit)? = null
    ) {
        val apiKey = currentApiKey.trim()
        if (apiKey.isEmpty() || lines.isEmpty()) {
            onComplete?.invoke(emptyMap())
            return
        }

        val batchKeys = lines.map { if (isRetranslate) "re:$it" else it }
        synchronized(pendingBatchKeys) {
            val toAdd = batchKeys.filter { !pendingBatchKeys.contains(it) }
            if (toAdd.isEmpty()) {
                onComplete?.invoke(emptyMap())
                return
            }
            pendingBatchKeys.addAll(toAdd)
        }

        ioExecutor.execute {
            val resultMap = mutableMapOf<String, String>()
            try {
                val inputArray = JSONArray()
                for (line in lines) {
                    inputArray.put(line)
                }

                val prompt = if (isRetranslate) {
                    """
                    Some English words or phrases remained in these Korean anime subtitle lines (e.g., Die, Naruto!).
                    Translate EVERY English word/phrase into natural Korean while keeping Korean text intact.
                    Return ONLY a valid JSON array of strings with the exact same length and order.
                    Input: ${inputArray}
                    """.trimIndent()
                } else {
                    """
                    Translate each subtitle item in the JSON array into natural, concise Korean anime subtitles.
                    Translate all English phrases completely into Korean without leaving English words behind.
                    Return ONLY a valid JSON array of strings with the exact same length and order.
                    Input: ${inputArray}
                    """.trimIndent()
                }

                val reqBody = JSONObject().apply {
                    put("contents", JSONArray().put(
                        JSONObject().put("parts", JSONArray().put(
                            JSONObject().put("text", prompt)
                        ))
                    ))
                    put("generationConfig", JSONObject().apply {
                        put("temperature", 0.2)
                        put("responseMimeType", "application/json")
                    })
                }

                val endpoint =
                    "https://generativelanguage.googleapis.com/v1beta/models/${currentGeminiModel}:generateContent?key=${
                        URLEncoder.encode(apiKey, "UTF-8")
                    }"
                val responseText = httpPostJson(endpoint, reqBody.toString())
                if (!responseText.isNullOrBlank()) {
                    val root = JSONObject(responseText)
                    val candidates = root.optJSONArray("candidates")
                    val firstPartText = candidates
                        ?.optJSONObject(0)
                        ?.optJSONObject("content")
                        ?.optJSONArray("parts")
                        ?.optJSONObject(0)
                        ?.optString("text", "")
                        .orEmpty()
                        .trim()
                        .removePrefix("```json")
                        .removePrefix("```")
                        .removeSuffix("```")
                        .trim()

                    val outArr = JSONArray(firstPartText)
                    for (idx in lines.indices) {
                        val srcLine = lines[idx]
                        val koLine = outArr.optString(idx, srcLine).trim().ifEmpty { srcLine }
                        translatedCache[srcLine] = koLine
                        resultMap[srcLine] = koLine
                    }
                } else {
                    for (line in lines) {
                        resultMap[line] = translatedCache[line] ?: line
                    }
                }
            } catch (_: Exception) {
                for (line in lines) {
                    resultMap[line] = translatedCache[line] ?: line
                }
            } finally {
                synchronized(pendingBatchKeys) {
                    pendingBatchKeys.removeAll(batchKeys.toSet())
                }
                onComplete?.invoke(resultMap)
            }
        }
    }

    private fun showSubtitleText(text: String) {
        if (!currentSubEnabled || text.isBlank()) {
            hideSubtitleText()
            return
        }
        if (text != lastAppliedCueText || subtitleOverlay.visibility != View.VISIBLE) {
            lastAppliedCueText = text
            subtitleOverlay.text = text
            subtitleOverlay.visibility = View.VISIBLE
            subtitleOverlay.bringToFront()
        }
    }

    private fun hideSubtitleText() {
        if (subtitleOverlay.visibility != View.GONE) {
            subtitleOverlay.visibility = View.GONE
            lastAppliedCueText = ""
        }
    }

    private fun buildControlPanel() {
        controlPanelCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            ).apply {
                leftMargin = dp(8)
                rightMargin = dp(8)
                bottomMargin = dp(90)
            }
            background = createRoundRectBackground(
                Color.parseColor("#F5101216"),
                Color.parseColor("#28FFFFFF"),
                12f
            )
            setPadding(dp(12), dp(10), dp(12), dp(12))
            visibility = View.GONE
            elevation = dp(12).toFloat()
            isClickable = true
        }

        val headerRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            )
        }

        statusHeaderText = TextView(this).apply {
            text = "준비 완료"
            setTextColor(Color.parseColor("#60A5FA"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "닫기 ✕"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
            setPadding(dp(10), dp(5), dp(10), dp(5))
            background = createRoundRectBackground(Color.parseColor("#24FFFFFF"), Color.parseColor("#33FFFFFF"), 6f)
            setOnClickListener { setPanelOpen(false) }
        }

        headerRow.addView(statusHeaderText)
        headerRow.addView(closeBtn)
        controlPanelCard.addView(headerRow)

        val tabTitles = listOf("자막", "싱크·화면", "API 키")
        val tabBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                bottomMargin = dp(10)
            }
        }

        for (i in 0..2) {
            val btn = TextView(this).apply {
                text = tabTitles[i]
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) leftMargin = dp(8)
                }
                setOnClickListener {
                    selectPanelPage(i)
                    resetAutoCloseTimer()
                }
            }
            tabButtons[i] = btn
            tabBar.addView(btn)
        }
        controlPanelCard.addView(tabBar)

        val bodyHost = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        pageContainers[0] = buildPage1Subtitle()
        pageContainers[1] = buildPage2SyncScreen()
        pageContainers[2] = buildPage3ApiKey()

        for (i in 0..2) {
            pageContainers[i]?.let { bodyHost.addView(it) }
        }

        controlPanelCard.addView(bodyHost)

        selectPanelPage(0)
        updateSubtitleUiLabels()
    }

    private fun buildPage1Subtitle(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            subSourceSummaryText = TextView(context).apply {
                text = currentSubtitleSourceLabel
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            addView(subSourceSummaryText)

            val actionRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(10) }
            }

            subToggleBtn = TextView(context).apply {
                text = "끄기"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    currentSubEnabled = !currentSubEnabled
                    savePreferences()
                    updateSubtitleUiLabels()
                    if (!currentSubEnabled) {
                        hideSubtitleText()
                    } else {
                        renderSubtitleAt(lastVideoTimeMs + currentSubOffsetMs)
                    }
                    resetAutoCloseTimer()
                }
            }

            recentBtn = TextView(context).apply {
                text = "최근(0)"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = createRoundRectBackground(Color.parseColor("#2A2422"), Color.parseColor("#33FFFFFF"), 6f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(8)
                }
                setOnClickListener {
                    showRecentSubtitlesDialog()
                    resetAutoCloseTimer()
                }
            }

            val aniciaBtn = TextView(context).apply {
                text = "애니시아"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = createRoundRectBackground(Color.parseColor("#0F766E"), Color.parseColor("#33FFFFFF"), 6f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(8)
                }
                setOnClickListener {
                    loadSubtitleFromAnicia()
                    resetAutoCloseTimer()
                }
            }

            val fileBtn = TextView(context).apply {
                text = "파일"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(4), dp(8), dp(4), dp(8))
                background = createRoundRectBackground(Color.parseColor("#26FFFFFF"), Color.parseColor("#33FFFFFF"), 6f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(8)
                }
                setOnClickListener {
                    startSubtitleFilePicker()
                    resetAutoCloseTimer()
                }
            }

            actionRow.addView(subToggleBtn)
            actionRow.addView(recentBtn)
            actionRow.addView(aniciaBtn)
            actionRow.addView(fileBtn)
            addView(actionRow)

            val bottomRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }

            aiStatusText = TextView(context).apply {
                text = "Reanime 자막 자동 감지 대기중"
                setTextColor(Color.parseColor("#94A3B8"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val aiStartBtn = TextView(context).apply {
                text = "AI 번역 시작"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                setPadding(dp(12), dp(7), dp(12), dp(7))
                background = createRoundRectBackground(Color.parseColor("#2563EB"), Color.parseColor("#33FFFFFF"), 6f)
                setOnClickListener {
                    currentSubEnabled = true
                    savePreferences()
                    updateSubtitleUiLabels()
                    if (currentApiKey.isBlank()) {
                        Toast.makeText(context, "API 키 탭에서 Gemini API 키를 먼저 입력하세요.", Toast.LENGTH_SHORT).show()
                        selectPanelPage(2)
                    } else if (currentCues.isEmpty()) {
                        Toast.makeText(context, "자막을 불러온 뒤 AI 번역을 시작합니다.", Toast.LENGTH_SHORT).show()
                    } else {
                        retranslatedOnceKeys.clear()
                        val targets = currentCues.map { it.originalText }
                            .filter { hasResidualEnglish(it) }
                            .distinct()
                        translateCuesInBatches(targets, isRetranslate = false)
                        Toast.makeText(context, "AI 한국어 번역을 시작했습니다.", Toast.LENGTH_SHORT).show()
                    }
                    resetAutoCloseTimer()
                }
            }

            bottomRow.addView(aiStatusText)
            bottomRow.addView(aiStartBtn)
            addView(bottomRow)
        }
    }

    private fun buildPage2SyncScreen(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val syncHeader = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val syncTitle = TextView(context).apply {
                text = "싱크 조절"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            syncValueText = TextView(context).apply {
                text = "싱크: 0.0s (터치 시 초기화)"
                setTextColor(Color.parseColor("#60A5FA"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener {
                    currentSubOffsetMs = 0
                    savePreferences()
                    updateSyncValueLabel()
                    renderSubtitleAt(lastVideoTimeMs)
                    resetAutoCloseTimer()
                }
            }

            syncHeader.addView(syncTitle)
            syncHeader.addView(syncValueText)
            addView(syncHeader)

            val syncRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

            fun makeSyncBtn(label: String, deltaMs: Int): TextView {
                return TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    background = createRoundRectBackground(Color.parseColor("#24272E"), Color.parseColor("#33FFFFFF"), 6f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (deltaMs != -1000) leftMargin = dp(8)
                    }
                    setOnClickListener {
                        currentSubOffsetMs = (currentSubOffsetMs + deltaMs).coerceIn(-30000, 30000)
                        savePreferences()
                        updateSyncValueLabel()
                        renderSubtitleAt(lastVideoTimeMs + currentSubOffsetMs)
                        resetAutoCloseTimer()
                    }
                }
            }

            syncRow.addView(makeSyncBtn("-1.0S", -1000))
            syncRow.addView(makeSyncBtn("-0.1S", -100))
            syncRow.addView(makeSyncBtn("+0.1S", 100))
            syncRow.addView(makeSyncBtn("+1.0S", 1000))
            addView(syncRow)

            val styleHeader = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }

            val styleTitle = TextView(context).apply {
                text = "자막 크기 · 위치"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            sizePosValueText = TextView(context).apply {
                text = "크기: 20sp | 위치: +0dp (초기화)"
                setTextColor(Color.parseColor("#60A5FA"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f)
                setOnClickListener {
                    currentSubFontSp = 20f
                    currentSubYOffsetDp = 0
                    subtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentSubFontSp)
                    savePreferences()
                    applySubtitlePosition()
                    resetAutoCloseTimer()
                }
            }

            styleHeader.addView(styleTitle)
            styleHeader.addView(sizePosValueText)
            addView(styleHeader)

            val posRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

            fun makeStyleBtn(label: String, action: () -> Unit): TextView {
                return TextView(context).apply {
                    text = label
                    gravity = Gravity.CENTER
                    setTextColor(Color.WHITE)
                    setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    background = createRoundRectBackground(Color.parseColor("#24272E"), Color.parseColor("#33FFFFFF"), 6f)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (label != "글씨 -") leftMargin = dp(8)
                    }
                    setOnClickListener {
                        action()
                        resetAutoCloseTimer()
                    }
                }
            }

            posRow.addView(makeStyleBtn("글씨 -") {
                currentSubFontSp = (currentSubFontSp - 1f).coerceIn(12f, 32f)
                subtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentSubFontSp)
                savePreferences()
                applySubtitlePosition()
            })
            posRow.addView(makeStyleBtn("글씨 +") {
                currentSubFontSp = (currentSubFontSp + 1f).coerceIn(12f, 32f)
                subtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, currentSubFontSp)
                savePreferences()
                applySubtitlePosition()
            })
            posRow.addView(makeStyleBtn("위로 ▲") {
                currentSubYOffsetDp = (currentSubYOffsetDp + 12).coerceIn(-220, 40)
                savePreferences()
                applySubtitlePosition()
            })
            posRow.addView(makeStyleBtn("아래 ▼") {
                currentSubYOffsetDp = (currentSubYOffsetDp - 12).coerceIn(-220, 40)
                savePreferences()
                applySubtitlePosition()
            })
            addView(posRow)

            updateSyncValueLabel()
            applySubtitlePosition()
        }
    }

    private fun buildPage3ApiKey(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val infoText = TextView(context).apply {
                text = "Gemini API 키는 기기에 1회 저장되며, 연결 오류 시 페이지 새로고침을 사용할 수 있습니다."
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            addView(infoText)

            val btnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }

            val apiSetBtn = TextView(context).apply {
                text = "API 키 설정"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = createRoundRectBackground(Color.parseColor("#2B2F36"), Color.parseColor("#33FFFFFF"), 6f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnClickListener {
                    showApiKeyDialog()
                    resetAutoCloseTimer()
                }
            }

            val reloadBtn = TextView(context).apply {
                text = "페이지 새로고침"
                gravity = Gravity.CENTER
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(8), dp(10), dp(8), dp(10))
                background = createRoundRectBackground(Color.parseColor("#2E7D32"), Color.parseColor("#33FFFFFF"), 6f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    leftMargin = dp(10)
                }
                setOnClickListener {
                    if (::webView.isInitialized) {
                        webView.reload()
                        statusHeaderText.text = "새로고침 중..."
                        Toast.makeText(context, "페이지를 새로고침합니다.", Toast.LENGTH_SHORT).show()
                    }
                    resetAutoCloseTimer()
                }
            }

            btnRow.addView(apiSetBtn)
            btnRow.addView(reloadBtn)
            addView(btnRow)
        }
    }

    private fun showApiKeyDialog() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), dp(12), dp(18), dp(6))
        }
        val keyEdit = EditText(this).apply {
            hint = "Gemini API 키 (AIza...)"
            setText(currentApiKey)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        val modelEdit = EditText(this).apply {
            hint = "모델명 (예: gemini-2.5-flash)"
            setText(currentGeminiModel)
            inputType = InputType.TYPE_CLASS_TEXT
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }
        container.addView(keyEdit)
        container.addView(modelEdit)

        AlertDialog.Builder(this)
            .setTitle("Gemini API 키 설정")
            .setView(container)
            .setPositiveButton("저장") { _, _ ->
                currentApiKey = keyEdit.text?.toString()?.trim().orEmpty()
                val modelVal = modelEdit.text?.toString()?.trim().orEmpty()
                currentGeminiModel = if (modelVal.isNotBlank()) modelVal else DEFAULT_GEMINI_MODEL
                savePreferences()
                updateSubtitleUiLabels()
                Toast.makeText(this, "API 설정이 저장되었습니다.", Toast.LENGTH_SHORT).show()
                if (currentApiKey.isNotBlank() && currentCues.isNotEmpty()) {
                    triggerTranslationIfNeeded(currentCues)
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun selectPanelPage(index: Int) {
        currentPageIndex = index.coerceIn(0, 2)
        for (i in 0..2) {
            pageContainers[i]?.visibility = if (i == currentPageIndex) View.VISIBLE else View.GONE
            tabButtons[i]?.apply {
                if (i == currentPageIndex) {
                    setTextColor(Color.WHITE)
                    background = createRoundRectBackground(Color.parseColor("#2563EB"), Color.TRANSPARENT, 6f)
                } else {
                    setTextColor(Color.parseColor("#CBD5E1"))
                    background = createRoundRectBackground(Color.parseColor("#22252B"), Color.parseColor("#22FFFFFF"), 6f)
                }
            }
        }
    }

    private fun setPanelOpen(open: Boolean) {
        isPanelOpen = open
        controlPanelCard.visibility = if (open) View.VISIBLE else View.GONE
        plusButton.text = if (open) "✕" else "+"
        if (open) {
            controlPanelCard.bringToFront()
            plusButton.bringToFront()
            resetAutoCloseTimer()
        } else {
            mainHandler.removeCallbacks(autoCloseRunnable)
        }
    }

    private fun resetAutoCloseTimer() {
        mainHandler.removeCallbacks(autoCloseRunnable)
        if (isPanelOpen) {
            mainHandler.postDelayed(autoCloseRunnable, currentAutoCloseSec * 1000L)
        }
    }

    private fun applySystemBarsBehavior() {
        WindowInsetsControllerCompat(window, rootContainer).systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    private fun setSystemBarsHidden(hidden: Boolean) {
        val controller = WindowInsetsControllerCompat(window, rootContainer)
        if (hidden) {
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller.show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun resolveUrl(base: String, raw: String): String {
        return try {
            java.net.URI(base).resolve(raw).toString()
        } catch (_: Exception) {
            raw
        }
    }

    private fun httpGetText(urlStr: String): String? {
        val bytes = httpGetBytes(urlStr) ?: return null
        return decodeBytesSmart(bytes)
    }

    private fun httpGetBytes(urlStr: String): ByteArray? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 15000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun httpPostJson(urlStr: String, jsonBody: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 12000
                readTimeout = 20000
                requestMethod = "POST"
                doOutput = true
                setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            }
            conn.outputStream.use { os ->
                os.write(jsonBody.toByteArray(StandardCharsets.UTF_8))
            }
            if (conn.responseCode !in 200..299) return null
            BufferedReader(InputStreamReader(conn.inputStream, StandardCharsets.UTF_8)).use { br ->
                br.readText()
            }
        } catch (_: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun createCircleBackground(fillColor: Int, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun createRoundRectBackground(
        fillColor: Int,
        strokeColor: Int,
        radiusDp: Float
    ): GradientDrawable {
        return GradientDrawable().apply {
            setColor(fillColor)
            cornerRadius = dp(radiusDp.roundToInt()).toFloat()
            if (strokeColor != Color.TRANSPARENT) {
                setStroke(dp(1), strokeColor)
            }
        }
    }

    private fun dp(value: Int): Int {
        return (value * resources.displayMetrics.density).roundToInt()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (isPanelOpen) {
            setPanelOpen(false)
            return
        }
        if (customVideoView != null) {
            webView.webChromeClient?.onHideCustomView()
            return
        }
        if (::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(mediaPollRunnable)
        mainHandler.removeCallbacks(subtitleTickerRunnable)
        mainHandler.removeCallbacks(autoCloseRunnable)
        if (::webView.isInitialized) {
            webView.destroy()
        }
        ioExecutor.shutdownNow()
        super.onDestroy()
    }
}
