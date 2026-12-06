package com.example.reanime

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.text.InputType
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlinx.coroutines.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    // 무료 티어에서 할당량이 넉넉하고 안정적인 모델
    private val GEMINI_MODEL = "gemini-2.5-flash"
    private val PREFS_NAME = "reanime_prefs"
    private val KEY_GEMINI_API = "gemini_api_key"

    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var menuContainer: LinearLayout
    private lateinit var btnToggleMenu: Button
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var rawAssContent: String = ""
    // 감지된 웹 자막 URL 목록 (언어 구분 없이 전부 수집)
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
                contentResolver.openInputStream(it)?.bufferedReader(Charsets.UTF_8)?.use { reader ->
                    rawAssContent = reader.readText()
                    injectAssSubtitleToWebView(rawAssContent)
                    Toast.makeText(this, "로컬 .ASS 자막 적용 완료", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this, "자막 파일 읽기 실패: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        webView = findViewById(R.id.webView)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)
        menuContainer = findViewById(R.id.menuContainer)
        btnToggleMenu = findViewById(R.id.btnToggleMenu)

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

                // 영어, 일본어, 중국어 등 모든 언어의 자막 파일(.vtt, .srt, .ass) URL 수집
                if (lowerUrl.contains(".vtt") || lowerUrl.contains(".srt") || lowerUrl.contains(".ass")) {
                    synchronized(detectedSubtitleUrls) {
                        detectedSubtitleUrls.add(url)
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
                injectAdBlockCssAndSubtitleEngine()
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

                webView.visibility = View.GONE
                fullscreenContainer.visibility = View.VISIBLE
                fullscreenContainer.addView(view)

                findViewById<View>(R.id.controlOverlay).bringToFront()

                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                hideSystemUI()
            }

            override fun onHideCustomView() {
                if (customView == null) return

                fullscreenContainer.removeView(customView)
                fullscreenContainer.visibility = View.GONE
                webView.visibility = View.VISIBLE

                customView = null
                customViewCallback?.onCustomViewHidden()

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

        webView.loadUrl("https://reanime.cz/")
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

    /**
     * 페이지 내 모든 언어의 자막 트랙(<track> + 네트워크 감지 자막)을 수집해 선택 후 한국어 번역
     */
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
                const video = document.querySelector('video');
                let hasInlineCues = false;
                if (video && video.textTracks) {
                    for (let i = 0; i < video.textTracks.length; i++) {
                        if (video.textTracks[i].cues && video.textTracks[i].cues.length > 0) {
                            hasInlineCues = true;
                            break;
                        }
                    }
                }
                return JSON.stringify({ tracks: tracks, hasInlineCues: hasInlineCues });
            })();
        """.trimIndent()

        webView.evaluateJavascript(scanJs) { rawResult ->
            try {
                val jsonStr = JSONObject("{\"v\":$rawResult}").getString("v")
                val obj = JSONObject(jsonStr)
                val tracksArr = obj.getJSONArray("tracks")
                val hasInlineCues = obj.getBoolean("hasInlineCues")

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

                if (hasInlineCues) {
                    labels.add(0, "현재 재생 중인 화면 자막 (자동 감지)")
                    urls.add(0, "INLINE_ACTIVE_TRACK")
                }

                when {
                    urls.isEmpty() -> {
                        Toast.makeText(
                            this,
                            "자막이 감지되지 않았습니다. 영상 재생 후 플레이어 자막(CC)을 한 번 켜거나 .ASS 파일을 첨부해 주세요.",
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    urls.size == 1 -> {
                        handleSelectedSubtitleSource(urls[0])
                    }
                    else -> {
                        AlertDialog.Builder(this)
                            .setTitle("한국어로 번역할 원본 자막 선택")
                            .setItems(labels.toTypedArray()) { _, which ->
                                handleSelectedSubtitleSource(urls[which])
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

    private fun handleSelectedSubtitleSource(source: String) {
        if (source == "INLINE_ACTIVE_TRACK") {
            extractInlineActiveCuesAndTranslate()
        } else {
            downloadSubtitleAndTranslate(source)
        }
    }

    private fun extractInlineActiveCuesAndTranslate() {
        val js = """
            (function() {
                const video = document.querySelector('video');
                if (!video || !video.textTracks) return "";
                for (let i = 0; i < video.textTracks.length; i++) {
                    const cues = video.textTracks[i].cues;
                    if (cues && cues.length > 0) {
                        let out = "[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n";
                        for (let j = 0; j < cues.length; j++) {
                            const c = cues[j];
                            out += "Dialogue: 0," + fmt(c.startTime) + "," + fmt(c.endTime) + ",Default,,0,0,0,," + c.text.replace(/\n/g, "\\N") + "\n";
                        }
                        return out;
                    }
                }
                function fmt(sec) {
                    const h = Math.floor(sec / 3600);
                    const m = Math.floor((sec % 3600) / 60);
                    const s = (sec % 60).toFixed(2).padStart(5, '0');
                    return h + ":" + String(m).padStart(2, '0') + ":" + s;
                }
                return "";
            })();
        """.trimIndent()

        webView.evaluateJavascript(js) { res ->
            val assData = JSONObject("{\"v\":$res}").getString("v")
            if (assData.isNotEmpty()) {
                rawAssContent = assData
                translateAssWithGemini(assData)
            } else {
                Toast.makeText(this, "화면 자막 추출에 실패했습니다.", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun downloadSubtitleAndTranslate(subUrl: String) {
        Toast.makeText(this, "자막 다운로드 완료! 한국어 번역 시작...", Toast.LENGTH_SHORT).show()
        scope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder().url(subUrl).build()
                val rawSub = httpClient.newCall(req).execute().use { it.body?.string() ?: "" }
                val assConverted = if (rawSub.contains("[Events]")) rawSub else convertVttOrSrtToAss(rawSub)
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
        val blocks = content.replace("\r\n", "\n").split("\n\n")
        val timeRegex = Regex("""(\d{1,2}:)?\d{2}:\d{2}[.,]\d{3}\s*-->\s*(\d{1,2}:)?\d{2}:\d{2}[.,]\d{3}""")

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
        val parts = t.split(":")
        return if (parts.size == 2) "0:${parts[0]}:${parts[1].take(5)}"
        else "${parts[0].trimStart('0').ifEmpty { "0" }}:${parts[1]}:${parts[2].take(5)}"
    }

    private fun injectAdBlockCssAndSubtitleEngine() {
        val js = """
            (function() {
                if (window.__reanimeEngineLoaded) return;
                window.__reanimeEngineLoaded = true;

                const style = document.createElement('style');
                style.innerHTML = `
                    iframe[src*="ads"], div[id*="ad-"], div[class*="ad-banner"], 
                    .adsbygoogle, [id*="popunder"], [class*="overlay-ad"] {
                        display: none !important;
                        visibility: hidden !important;
                        height: 0 !important;
                    }
                    #reanime-ass-overlay {
                        position: fixed;
                        bottom: 10%;
                        left: 50%;
                        transform: translateX(-50%);
                        z-index: 2147483647;
                        color: #FFFFFF;
                        font-size: 21px;
                        font-weight: 700;
                        text-align: center;
                        background: rgba(0, 0, 0, 0.45);
                        padding: 4px 12px;
                        border-radius: 6px;
                        text-shadow: -1.5px -1.5px 0 #000, 1.5px -1.5px 0 #000, -1.5px 1.5px 0 #000, 1.5px 1.5px 0 #000;
                        pointer-events: none;
                        max-width: 92vw;
                        line-height: 1.4;
                        white-space: pre-wrap;
                    }
                    #reanime-ass-overlay:empty {
                        display: none;
                    }
                    /* 한국어 번역 자막 활성화 시 기존 외국어 기본 자막 숨김 */
                    body.kr-sub-active video::cue {
                        opacity: 0 !important;
                        color: transparent !important;
                        background: transparent !important;
                    }
                    body.kr-sub-active .jw-captions,
                    body.kr-sub-active .vjs-text-track-display,
                    body.kr-sub-active .plyr__captions,
                    body.kr-sub-active [class*="subtitle"],
                    body.kr-sub-active [class*="caption"] {
                        opacity: 0 !important;
                        visibility: hidden !important;
                    }
                `;
                document.head.appendChild(style);

                const overlay = document.createElement('div');
                overlay.id = 'reanime-ass-overlay';
                document.body.appendChild(overlay);

                window.__assCues = [];

                function parseAssTime(t) {
                    const parts = t.trim().split(':');
                    if (parts.length !== 3) return 0;
                    return parseFloat(parts[0]) * 3600 + parseFloat(parts[1]) * 60 + parseFloat(parts[2]);
                }

                window.__loadAssText = function(base64Ass) {
                    const binary = atob(base64Ass);
                    const bytes = new Uint8Array(binary.length);
                    for (let i = 0; i < binary.length; i++) bytes[i] = binary.charCodeAt(i);
                    const text = new TextDecoder('utf-8').decode(bytes);

                    const cues = [];
                    const lines = text.split(/\r?\n/);
                    for (const line of lines) {
                        if (line.startsWith('Dialogue:')) {
                            const cols = line.substring(9).split(',');
                            if (cols.length >= 10) {
                                const start = parseAssTime(cols[1]);
                                const end = parseAssTime(cols[2]);
                                const rawDialogue = cols.slice(9).join(',');
                                const cleanText = rawDialogue
                                    .replace(/\{[^}]*\}/g, '')
                                    .replace(/\\N/g, '\n')
                                    .replace(/\\n/g, '\n')
                                    .trim();
                                cues.push({ start, end, text: cleanText });
                            }
                        }
                    }
                    window.__assCues = cues;
                    if (cues.length > 0) {
                        document.body.classList.add('kr-sub-active');
                    }
                };

                setInterval(() => {
                    const video = document.querySelector('video');
                    if (!video || window.__assCues.length === 0) {
                        overlay.innerText = '';
                        return;
                    }
                    const now = video.currentTime;
                    const active = window.__assCues.filter(c => now >= c.start && now <= c.end);
                    overlay.innerText = active.map(c => c.text).join('\n');
                }, 100);
            })();
        """.trimIndent()

        webView.evaluateJavascript(js, null)
    }

    private fun injectAssSubtitleToWebView(assContent: String) {
        val base64 = Base64.encodeToString(assContent.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        webView.evaluateJavascript("if(window.__loadAssText) window.__loadAssText('$base64');", null)
    }

    private fun translateAssWithGemini(assContent: String) {
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            showApiKeyDialog()
            return
        }

        Toast.makeText(this, "한국어 자막 번역 중... (영상 재생 시 바로 표시됩니다)", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            try {
                val lines = assContent.lines().toMutableList()
                val dialogueIndices = mutableListOf<Int>()
                val originalTexts = mutableListOf<String>()

                for (i in lines.indices) {
                    if (lines[i].startsWith("Dialogue:")) {
                        val cols = lines[i].substring(9).split(",")
                        if (cols.size >= 10) {
                            dialogueIndices.add(i)
                            originalTexts.add(cols.subList(9, cols.size).joinToString(","))
                        }
                    }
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

                // 한 번에 120줄씩 묶어 호출 수를 최소화 (무료 티어 분당 요청 한도 보호)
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
                            val cols = lines[lineIdx].substring(9).split(",").toMutableList()
                            val head = cols.subList(0, 9).joinToString(",")
                            lines[lineIdx] = "Dialogue:$head,${translatedArray.getString(j)}"
                        }
                    }

                    val partialAss = lines.joinToString("\n")
                    withContext(Dispatchers.Main) {
                        injectAssSubtitleToWebView(partialAss)
                    }

                    // 다음 청크 호출 전 무료 티어 속도 제한(RPM) 방지 대기
                    if (endIdx < originalTexts.size) {
                        delay(4000)
                    }
                }

                rawAssContent = lines.joinToString("\n")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "한국어 자막 번역 완료!", Toast.LENGTH_SHORT).show()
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

                // 429 속도 제한일 경우 15초 대기 후 자동 재시도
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
