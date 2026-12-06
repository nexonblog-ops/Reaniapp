package com.example.reanime

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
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
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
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
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS_NAME = "reanime_prefs"
        private const val START_URL = "https://reanime.cz/"
        private const val REPO_OWNER = "nexonblog-ops"
        private const val REPO_NAME = "Reaniapp"
        private const val DEFAULT_GEMINI_MODEL = "gemini-2.5-flash"

        private const val KEY_SUB_ENABLED = "sub_enabled"
        private const val KEY_API_KEY = "gemini_api_key"
        private const val KEY_GEMINI_MODEL = "gemini_model"
        private const val KEY_SUB_FONT_SP = "sub_font_sp"
        private const val KEY_SUB_BG_ALPHA = "sub_bg_alpha"
        private const val KEY_SUB_OFFSET_MS = "sub_offset_ms"
        private const val KEY_SUB_SPEED = "sub_speed"
        private const val KEY_AUTO_CLOSE_SEC = "auto_close_sec"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newCachedThreadPool()

    private lateinit var prefs: SharedPreferences
    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var subtitleOverlay: TextView
    private lateinit var plusButton: TextView
    private lateinit var controlPanelCard: LinearLayout

    private var customVideoView: View? = null
    private var customVideoCallback: WebChromeClient.CustomViewCallback? = null

    private var currentSubEnabled = true
    private var currentApiKey = ""
    private var currentGeminiModel = DEFAULT_GEMINI_MODEL
    private var currentSubFontSp = 18f
    private var currentSubBgAlpha = 0.72f
    private var currentSubOffsetMs = 0
    private var currentSubSpeed = 1.0f
    private var currentAutoCloseSec = 5

    private var isPanelOpen = false
    private var currentPageIndex = 0
    private val pageContainers = arrayOfNulls<View>(4)
    private val tabButtons = arrayOfNulls<TextView>(4)

    private var currentCues: List<SubtitleCue> = emptyList()
    private var currentTrackKey: String = ""
    private var lastAppliedCueText: String = ""
    private var lastVideoTimeMs: Long = 0L
    private var lastVideoPlaying: Boolean = false
    private var lastPollWallMs: Long = 0L

    private val translatedCache = mutableMapOf<String, String>()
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
                    ((nowWall - lastPollWallMs) * currentSubSpeed).toLong().coerceAtLeast(0L)
                } else {
                    0L
                }
                val estimatedPosMs = lastVideoTimeMs + elapsed + currentSubOffsetMs
                renderSubtitleAt(estimatedPosMs)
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
                                return JSON.stringify({ hasVideo: false, tracks: tracks });
                            }
                            return JSON.stringify({
                                hasVideo: true,
                                currentTime: v.currentTime || 0,
                                paused: !!v.paused,
                                playbackRate: v.playbackRate || 1.0,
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

    data class SubtitleCue(
        val index: Int,
        val startMs: Long,
        val endMs: Long,
        val originalText: String
    )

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
                bottomMargin = dp(68)
                leftMargin = dp(18)
                rightMargin = dp(18)
            }
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, currentSubFontSp)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            background = createSubtitleBackground(currentSubBgAlpha)
            visibility = View.GONE
            elevation = dp(6).toFloat()
        }
        rootContainer.addView(subtitleOverlay)

        plusButton = TextView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                dp(60),
                dp(60),
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = dp(42)
                rightMargin = dp(14)
            }
            text = "+"
            gravity = Gravity.CENTER
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 28f)
            background = createCircleBackground(Color.parseColor("#D9181A20"), Color.parseColor("#66FFFFFF"))
            elevation = dp(10).toFloat()
            setOnClickListener {
                setPanelOpen(!isPanelOpen)
            }
        }
        rootContainer.addView(plusButton)

        buildControlPanel()
        rootContainer.addView(controlPanelCard)

        setContentView(rootContainer)
        applySystemBarsBehavior()

        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { _, insets ->
            val sysBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            (plusButton.layoutParams as FrameLayout.LayoutParams).apply {
                topMargin = sysBars.top + dp(12)
                rightMargin = sysBars.right + dp(12)
                plusButton.layoutParams = this
            }
            (subtitleOverlay.layoutParams as FrameLayout.LayoutParams).apply {
                bottomMargin = sysBars.bottom + dp(64)
                subtitleOverlay.layoutParams = this
            }
            insets
        }

        val targetUrl = intent?.dataString?.takeIf { it.startsWith("http") } ?: START_URL
        webView.loadUrl(targetUrl)

        mainHandler.post(mediaPollRunnable)
        mainHandler.post(subtitleTickerRunnable)
    }

    private fun loadPreferences() {
        currentSubEnabled = prefs.getBoolean(KEY_SUB_ENABLED, true)
        currentApiKey = prefs.getString(KEY_API_KEY, "") ?: ""
        currentGeminiModel = prefs.getString(KEY_GEMINI_MODEL, DEFAULT_GEMINI_MODEL) ?: DEFAULT_GEMINI_MODEL
        currentSubFontSp = prefs.getFloat(KEY_SUB_FONT_SP, 18f).coerceIn(12f, 28f)
        currentSubBgAlpha = prefs.getFloat(KEY_SUB_BG_ALPHA, 0.72f).coerceIn(0f, 1f)
        currentSubOffsetMs = prefs.getInt(KEY_SUB_OFFSET_MS, 0).coerceIn(-10000, 10000)
        currentSubSpeed = prefs.getFloat(KEY_SUB_SPEED, 1.0f).coerceIn(0.5f, 2.0f)
        currentAutoCloseSec = prefs.getInt(KEY_AUTO_CLOSE_SEC, 5).coerceIn(3, 10)
    }

    private fun savePreferences() {
        prefs.edit()
            .putBoolean(KEY_SUB_ENABLED, currentSubEnabled)
            .putString(KEY_API_KEY, currentApiKey)
            .putString(KEY_GEMINI_MODEL, currentGeminiModel)
            .putFloat(KEY_SUB_FONT_SP, currentSubFontSp)
            .putFloat(KEY_SUB_BG_ALPHA, currentSubBgAlpha)
            .putInt(KEY_SUB_OFFSET_MS, currentSubOffsetMs)
            .putFloat(KEY_SUB_SPEED, currentSubSpeed)
            .putInt(KEY_AUTO_CLOSE_SEC, currentAutoCloseSec)
            .apply()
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
                plusButton.bringToFront()
                controlPanelCard.bringToFront()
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
            fetchAndParseSubtitle(fullUrl)
        }
    }

    private fun handleMediaPollResult(rawJson: String?) {
        if (rawJson.isNullOrBlank() || rawJson == "null") return
        val clean = rawJson.trim().removeSurrounding("\"")
            .replace("\\\"", "\"")
            .replace("\\\\", "\\")
        try {
            val obj = JSONObject(clean)
            if (!obj.optBoolean("hasVideo", false)) {
                lastVideoPlaying = false
                return
            }
            val posSec = obj.optDouble("currentTime", 0.0)
            lastVideoTimeMs = (posSec * 1000.0).toLong()
            lastVideoPlaying = !obj.optBoolean("paused", true)
            lastPollWallMs = System.currentTimeMillis()

            val rate = obj.optDouble("playbackRate", 1.0).toFloat().coerceIn(0.5f, 2.0f)
            if (kotlin.math.abs(rate - currentSubSpeed) > 0.02f) {
                currentSubSpeed = rate
            }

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
                fetchAndParseSubtitle(pickedUrl)
            } else if (currentCues.isEmpty() && fallbackActiveCue.isNotBlank() && currentSubEnabled) {
                val normalized = cleanSubtitleLine(fallbackActiveCue)
                if (containsEnglishOrNeedsTranslation(normalized) && currentApiKey.isNotBlank()) {
                    requestGeminiTranslation(listOf(normalized)) { map ->
                        val ko = map[normalized] ?: normalized
                        showSubtitleText(ko)
                    }
                } else {
                    showSubtitleText(normalized)
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun fetchAndParseSubtitle(trackUrl: String) {
        ioExecutor.execute {
            try {
                val body = httpGetText(trackUrl) ?: return@execute
                val parsed = parseVttOrSrt(body)
                if (parsed.isEmpty()) return@execute

                mainHandler.post {
                    currentCues = parsed
                }

                if (currentApiKey.isNotBlank()) {
                    val distinctTexts = parsed.map { it.originalText }
                        .filter { containsEnglishOrNeedsTranslation(it) }
                        .distinct()
                    if (distinctTexts.isNotEmpty()) {
                        translateCuesInBatches(distinctTexts)
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun containsEnglishOrNeedsTranslation(text: String): Boolean {
        val stripped = text.replace(Regex("<[^>]*>"), "").trim()
        if (stripped.isEmpty()) return false
        val hasLatin = stripped.any { it in 'A'..'Z' || it in 'a'..'z' }
        val hasHangul = stripped.any { it in '\uAC00'..'\uD7A3' }
        return hasLatin && !hasHangul
    }

    private fun cleanSubtitleLine(raw: String): String {
        return raw
            .replace(Regex("<[^>]*>"), "")
            .replace(Regex("\\{\\\\[^}]*\\}"), "")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .trim()
    }

    private fun parseVttOrSrt(content: String): List<SubtitleCue> {
        val normalized = content.replace("\r\n", "\n").replace("\r", "\n")
        val blocks = normalized.split(Regex("\n\\s*\n"))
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

    private fun toMillis(hours: Long, minutes: Long, seconds: Long, millis: Long): Long {
        return ((hours * 3600L) + (minutes * 60L) + seconds) * 1000L + millis
    }

    private fun renderSubtitleAt(posMs: Long) {
        val active = currentCues.filter { posMs >= it.startMs && posMs <= it.endMs }
        if (active.isEmpty()) {
            hideSubtitleText()
            return
        }

        val combinedOriginal = active.joinToString("\n") { it.originalText }.trim()
        val cachedTranslated = active.joinToString("\n") { cue ->
            translatedCache[cue.originalText] ?: cue.originalText
        }.trim()

        if (containsEnglishOrNeedsTranslation(cachedTranslated) && currentApiKey.isNotBlank()) {
            val missing = active.map { it.originalText }
                .filter { translatedCache[it] == null }
                .distinct()
            if (missing.isNotEmpty()) {
                requestGeminiTranslation(missing) {
                    mainHandler.post {
                        val updated = active.joinToString("\n") { cue ->
                            translatedCache[cue.originalText] ?: cue.originalText
                        }.trim()
                        showSubtitleText(updated)
                    }
                }
            }
        }

        showSubtitleText(cachedTranslated.ifEmpty { combinedOriginal })
    }

    private fun translateCuesInBatches(lines: List<String>) {
        val batchSize = 25
        var i = 0
        while (i < lines.size) {
            val chunk = lines.subList(i, minOf(i + batchSize, lines.size))
                .filter { !translatedCache.containsKey(it) && !pendingBatchKeys.contains(it) }
            if (chunk.isNotEmpty()) {
                requestGeminiTranslation(chunk, null)
            }
            i += batchSize
        }
    }

    private fun requestGeminiTranslation(
        lines: List<String>,
        onComplete: ((Map<String, String>) -> Unit)?
    ) {
        val apiKey = currentApiKey.trim()
        if (apiKey.isEmpty() || lines.isEmpty()) return

        synchronized(pendingBatchKeys) {
            val toAdd = lines.filter { !pendingBatchKeys.contains(it) }
            if (toAdd.isEmpty()) return
            pendingBatchKeys.addAll(toAdd)
        }

        ioExecutor.execute {
            val resultMap = mutableMapOf<String, String>()
            try {
                val inputArray = JSONArray()
                for (line in lines) {
                    inputArray.put(line)
                }

                val prompt = """
                    Translate each subtitle item in the JSON array into natural, concise Korean anime subtitles.
                    Translate all English phrases completely into Korean without leaving English words behind.
                    Return ONLY a valid JSON array of strings with the exact same length and order.
                    Input: ${inputArray}
                """.trimIndent()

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
                }
            } catch (_: Exception) {
                for (line in lines) {
                    resultMap[line] = translatedCache[line] ?: line
                }
            } finally {
                synchronized(pendingBatchKeys) {
                    pendingBatchKeys.removeAll(lines.toSet())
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
                leftMargin = dp(10)
                rightMargin = dp(10)
                bottomMargin = dp(12)
            }
            background = createPillBackground(
                Color.parseColor("#F014161C"),
                Color.parseColor("#33FFFFFF"),
                18f
            )
            setPadding(dp(14), dp(12), dp(14), dp(14))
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

        val titleText = TextView(this).apply {
            text = "Reanime 설정 ($REPO_OWNER/$REPO_NAME)"
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
        }

        val closeBtn = TextView(this).apply {
            text = "닫기 ✕"
            setTextColor(Color.parseColor("#FFB4B4"))
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            setPadding(dp(8), dp(4), dp(4), dp(4))
            setOnClickListener { setPanelOpen(false) }
        }

        headerRow.addView(titleText)
        headerRow.addView(closeBtn)
        controlPanelCard.addView(headerRow)

        val tabTitles = listOf("자막", "싱크·화면", "API 키", "기타·메뉴")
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

        for (i in 0..3) {
            val btn = TextView(this).apply {
                text = tabTitles[i]
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                setPadding(dp(6), dp(8), dp(6), dp(8))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) leftMargin = dp(6)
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

        val bodyScroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(230)
            )
        }

        val bodyHost = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }

        pageContainers[0] = buildPage1Subtitle()
        pageContainers[1] = buildPage2SyncAndDisplay()
        pageContainers[2] = buildPage3ApiKey()
        pageContainers[3] = buildPage4MenuAndInfo()

        for (i in 0..3) {
            pageContainers[i]?.let { bodyHost.addView(it) }
        }

        bodyScroll.addView(bodyHost)
        controlPanelCard.addView(bodyScroll)

        selectPanelPage(0)
    }

    @SuppressLint("UseSwitchCompatOrMaterialCode")
    private fun buildPage1Subtitle(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val toggleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }

            val label = TextView(context).apply {
                text = "한국어 자막 오버레이 활성화"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f)
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            }

            val sw = Switch(context).apply {
                isChecked = currentSubEnabled
                setOnCheckedChangeListener { _, checked ->
                    currentSubEnabled = checked
                    savePreferences()
                    if (!checked) {
                        hideSubtitleText()
                    } else {
                        renderSubtitleAt(lastVideoTimeMs + currentSubOffsetMs)
                    }
                    resetAutoCloseTimer()
                }
            }

            toggleRow.addView(label)
            toggleRow.addView(sw)
            addView(toggleRow)

            val fontLabel = TextView(context).apply {
                text = "자막 크기: ${currentSubFontSp.roundToInt()}sp"
                setTextColor(Color.parseColor("#D0D5DD"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            addView(fontLabel)

            val fontSeek = SeekBar(context).apply {
                max = 16
                progress = (currentSubFontSp.roundToInt() - 12).coerceIn(0, 16)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val sp = (12 + progress).toFloat()
                        currentSubFontSp = sp
                        fontLabel.text = "자막 크기: ${sp.roundToInt()}sp"
                        subtitleOverlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
                        savePreferences()
                        resetAutoCloseTimer()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            addView(fontSeek)

            val bgLabel = TextView(context).apply {
                text = "자막 배경 투명도: ${(currentSubBgAlpha * 100).roundToInt()}%"
                setTextColor(Color.parseColor("#D0D5DD"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(12) }
            }
            addView(bgLabel)

            val bgSeek = SeekBar(context).apply {
                max = 100
                progress = (currentSubBgAlpha * 100).roundToInt().coerceIn(0, 100)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val alpha = progress / 100f
                        currentSubBgAlpha = alpha
                        bgLabel.text = "자막 배경 투명도: ${progress}%"
                        subtitleOverlay.background = createSubtitleBackground(alpha)
                        savePreferences()
                        resetAutoCloseTimer()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            addView(bgSeek)
        }
    }

    private fun buildPage2SyncAndDisplay(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val syncLabel = TextView(context).apply {
                text = "자막 싱크 오프셋: ${formatOffsetSec(currentSubOffsetMs)}"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            addView(syncLabel)

            val syncBtnRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }

            fun makeSyncBtn(label: String, deltaMs: Int?): Button {
                return Button(context).apply {
                    text = label
                    textSize = 12f
                    layoutParams = LinearLayout.LayoutParams(0, dp(40), 1f).apply {
                        if (deltaMs != -500) leftMargin = dp(6)
                    }
                    setOnClickListener {
                        currentSubOffsetMs = if (deltaMs == null) {
                            0
                        } else {
                            (currentSubOffsetMs + deltaMs).coerceIn(-10000, 10000)
                        }
                        syncLabel.text = "자막 싱크 오프셋: ${formatOffsetSec(currentSubOffsetMs)}"
                        savePreferences()
                        renderSubtitleAt(lastVideoTimeMs + currentSubOffsetMs)
                        resetAutoCloseTimer()
                    }
                }
            }

            syncBtnRow.addView(makeSyncBtn("-0.5s", -500))
            syncBtnRow.addView(makeSyncBtn("+0.5s", 500))
            syncBtnRow.addView(makeSyncBtn("초기화", null))
            addView(syncBtnRow)

            val speedLabel = TextView(context).apply {
                text = "재생 속도: ${String.format("%.2f", currentSubSpeed)}x"
                setTextColor(Color.parseColor("#D0D5DD"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(14) }
            }
            addView(speedLabel)

            val speedSeek = SeekBar(context).apply {
                max = 30
                progress = ((currentSubSpeed - 0.5f) / 0.05f).roundToInt().coerceIn(0, 30)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(4) }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val spd = 0.5f + progress * 0.05f
                        currentSubSpeed = spd
                        speedLabel.text = "재생 속도: ${String.format("%.2f", spd)}x"
                        webView.evaluateJavascript(
                            "document.querySelectorAll('video').forEach(function(v){ v.playbackRate = $spd; });",
                            null
                        )
                        savePreferences()
                        resetAutoCloseTimer()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            addView(speedSeek)
        }
    }

    private fun buildPage3ApiKey(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val guide = TextView(context).apply {
                text = "Gemini API 키 입력 (영어 자막 자동 번역용)"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            addView(guide)

            val keyInput = EditText(context).apply {
                hint = "AIza..."
                setText(currentApiKey)
                inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
                setTextColor(Color.WHITE)
                setHintTextColor(Color.parseColor("#88FFFFFF"))
                setBackgroundColor(Color.parseColor("#26FFFFFF"))
                setPadding(dp(10), dp(8), dp(10), dp(8))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            addView(keyInput)

            val modelLabel = TextView(context).apply {
                text = "모델: $currentGeminiModel"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(8) }
            }
            addView(modelLabel)

            val saveBtn = Button(context).apply {
                text = "API 키 저장"
                textSize = 12.5f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(42)
                ).apply { topMargin = dp(10) }
                setOnClickListener {
                    currentApiKey = keyInput.text?.toString()?.trim().orEmpty()
                    savePreferences()
                    Toast.makeText(context, "API 키가 저장되었습니다.", Toast.LENGTH_SHORT).show()
                    if (currentApiKey.isNotBlank() && currentCues.isNotEmpty()) {
                        val missing = currentCues.map { it.originalText }
                            .filter { containsEnglishOrNeedsTranslation(it) && !translatedCache.containsKey(it) }
                            .distinct()
                        if (missing.isNotEmpty()) {
                            translateCuesInBatches(missing)
                        }
                    }
                    resetAutoCloseTimer()
                }
            }
            addView(saveBtn)
        }
    }

    private fun buildPage4MenuAndInfo(): View {
        return LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL

            val autoCloseLabel = TextView(context).apply {
                text = "메뉴 자동 닫기: ${currentAutoCloseSec}초"
                setTextColor(Color.WHITE)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
            }
            addView(autoCloseLabel)

            val autoCloseSeek = SeekBar(context).apply {
                max = 7
                progress = (currentAutoCloseSec - 3).coerceIn(0, 7)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(6) }
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                        val sec = 3 + progress
                        currentAutoCloseSec = sec
                        autoCloseLabel.text = "메뉴 자동 닫기: ${sec}초"
                        savePreferences()
                        resetAutoCloseTimer()
                    }
                    override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                    override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                })
            }
            addView(autoCloseSeek)

            val repoInfo = TextView(context).apply {
                text = "저장소: [https://github.com/$REPO_OWNER/$REPO_NAME](https://github.com/$REPO_OWNER/$REPO_NAME)\n자동 업데이트 기능 비활성화됨"
                setTextColor(Color.parseColor("#CBD5E1"))
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = dp(14) }
            }
            addView(repoInfo)

            val reloadBtn = Button(context).apply {
                text = "페이지 새로고침"
                textSize = 12.5f
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    dp(40)
                ).apply { topMargin = dp(12) }
                setOnClickListener {
                    webView.reload()
                    resetAutoCloseTimer()
                }
            }
            addView(reloadBtn)
        }
    }

    private fun selectPanelPage(index: Int) {
        currentPageIndex = index.coerceIn(0, 3)
        for (i in 0..3) {
            pageContainers[i]?.visibility = if (i == currentPageIndex) View.VISIBLE else View.GONE
            tabButtons[i]?.apply {
                if (i == currentPageIndex) {
                    setTextColor(Color.BLACK)
                    background = createPillBackground(Color.WHITE, Color.TRANSPARENT, 10f)
                } else {
                    setTextColor(Color.parseColor("#CBD5E1"))
                    background = createPillBackground(Color.parseColor("#1FFFFFFF"), Color.TRANSPARENT, 10f)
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

    private fun formatOffsetSec(offsetMs: Int): String {
        val sec = offsetMs / 1000.0
        return if (sec >= 0) "+${String.format("%.1f", sec)}초" else "${String.format("%.1f", sec)}초"
    }

    private fun resolveUrl(base: String, raw: String): String {
        return try {
            java.net.URI(base).resolve(raw).toString()
        } catch (_: Exception) {
            raw
        }
    }

    private fun httpGetText(urlStr: String): String? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                connectTimeout = 10000
                readTimeout = 15000
                requestMethod = "GET"
                setRequestProperty("User-Agent", "Mozilla/5.0")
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

    private fun createSubtitleBackground(alpha: Float): GradientDrawable {
        val a = (alpha.coerceIn(0f, 1f) * 255).roundToInt()
        return GradientDrawable().apply {
            setColor(Color.argb(a, 10, 12, 16))
            cornerRadius = dp(10).toFloat()
        }
    }

    private fun createCircleBackground(fillColor: Int, strokeColor: Int): GradientDrawable {
        return GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(fillColor)
            setStroke(dp(1), strokeColor)
        }
    }

    private fun createPillBackground(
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
