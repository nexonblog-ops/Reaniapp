package com.example.reanime

import android.annotation.SuppressLint
import android.content.pm.ActivityInfo
import android.net.Uri
import android.os.Bundle
import android.util.Base64
import android.view.View
import android.view.WindowManager
import android.webkit.*
import android.widget.Button
import android.widget.FrameLayout
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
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

    private val AI_API_ENDPOINT = "https://api.openai.com/v1/chat/completions"
    private val AI_API_KEY = "YOUR_API_KEY_HERE"
    private val AI_MODEL = "gpt-4o-mini"

    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var rawAssContent: String = ""
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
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
                    Toast.makeText(this, "ASS 자막 적용 완료", Toast.LENGTH_SHORT).show()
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

        findViewById<Button>(R.id.btnLoadAss).setOnClickListener {
            openAssLauncher.launch(arrayOf("*/*"))
        }

        findViewById<Button>(R.id.btnAiTranslate).setOnClickListener {
            if (rawAssContent.isEmpty()) {
                Toast.makeText(this, "먼저 .ASS 자막 파일을 첨부해 주세요.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            translateAssWithAI(rawAssContent)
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
                val url = request?.url?.toString()?.lowercase() ?: return super.shouldInterceptRequest(view, request)
                if (adBlockHosts.any { url.contains(it) }) {
                    return WebResourceResponse("text/plain", "UTF-8", ByteArrayInputStream(ByteArray(0)))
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
                if (customView != null) {
                    webView.webChromeClient?.onHideCustomView()
                } else if (webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })

        webView.loadUrl("https://reanime.ro/")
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
                        bottom: 8%;
                        left: 50%;
                        transform: translateX(-50%);
                        z-index: 2147483647;
                        color: #FFFFFF;
                        font-size: 22px;
                        font-weight: 700;
                        text-align: center;
                        text-shadow: -1.5px -1.5px 0 #000, 1.5px -1.5px 0 #000, -1.5px 1.5px 0 #000, 1.5px 1.5px 0 #000, 0 2px 6px rgba(0,0,0,0.9);
                        pointer-events: none;
                        max-width: 90vw;
                        line-height: 1.4;
                        white-space: pre-wrap;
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

    private fun translateAssWithAI(assContent: String) {
        Toast.makeText(this, "AI 자막 번역 시작... (대사량에 따라 수 초 소요)", Toast.LENGTH_LONG).show()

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

                val chunkSize = 40
                for (startIdx in originalTexts.indices step chunkSize) {
                    val endIdx = minOf(startIdx + chunkSize, originalTexts.size)
                    val batch = originalTexts.subList(startIdx, endIdx)

                    val prompt = buildString {
                        appendLine("Translate the following anime subtitle lines into natural Korean.")
                        appendLine("Keep ASS tags like {\\i1} or \\N intact. Return ONLY a JSON array of translated strings in the exact same order and count.")
                        appendLine(JSONArray(batch).toString())
                    }

                    val requestJson = JSONObject().apply {
                        put("model", AI_MODEL)
                        put("messages", JSONArray().apply {
                            put(JSONObject().apply {
                                put("role", "user")
                                put("content", prompt)
                            })
                        })
                        put("temperature", 0.3)
                    }

                    val req = Request.Builder()
                        .url(AI_API_ENDPOINT)
                        .addHeader("Authorization", "Bearer $AI_API_KEY")
                        .addHeader("Content-Type", "application/json")
                        .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
                        .build()

                    val responseStr = httpClient.newCall(req).execute().use { resp ->
                        if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}: ${resp.message}")
                        resp.body?.string() ?: throw Exception("Empty response")
                    }

                    val contentStr = JSONObject(responseStr)
                        .getJSONArray("choices")
                        .getJSONObject(0)
                        .getJSONObject("message")
                        .getString("content")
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
                }

                rawAssContent = lines.joinToString("\n")
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "AI 자막 번역 완료!", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "번역 오류: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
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
