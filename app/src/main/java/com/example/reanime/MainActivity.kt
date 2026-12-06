package com.example.reanime

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.Executors
import java.util.regex.Pattern
import java.util.zip.ZipInputStream

class MainActivity : AppCompatActivity() {

    companion object {
        private const val TARGET_URL = "https://reanime.cz/"
        private const val PREFS_NAME = "reanime_prefs"
        private const val KEY_GEMINI_API = "gemini_api_key"
        private const val KEY_FIFO_SUBS = "saved_subtitles_fifo_json"
        private const val KEY_SUB_SIZE = "sub_font_size"
        private const val KEY_SUB_BOTTOM = "sub_bottom_margin"
        private const val MAX_FIFO_CACHE = 10

        private val AD_DOMAINS = setOf(
            "doubleclick.net", "googlesyndication.com", "googleadservices.com",
            "adnxs.com", "popads.net", "popcash.net", "propellerads.com",
            "exoclick.com", "juicyads.com", "trafficjunky.com", "mgid.com",
            "taboola.com", "outbrain.com", "yandex.ru", "mc.yandex.ru"
        )

        private val AI_MODELS = listOf(
            "gemini-3-flash-preview",
            "gemini-3.1-flash-lite-preview",
            "gemma-4-31b-it"
        )
    }

    private lateinit var rootContainer: FrameLayout
    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var isFullscreen = false

    // 네이티브 자막 오버레이
    private lateinit var tvNativeSubtitle: TextView
    private var subtitleEntries = mutableListOf<SubtitleCue>()
    private var isSubtitleEnabled = true
    private var syncOffsetSec = 0.0
    private var subFontSizeSp = 18f
    private var subBottomMarginDp = 36
    private var currentSubHash = ""
    private var currentTitleHint = ""
    private var latestVideoTimeSec = 0.0

    // 플로팅 '+' 버튼 및 확장 컨트롤 패널
    private lateinit var btnFloatingToggle: TextView
    private lateinit var controlPanel: ScrollView
    private lateinit var tvProgressStatus: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var tvSyncValue: TextView
    private lateinit var etApiKey: EditText
    private lateinit var anissiaResultContainer: LinearLayout

    // 인앱 애니시아 제작자 웹뷰
    private lateinit var creatorWebContainer: FrameLayout
    private lateinit var creatorWebView: WebView

    private val mainHandler = Handler(Looper.getMainLooper())
    private val executor = Executors.newCachedThreadPool()

    @Volatile
    private var isTranslating = false
    private var lastCapturedSubUrl = ""

    data class SubtitleCue(
        val startSec: Double,
        val endSec: Double,
        val text: String
    )

    private val filePickerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            result.data?.data?.let { uri ->
                loadSubtitleFromUri(uri)
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 상단 카메라 노치 영역까지 화면 확장
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        loadPreferences()
        setupViews()
        setupBackPressHandler()
        startSubtitleSyncLoop()

        webView.loadUrl(TARGET_URL)
    }

    private fun loadPreferences() {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        subFontSizeSp = prefs.getFloat(KEY_SUB_SIZE, 18f)
        subBottomMarginDp = prefs.getInt(KEY_SUB_BOTTOM, 36)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupViews() {
        rootContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }

        // 1. 메인 WebView
        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                allowFileAccess = true
                allowContentAccess = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                useWideViewPort = true
                loadWithOverviewMode = true
                setSupportZoom(false)
            }
            CookieManager.getInstance().setAcceptCookie(true)
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            addJavascriptInterface(JsBridge(), "ReAnimeBridge")
            webViewClient = createMainWebViewClient()
            webChromeClient = createMainWebChromeClient()
        }
        rootContainer.addView(webView, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 2. 전체화면 비디오 컨테이너 (자막보다 아래 Z-Index 유지)
        fullscreenContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        rootContainer.addView(fullscreenContainer, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)

        // 3. 네이티브 자막 오버레이 (항상 비디오/전체화면보다 위에 렌더링)
        tvNativeSubtitle = TextView(this).apply {
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, subFontSizeSp)
            typeface = Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            setPadding(dp(12), dp(6), dp(12), dp(6))
            setShadowLayer(4f, 2f, 2f, Color.BLACK)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#88000000"))
                cornerRadius = dp(6).toFloat()
            }
            visibility = View.GONE
        }
        val subParams = FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT,
            FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        ).apply {
            setMargins(dp(16), 0, dp(16), dp(subBottomMarginDp))
        }
        rootContainer.addView(tvNativeSubtitle, subParams)

        // 4. 확장 컨트롤 패널
        buildControlPanel()
        rootContainer.addView(controlPanel)

        // 5. 우하단 플로팅 '+' 버튼 (기본 60x60dp)
        btnFloatingToggle = TextView(this).apply {
            text = "+"
            setTextColor(Color.WHITE)
            textSize = 24f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC1E1E2E"))
                setStroke(dp(1), Color.parseColor("#66FFFFFF"))
            }
            setOnClickListener {
                controlPanel.visibility = if (controlPanel.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        val fabParams = FrameLayout.LayoutParams(dp(60), dp(60), Gravity.BOTTOM or Gravity.END).apply {
            setMargins(0, 0, dp(16), dp(16))
        }
        rootContainer.addView(btnFloatingToggle, fabParams)

        // 6. 인앱 애니시아 제작자 다운로드용 WebView
        buildCreatorWebContainer()
        rootContainer.addView(creatorWebContainer)

        setContentView(rootContainer)
    }

    private fun buildControlPanel() {
        controlPanel = ScrollView(this).apply {
            visibility = View.GONE
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F014141F"))
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), Color.parseColor("#44FFFFFF"))
            }
            setPadding(dp(14), dp(14), dp(14), dp(14))
        }
        val panelParams = FrameLayout.LayoutParams(dp(320), FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(dp(16), dp(24), dp(16), dp(84))
        }
        controlPanel.layoutParams = panelParams

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        // --- [구획 1: 자막 & 진행률] ---
        container.addView(createSectionHeader("자막 및 AI 번역"))

        tvProgressStatus = TextView(this).apply {
            text = "대기 중 (0%)"
            setTextColor(Color.LTGRAY)
            textSize = 12f
        }
        container.addView(tvProgressStatus)

        progressBar = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            max = 100
            progress = 0
        }
        container.addView(progressBar)

        val subRow1 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        subRow1.addView(createActionBtn("파일 업로드 (.ass/.srt/.zip)") {
            val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                type = "*/*"
                addCategory(Intent.CATEGORY_OPENABLE)
            }
            filePickerLauncher.launch(intent)
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.4f))

        subRow1.addView(createActionBtn("자막 끄기/켜기") {
            isSubtitleEnabled = !isSubtitleEnabled
            if (!isSubtitleEnabled) tvNativeSubtitle.visibility = View.GONE
            toast(if (isSubtitleEnabled) "자막 켜짐" else "자막 꺼짐")
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(subRow1)

        val subRow2 = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        subRow2.addView(createActionBtn("현재 자막 AI 번역") {
            if (subtitleEntries.isEmpty()) {
                toast("번역할 자막이 먼저 로드되어야 합니다.")
            } else {
                startAiTranslation(subtitleEntries.toList())
            }
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))

        subRow2.addView(createActionBtn("애니시아 자동 검색") {
            searchAnissiaSubtitles()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(subRow2)

        anissiaResultContainer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }
        container.addView(anissiaResultContainer)

        // --- [구획 2: 싱크 / 글자 크기 / 위치] ---
        container.addView(createSectionHeader("싱크 및 스타일 조절"))

        tvSyncValue = TextView(this).apply {
            text = "싱크: 0.0s | 크기: ${subFontSizeSp.toInt()}sp \vert{} 하단여백: ${subBottomMarginDp}dp"
            setTextColor(Color.WHITE)
            textSize = 12f
        }
        container.addView(tvSyncValue)

        val syncRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        listOf(-1.0, -0.1, 0.1, 1.0).forEach { delta ->
            val label = if (delta > 0) "+${delta}s" else "${delta}s"
            syncRow.addView(createActionBtn(label) {
                syncOffsetSec = Math.round((syncOffsetSec + delta) * 10.0) / 10.0
                saveCurrentSubToFifoCache()
                updateStyleStatusText()
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        }
        container.addView(syncRow)

        val styleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        styleRow.addView(createActionBtn("글자 -") {
            subFontSizeSp = (subFontSizeSp - 2f).coerceAtLeast(10f)
            applySubtitleStyle()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        styleRow.addView(createActionBtn("글자 +") {
            subFontSizeSp = (subFontSizeSp + 2f).coerceAtMost(40f)
            applySubtitleStyle()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        styleRow.addView(createActionBtn("위치 ↓") {
            subBottomMarginDp = (subBottomMarginDp - 8).coerceAtLeast(8)
            applySubtitleStyle()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        styleRow.addView(createActionBtn("위치 ↑") {
            subBottomMarginDp = (subBottomMarginDp + 8).coerceAtMost(240)
            applySubtitleStyle()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        container.addView(styleRow)

        // --- [구획 3: API 설정] ---
        container.addView(createSectionHeader("Gemini API 설정"))

        val savedKey = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_GEMINI_API, "") ?: ""
        etApiKey = EditText(this).apply {
            hint = "AIzaSy... Gemini API 키 입력"
            setText(savedKey)
            setTextColor(Color.WHITE)
            setHintTextColor(Color.GRAY)
            textSize = 13f
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        container.addView(etApiKey)

        container.addView(createActionBtn("API 키 저장 (동기 확정)") {
            val cleanKey = etApiKey.text.toString().trim()
            val ok = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putString(KEY_GEMINI_API, cleanKey)
                .commit() // commit()으로 즉시 동기 저장하여 유실 방지
            toast(if (ok && cleanKey.isNotEmpty()) "API 키 저장 완료" else "API 키가 비어있거나 저장 실패")
        })

        controlPanel.addView(container)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun buildCreatorWebContainer() {
        creatorWebContainer = FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#EE101018"))
            visibility = View.GONE
            setPadding(dp(12), dp(24), dp(12), dp(12))
        }
        val innerLayout = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }

        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val titleTv = TextView(this).apply {
            text = "자막 제작자 페이지 (다운로드 클릭 시 자동 적용)"
            setTextColor(Color.WHITE)
            textSize = 13f
        }
        val closeBtn = createActionBtn("닫기") {
            closeCreatorWebView()
        }
        topBar.addView(titleTv, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        topBar.addView(closeBtn)
        innerLayout.addView(topBar)

        creatorWebView = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val url = request?.url?.toString() ?: return false
                    if (isSubtitleFileUrl(url)) {
                        downloadAndApplyRemoteSubtitle(url)
                        closeCreatorWebView()
                        return true
                    }
                    return false
                }
            }
            setDownloadListener { url, _, _, _, _ ->
                downloadAndApplyRemoteSubtitle(url)
                closeCreatorWebView()
            }
        }
        innerLayout.addView(creatorWebView, LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.MATCH_PARENT)
        creatorWebContainer.addView(innerLayout)
    }

    private fun closeCreatorWebView() {
        creatorWebView.stopLoading()
        creatorWebContainer.visibility = View.GONE
    }

    private fun setupBackPressHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // 1순위: 인앱 제작자 웹뷰 닫기 (메인 페이지 새로고침 방지)
                if (creatorWebContainer.visibility == View.VISIBLE) {
                    if (creatorWebView.canGoBack()) {
                        creatorWebView.goBack()
                    } else {
                        closeCreatorWebView()
                    }
                    return
                }
                // 2순위: 확장 컨트롤 패널 닫기
                if (controlPanel.visibility == View.VISIBLE) {
                    controlPanel.visibility = View.GONE
                    return
                }
                // 3순위: 전체화면 해제
                if (isFullscreen) {
                    customViewCallback?.onCustomViewHidden()
                    return
                }
                // 4순위: 메인 WebView 뒤로가기
                if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    finish()
                }
            }
        })
    }

    private fun createMainWebViewClient(): WebViewClient {
        return object : WebViewClient() {
            override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                val host = request?.url?.host?.lowercase(Locale.ROOT) ?: return null
                if (AD_DOMAINS.any { host == it || host.endsWith(".$it") }) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
                }
                return super.shouldInterceptRequest(view, request)
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                injectUniversalScripts()
            }
        }
    }

    private fun createMainWebChromeClient(): WebChromeClient {
        return object : WebChromeClient() {
            override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                if (customView != null) {
                    callback?.onCustomViewHidden()
                    return
                }
                customView = view
                customViewCallback = callback
                isFullscreen = true

                fullscreenContainer.addView(view, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                fullscreenContainer.visibility = View.VISIBLE
                webView.visibility = View.GONE

                // 네이티브 자막과 플로팅 버튼을 최상단으로 강제 끌어올림
                tvNativeSubtitle.bringToFront()
                controlPanel.bringToFront()
                btnFloatingToggle.bringToFront()

                // 전체화면 진입 시 자동 가로 전환 및 테두리 없는 축소 버튼 스타일
                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                updateFloatingButtonAppearance(true)
                hideSystemUI()
            }

            override fun onHideCustomView() {
                if (customView == null) return
                fullscreenContainer.removeView(customView)
                fullscreenContainer.visibility = View.GONE
                webView.visibility = View.VISIBLE
                customView = null
                customViewCallback = null
                isFullscreen = false

                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                updateFloatingButtonAppearance(false)
                showSystemUI()
            }
        }
    }

    private fun updateFloatingButtonAppearance(fullscreen: Boolean) {
        val lp = btnFloatingToggle.layoutParams as FrameLayout.LayoutParams
        if (fullscreen) {
            // 전체화면 시 테두리 없는 축소 '+' 버튼
            lp.width = dp(42)
            lp.height = dp(42)
            btnFloatingToggle.textSize = 18f
            btnFloatingToggle.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#55000000"))
            }
        } else {
            // 일반 화면 60x60 버튼
            lp.width = dp(60)
            lp.height = dp(60)
            btnFloatingToggle.textSize = 24f
            btnFloatingToggle.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#CC1E1E2E"))
                setStroke(dp(1), Color.parseColor("#66FFFFFF"))
            }
        }
        btnFloatingToggle.layoutParams = lp
    }

    private fun hideSystemUI() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                )
        }
    }

    private fun showSystemUI() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
        }
    }

    // 페이지 내 자막 자동 캡처, 기본 자막 숨김, 영상 시간 추출, 한글 검색 가로채기 JS
    private fun injectUniversalScripts() {
        val js = """
            (function() {
                if (window.__reanimeInjected) return;
                window.__reanimeInjected = true;

                // 1. 웹 플레이어 기본 자막 강제 숨김 CSS
                const style = document.createElement('style');
                style.innerHTML = `
                    video::cue, .jw-captions, .plyr__captions, .art-subtitle, .vjs-text-track-display, [class*="subtitle"], [class*="caption"] {
                        opacity: 0 !important;
                        visibility: hidden !important;
                        display: none !important;
                    }
                `;
                document.head.appendChild(style);

                // 2. fetch / XHR 후킹으로 스트리밍 자막 URL 자동 캡처
                const origFetch = window.fetch;
                window.fetch = async function(...args) {
                    const res = await origFetch.apply(this, args);
                    try {
                        const url = typeof args[0] === 'string' ? args[0] : (args[0] && args[0].url);
                        if (url && /\.(vtt|srt|ass)(\?|$)/i.test(url)) {
                            window.ReAnimeBridge.onSubtitleUrlDetected(url);
                        }
                    } catch(e) {}
                    return res;
                };

                // 3. 비디오 재생 시간 및 현재 작품 제목 보고 (50ms 주기)
                setInterval(() => {
                    const videos = document.querySelectorAll('video');
                    for (const v of videos) {
                        if (!v.paused || v.currentTime > 0) {
                            window.ReAnimeBridge.onVideoTimeUpdate(v.currentTime);
                            break;
                        }
                    }
                    const h1 = document.querySelector('h1, .anime-title, .entry-title');
                    const titleText = h1 ? h1.innerText.trim() : document.title;
                    if (titleText) {
                        window.ReAnimeBridge.onTitleDetected(titleText);
                    }
                }, 50);

                // 4. 검색창 한글 입력 시 영문/로마자 자동 변환 검색 가로채기
                document.addEventListener('submit', function(e) {
                    const input = e.target.querySelector('input[type="search"], input[type="text"], input[name*="s"], input[name*="q"]');
                    if (input && /[가-힣]/.test(input.value)) {
                        e.preventDefault();
                        window.ReAnimeBridge.onKoreanSearchSubmit(input.value.trim());
                    }
                }, true);
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    inner class JsBridge {
        @JavascriptInterface
        fun onVideoTimeUpdate(timeSec: Double) {
            latestVideoTimeSec = timeSec
        }

        @JavascriptInterface
        fun onTitleDetected(title: String) {
            if (title.isNotBlank() && title != currentTitleHint) {
                currentTitleHint = title
                tryRestoreFromFifoCache(title)
            }
        }

        @JavascriptInterface
        fun onSubtitleUrlDetected(url: String) {
            if (url != lastCapturedSubUrl) {
                lastCapturedSubUrl = url
                downloadAndApplyRemoteSubtitle(url, autoTranslateIfForeign = true)
            }
        }

        @JavascriptInterface
        fun onKoreanSearchSubmit(koreanQuery: String) {
            executor.execute {
                val translated = translateKoreanTitleToEnglish(koreanQuery)
                mainHandler.post {
                    toast("검색 변환: $koreanQuery → $translated")
                    val encoded = URLEncoder.encode(translated, "UTF-8")
                    webView.loadUrl("${TARGET_URL}?s=$encoded")
                }
            }
        }
    }

    private fun startSubtitleSyncLoop() {
        mainHandler.post(object : Runnable {
            override fun run() {
                if (isSubtitleEnabled && subtitleEntries.isNotEmpty()) {
                    val targetTime = latestVideoTimeSec + syncOffsetSec
                    val cue = subtitleEntries.firstOrNull { targetTime in it.startSec..it.endSec }
                    if (cue != null) {
                        tvNativeSubtitle.text = cue.text
                        if (tvNativeSubtitle.visibility != View.VISIBLE) {
                            tvNativeSubtitle.visibility = View.VISIBLE
                        }
                    } else {
                        tvNativeSubtitle.visibility = View.GONE
                    }
                } else {
                    tvNativeSubtitle.visibility = View.GONE
                }
                mainHandler.postDelayed(this, 50)
            }
        })
    }

    // --- 자막 파싱 및 인코딩 자동 감지 (UTF-8 / EUC-KR 지원) ---
    private fun loadSubtitleFromUri(uri: Uri) {
        executor.execute {
            try {
                contentResolver.openInputStream(uri)?.use { rawStream ->
                    val bytes = extractZipIfNeeded(rawStream)
                    val text = decodeBytesSmart(bytes)
                    val parsed = parseAnySubtitle(text)
                    mainHandler.post {
                        applyParsedSubtitles(parsed, uri.lastPathSegment ?: "local_sub")
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { toast("자막 로드 오류: ${e.message}") }
            }
        }
    }

    private fun downloadAndApplyRemoteSubtitle(urlStr: String, autoTranslateIfForeign: Boolean = false) {
        executor.execute {
            try {
                val directUrl = convertGoogleDriveToDirectUrl(urlStr)
                val conn = (URL(directUrl).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 15000
                    setRequestProperty("User-Agent", "Mozilla/5.0")
                }
                val bytes = conn.inputStream.use { extractZipIfNeeded(it) }
                val text = decodeBytesSmart(bytes)
                val parsed = parseAnySubtitle(text)

                mainHandler.post {
                    if (parsed.isEmpty()) {
                        toast("자막 대사를 추출하지 못했습니다.")
                        return@post
                    }
                    applyParsedSubtitles(parsed, directUrl)
                    val sampleText = parsed.take(10).joinToString(" ") { it.text }
                    val hasKorean = Pattern.compile("[가-힣]").matcher(sampleText).find()
                    if (autoTranslateIfForeign && !hasKorean) {
                        startAiTranslation(parsed)
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { toast("원격 자막 다운로드 실패: ${e.message}") }
            }
        }
    }

    private fun extractZipIfNeeded(input: InputStream): ByteArray {
        val buffered = BufferedInputStream(input)
        buffered.mark(4)
        val header = ByteArray(4)
        val read = buffered.read(header)
        buffered.reset()

        // ZIP 시그니처 (PK\x03\x04) 확인
        if (read == 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()) {
            ZipInputStream(buffered).use { zis ->
                var entry = zis.nextEntry
                while (entry != null) {
                    val name = entry.name.lowercase(Locale.ROOT)
                    if (!entry.isDirectory && (name.endsWith(".ass") || name.endsWith(".srt") || name.endsWith(".smi") || name.endsWith(".vtt"))) {
                        return zis.readBytes()
                    }
                    entry = zis.nextEntry
                }
            }
        }
        return buffered.readBytes()
    }

    private fun decodeBytesSmart(bytes: ByteArray): String {
        // UTF-8 BOM 또는 유효한 UTF-8 검증 후 실패 시 EUC-KR(CP949)로 디코딩
        val utf8 = String(bytes, Charsets.UTF_8)
        return if (utf8.contains('\uFFFD')) {
            String(bytes, Charset.forName("MS949"))
        } else {
            utf8.removePrefix("\uFEFF")
        }
    }

    private fun parseAnySubtitle(raw: String): MutableList<SubtitleCue> {
        val trimmed = raw.trim()
        return when {
            trimmed.contains("[Script Info]", ignoreCase = true) || trimmed.contains("Dialogue:", ignoreCase = true) -> parseAss(trimmed)
            trimmed.contains("<SAMI>", ignoreCase = true) || trimmed.contains("<SYNC", ignoreCase = true) -> parseSmi(trimmed)
            else -> parseSrtOrVtt(trimmed)
        }
    }

    private fun parseSrtOrVtt(content: String): MutableList<SubtitleCue> {
        val list = mutableListOf<SubtitleCue>()
        val blocks = content.replace("\r\n", "\n").split("\n\n")
        val timeRegex = Pattern.compile("(\\d{1,2}:)?(\\d{2}):(\\d{2})[,.](\\d{3})\\s*-->\\s*(\\d{1,2}:)?(\\d{2}):(\\d{2})[,.](\\d{3})")

        for (block in blocks) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLineIdx = lines.indexOfFirst { timeRegex.matcher(it).find() }
            if (timeLineIdx != -1) {
                val m = timeRegex.matcher(lines[timeLineIdx])
                if (m.find()) {
                    val sH = m.group(1)?.replace(":", "")?.toIntOrNull() ?: 0
                    val sM = m.group(2)!!.toInt()
                    val sS = m.group(3)!!.toInt()
                    val sMs = m.group(4)!!.toInt()

                    val eH = m.group(5)?.replace(":", "")?.toIntOrNull() ?: 0
                    val eM = m.group(6)!!.toInt()
                    val eS = m.group(7)!!.toInt()
                    val eMs = m.group(8)!!.toInt()

                    val start = sH * 3600 + sM * 60 + sS + sMs / 1000.0
                    val end = eH * 3600 + eM * 60 + eS + eMs / 1000.0
                    val text = lines.drop(timeLineIdx + 1).joinToString("\n")
                        .replace(Regex("<[^>]*>"), "")
                        .replace(Regex("\\{[^}]*\\}"), "")
                        .trim()
                    if (text.isNotEmpty()) list.add(SubtitleCue(start, end, text))
                }
            }
        }
        return list
    }

    private fun parseAss(content: String): MutableList<SubtitleCue> {
        val list = mutableListOf<SubtitleCue>()
        for (line in content.lines()) {
            if (line.startsWith("Dialogue:", ignoreCase = true)) {
                val parts = line.substringAfter(":").split(",", limit = 10)
                if (parts.size >= 10) {
                    val start = parseAssTimestamp(parts[1].trim())
                    val end = parseAssTimestamp(parts[2].trim())
                    val text = parts[9]
                        .replace("\\N", "\n")
                        .replace("\\n", "\n")
                        .replace(Regex("\\{[^}]*\\}"), "")
                        .trim()
                    if (text.isNotEmpty()) list.add(SubtitleCue(start, end, text))
                }
            }
        }
        return list
    }

    private fun parseAssTimestamp(ts: String): Double {
        val p = ts.split(":")
        if (p.size != 3) return 0.0
        val h = p[0].toIntOrNull() ?: 0
        val m = p[1].toIntOrNull() ?: 0
        val s = p[2].toDoubleOrNull() ?: 0.0
        return h * 3600 + m * 60 + s
    }

    private fun parseSmi(content: String): MutableList<SubtitleCue> {
        val list = mutableListOf<SubtitleCue>()
        val syncPattern = Pattern.compile("<SYNC\\s+Start\\s*=\\s*[\"']?(\\d+)[\"']?[^>]*>(.*?)(?=<SYNC|</BODY|</SAMI|$)", Pattern.CASE_INSENSITIVE or Pattern.DOTALL)
        val matcher = syncPattern.matcher(content)
        val rawCues = mutableListOf<Pair<Double, String>>()

        while (matcher.find()) {
            val startMs = matcher.group(1)?.toLongOrNull() ?: continue
            val body = matcher.group(2) ?: ""
            val clean = body
                .replace(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE), "\n")
                .replace(Regex("<[^>]*>"), "")
                .replace("&nbsp;", " ")
                .trim()
            rawCues.add(Pair(startMs / 1000.0, clean))
        }
        for (i in rawCues.indices) {
            val (start, text) = rawCues[i]
            val end = if (i + 1 < rawCues.size) rawCues[i + 1].first else start + 4.0
            if (text.isNotEmpty()) list.add(SubtitleCue(start, end, text))
        }
        return list
    }

    private fun applyParsedSubtitles(cues: MutableList<SubtitleCue>, sourceId: String) {
        subtitleEntries = cues
        currentSubHash = sourceId
        isSubtitleEnabled = true
        saveCurrentSubToFifoCache()
        toast("자막 적용 완료 (${cues.size}줄)")
    }

    // --- Gemini 3.0 -> 3.1 -> Gemma 4 폴백 AI 번역 (청크 타임아웃 & 말미 멈춤 해결) ---
    private fun startAiTranslation(sourceCues: List<SubtitleCue>) {
        if (isTranslating) {
            toast("이미 AI 번역이 진행 중입니다.")
            return
        }
        val apiKey = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).getString(KEY_GEMINI_API, "")?.trim() ?: ""
        if (apiKey.isEmpty()) {
            toast("먼저 API 설정에서 Gemini API 키를 저장해 주세요.")
            return
        }

        isTranslating = true
        executor.execute {
            try {
                val translatedCues = sourceCues.toMutableList()
                val chunkSize = 40
                val totalChunks = (sourceCues.size + chunkSize - 1) / chunkSize

                for (chunkIdx in 0 until totalChunks) {
                    val from = chunkIdx * chunkSize
                    val to = minOf(from + chunkSize, sourceCues.size)
                    val slice = sourceCues.subList(from, to)

                    val inputJson = JSONArray()
                    slice.forEachIndexed { idx, cue ->
                        inputJson.put(JSONObject().apply {
                            put("id", idx)
                            put("text", cue.text)
                        })
                    }

                    val prompt = """
                        Translate the following anime subtitle lines from any source language into natural Korean.
                        CRITICAL RULES:
                        1. Keep Japanese/Chinese/Korean character names in Surname + Given Name order (성+이름 순서 유지, e.g., '아마미야 렌', '토오사카 린').
                        2. Preserve line breaks (\n) and match the exact JSON array structure: [{"id":0,"text":"번역문"}, ...].
                        3. Output ONLY valid JSON array with no markdown fences or extra commentary.
                        Input:
                        $inputJson
                    """.trimIndent()

                    val responseJsonText = requestGeminiWithFallback(apiKey, prompt)
                    val cleanJson = responseJsonText
                        .removePrefix("```json")
                        .removePrefix("```")
                        .removeSuffix("```")
                        .trim()

                    val resultArr = JSONArray(cleanJson)
                    for (i in 0 until resultArr.length()) {
                        val obj = resultArr.getJSONObject(i)
                        val relId = obj.getInt("id")
                        val trText = obj.getString("text")
                        if (from + relId < translatedCues.size) {
                            val orig = translatedCues[from + relId]
                            translatedCues[from + relId] = orig.copy(text = trText)
                        }
                    }

                    // 실시간으로 번역된 청크 즉시 반영 (말미까지 기다리지 않아도 시청 가능)
                    val percent = (((chunkIdx + 1).toDouble() / totalChunks) * 100).toInt()
                    mainHandler.post {
                        subtitleEntries = translatedCues.toMutableList()
                        progressBar.progress = percent
                        tvProgressStatus.text = "AI 번역 진행 중 ($percent%)"
                    }
                    Thread.sleep(350) // Rate limit 완충 딜레이
                }

                mainHandler.post {
                    saveCurrentSubToFifoCache()
                    tvProgressStatus.text = "AI 번역 완료 (100%)"
                    toast("AI 자막 번역이 완료되었습니다.")
                }
            } catch (e: Exception) {
                mainHandler.post {
                    tvProgressStatus.text = "번역 중단: ${e.message}"
                    toast("AI 번역 오류: ${e.message}")
                }
            } finally {
                isTranslating = false
            }
        }
    }

    private fun requestGeminiWithFallback(apiKey: String, prompt: String): String {
        var lastError: Exception? = null
        for (model in AI_MODELS) {
            try {
                val url = URL("[https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey](https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent?key=$apiKey)")
                val conn = (url.openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 15000 // 무한 대기 방지 타임아웃
                    readTimeout = 45000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json; charset=UTF-8")
                }

                val body = JSONObject().apply {
                    put("contents", JSONArray().put(
                        JSONObject().put("parts", JSONArray().put(
                            JSONObject().put("text", prompt)
                        ))
                    ))
                }

                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }

                val code = conn.responseCode
                if (code == 200) {
                    val resStr = conn.inputStream.bufferedReader(Charsets.UTF_8).readText()
                    val root = JSONObject(resStr)
                    return root.getJSONArray("candidates")
                        .getJSONObject(0)
                        .getJSONObject("content")
                        .getJSONArray("parts")
                        .getJSONObject(0)
                        .getString("text")
                } else {
                    val errStr = conn.errorStream?.bufferedReader()?.readText() ?: "HTTP $code"
                    lastError = RuntimeException("[$model] $code: $errStr")
                }
            } catch (e: Exception) {
                lastError = e
            }
        }
        throw lastError ?: RuntimeException("모든 AI 모델 호출 실패")
    }

    // --- 애니시아(Anissia) 무료 한글/영문 제목 변환 자동 검색 ---
    private fun searchAnissiaSubtitles() {
        val rawTitle = currentTitleHint.ifBlank { webView.title ?: "" }
        if (rawTitle.isBlank()) {
            toast("현재 페이지에서 작품 제목을 찾지 못했습니다.")
            return
        }
        toast("애니시아 자막 검색 중: $rawTitle")

        executor.execute {
            try {
                val koreanTitle = resolveKoreanAnimeTitle(rawTitle)
                val cleanQuery = koreanTitle
                    .replace(Regex("(?i)(season|part|cour|자막|다시보기|\\d+화|\\d+기).*"), "")
                    .trim()

                val apiUrl = URL("[https://api.anissia.net/anime/list/0?q=$](https://api.anissia.net/anime/list/0?q=$){URLEncoder.encode(cleanQuery, "UTF-8")}")
                val conn = (apiUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 10000
                }
                val jsonRes = JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).readText())
                val list = jsonRes.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()

                if (list.length() == 0) {
                    mainHandler.post { toast("애니시아 검색 결과 없음 ($cleanQuery)") }
                    return@execute
                }

                val animeNo = list.getJSONObject(0).getInt("animeNo")
                val subject = list.getJSONObject(0).getString("subject")

                val captionUrl = URL("[https://api.anissia.net/anime/caption/animeNo/$animeNo](https://api.anissia.net/anime/caption/animeNo/$animeNo)")
                val capConn = (captionUrl.openConnection() as HttpURLConnection).apply {
                    connectTimeout = 10000
                    readTimeout = 10000
                }
                val capRes = JSONObject(capConn.inputStream.bufferedReader(Charsets.UTF_8).readText())
                val captions = capRes.optJSONArray("data") ?: JSONArray()

                mainHandler.post {
                    anissiaResultContainer.removeAllViews()
                    anissiaResultContainer.visibility = View.VISIBLE

                    val header = TextView(this).apply {
                        text = "검색됨: $subject (${captions.length()}개 자막)"
                        setTextColor(Color.CYAN)
                        textSize = 12f
                    }
                    anissiaResultContainer.addView(header)

                    for (i in 0 until captions.length()) {
                        val item = captions.getJSONObject(i)
                        val maker = item.optString("name", "제작자")
                        val ep = item.optString("episode", "")
                        val website = item.optString("website", "")

                        val btn = createActionBtn("[$ep화] $maker") {
                            if (website.isNotBlank()) {
                                val direct = convertGoogleDriveToDirectUrl(website)
                                if (isSubtitleFileUrl(direct)) {
                                    downloadAndApplyRemoteSubtitle(direct)
                                } else {
                                    creatorWebContainer.visibility = View.VISIBLE
                                    creatorWebView.loadUrl(website)
                                }
                            }
                        }
                        anissiaResultContainer.addView(btn)
                    }
                }
            } catch (e: Exception) {
                mainHandler.post { toast("애니시아 조회 오류: ${e.message}") }
            }
        }
    }

    private fun resolveKoreanAnimeTitle(title: String): String {
        if (Pattern.compile("[가-힣]").matcher(title).find()) return title
        return try {
            val encoded = URLEncoder.encode(title, "UTF-8")
            val url = URL("[https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ko&dt=t&q=$encoded](https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ko&dt=t&q=$encoded)")
            val res = url.openStream().bufferedReader(Charsets.UTF_8).readText()
            JSONArray(res).getJSONArray(0).getJSONArray(0).getString(0)
        } catch (_: Exception) {
            title
        }
    }

    private fun translateKoreanTitleToEnglish(korean: String): String {
        return try {
            val encoded = URLEncoder.encode(korean, "UTF-8")
            val url = URL("[https://translate.googleapis.com/translate_a/single?client=gtx&sl=ko&tl=en&dt=t&q=$encoded](https://translate.googleapis.com/translate_a/single?client=gtx&sl=ko&tl=en&dt=t&q=$encoded)")
            val res = url.openStream().bufferedReader(Charsets.UTF_8).readText()
            JSONArray(res).getJSONArray(0).getJSONArray(0).getString(0)
        } catch (_: Exception) {
            korean
        }
    }

    private fun convertGoogleDriveToDirectUrl(url: String): String {
        val m = Pattern.compile("drive\\.google\\.com/file/d/([a-zA-Z0-9_-]+)").matcher(url)
        return if (m.find()) {
            "[https://drive.google.com/uc?export=download&id=$](https://drive.google.com/uc?export=download&id=$){m.group(1)}"
        } else {
            url
        }
    }

    private fun isSubtitleFileUrl(url: String): Boolean {
        val lower = url.lowercase(Locale.ROOT)
        return lower.contains(".ass") || lower.contains(".srt") || lower.contains(".smi") ||
            lower.contains(".vtt") || lower.contains(".zip") || lower.contains("export=download")
    }

    // --- FIFO 10개 자막 캐시 ---
    private fun saveCurrentSubToFifoCache() {
        if (currentTitleHint.isBlank() || subtitleEntries.isEmpty()) return
        try {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_FIFO_SUBS, "[]"))
            val newArr = JSONArray()

            val currentObj = JSONObject().apply {
                put("title", currentTitleHint)
                put("sync", syncOffsetSec)
                val cuesArr = JSONArray()
                subtitleEntries.forEach {
                    cuesArr.put(JSONObject().apply {
                        put("s", it.startSec)
                        put("e", it.endSec)
                        put("t", it.text)
                    })
                }
                put("cues", cuesArr)
            }
            newArr.put(currentObj)

            for (i in 0 until arr.length()) {
                if (newArr.length() >= MAX_FIFO_CACHE) break
                val item = arr.getJSONObject(i)
                if (item.optString("title") != currentTitleHint) {
                    newArr.put(item)
                }
            }
            prefs.edit().putString(KEY_FIFO_SUBS, newArr.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun tryRestoreFromFifoCache(title: String) {
        try {
            val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val arr = JSONArray(prefs.getString(KEY_FIFO_SUBS, "[]"))
            for (i in 0 until arr.length()) {
                val item = arr.getJSONObject(i)
                if (item.optString("title") == title) {
                    val restored = mutableListOf<SubtitleCue>()
                    val cuesArr = item.getJSONArray("cues")
                    for (j in 0 until cuesArr.length()) {
                        val c = cuesArr.getJSONObject(j)
                        restored.add(SubtitleCue(c.getDouble("s"), c.getDouble("e"), c.getString("t")))
                    }
                    syncOffsetSec = item.optDouble("sync", 0.0)
                    mainHandler.post {
                        subtitleEntries = restored
                        updateStyleStatusText()
                    }
                    break
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun applySubtitleStyle() {
        tvNativeSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, subFontSizeSp)
        val lp = tvNativeSubtitle.layoutParams as FrameLayout.LayoutParams
        lp.bottomMargin = dp(subBottomMarginDp)
        tvNativeSubtitle.layoutParams = lp

        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_SUB_SIZE, subFontSizeSp)
            .putInt(KEY_SUB_BOTTOM, subBottomMarginDp)
            .apply()
        updateStyleStatusText()
    }

    private fun updateStyleStatusText() {
        tvSyncValue.text = "싱크: ${syncOffsetSec}s | 크기: ${subFontSizeSp.toInt()}sp | 하단여백: ${subBottomMarginDp}dp"
    }

    private fun createSectionHeader(title: String): TextView {
        return TextView(this).apply {
            text = title
            setTextColor(Color.parseColor("#89B4FA"))
            typeface = Typeface.DEFAULT_BOLD
            textSize = 14f
            setPadding(0, dp(10), 0, dp(4))
        }
    }

    private fun createActionBtn(label: String, onClick: () -> Unit): Button {
        return Button(this).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            setTextColor(Color.WHITE)
            setOnClickListener { onClick() }
        }
    }

    private fun dp(value: Int): Int {
        return TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_DIP, value.toFloat(), resources.displayMetrics
        ).toInt()
    }

    private fun toast(msg: String) {
        Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
    }

    override fun onDestroy() {
        executor.shutdownNow()
        super.onDestroy()
    }
}
