package com.example.reanime

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Html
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
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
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
import org.json.JSONTokener
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.URLEncoder
import java.nio.charset.Charset
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream
import kotlin.math.roundToLong

class MainActivity : AppCompatActivity() {

    private val UPDATE_JSON_URL =
        "https://raw.githubusercontent.com/nexonblog-ops/Reaniapp/main/version.json"

    private val TRANSLATE_MODELS = listOf(
        "gemini-3-flash-preview",
        "gemini-3.1-flash-lite-preview",
        "gemma-4-31b-it"
    )
    private val SEARCH_FALLBACK_MODELS = listOf(
        "gemini-3.1-flash-lite-preview",
        "gemma-4-31b-it",
        "gemini-3-flash-preview"
    )
    private val PREFS_NAME = "reanime_prefs"
    private val KEY_GEMINI_API = "gemini_api_key"
    private val KEY_SUB_FONT_SP = "subtitle_font_sp"
    private val KEY_SUB_POS_DP = "subtitle_pos_dp"
    private val KEY_AUTO_CLOSE_SEC = "menu_auto_close_sec"
    private val KEY_SAVED_SUBS_META = "saved_subtitles_fifo_json"
    private val KEY_ACTIVE_SUB_ID = "active_saved_subtitle_id"
    private val MAX_SAVED_SUBS = 10

    data class SubtitleCue(val startSec: Double, val endSec: Double, val text: String)
    data class AnissiaAnimeItem(val animeNo: Int, val subject: String, val originalSubject: String, val captionCount: Int)
    data class AnissiaCaptionItem(val episode: String, val name: String, val website: String, val updDt: String)
    data class SavedSubtitleEntry(
        val id: String,
        val title: String,
        val pageUrl: String,
        val fileName: String,
        val cueCount: Int,
        val syncSec: Double,
        val savedAtMs: Long
    )

    private lateinit var webView: WebView
    private lateinit var fullscreenContainer: FrameLayout
    private lateinit var tvNativeSubtitle: TextView
    private lateinit var tvStatusBanner: TextView
    private lateinit var tvLoadedSubInfo: TextView
    private lateinit var tvDetectedSubCount: TextView
    private lateinit var tvSyncOffset: TextView
    private lateinit var tvSubStyleInfo: TextView
    private var tvAutoCloseSec: TextView? = null
    private var sbAutoCloseSec: SeekBar? = null
    private var tvAppVersionInfo: TextView? = null
    private lateinit var layoutTranslateProgress: LinearLayout
    private lateinit var pbTranslateProgress: ProgressBar
    private lateinit var tvTranslatePercent: TextView
    private lateinit var menuContainer: LinearLayout
    private lateinit var controlOverlay: FrameLayout
    private lateinit var btnToggleMenu: Button
    private lateinit var btnRecentSubs: Button
    private lateinit var btnRetryTranslate: Button

    private lateinit var pageSubtitles: LinearLayout
    private lateinit var pageSyncAndStyle: LinearLayout
    private lateinit var pageApiSettings: LinearLayout
    private var pageExtraSettings: LinearLayout? = null
    private lateinit var btnTabSub: Button
    private lateinit var btnTabSync: Button
    private lateinit var btnTabApi: Button
    private var btnTabExtra: Button? = null

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var rawAssContent: String = ""
    private var currentActiveSubId: String = ""
    private var currentActiveSubTitle: String = ""
    private var lastPageUrl: String = ""
    @Volatile private var activeCues: List<SubtitleCue> = emptyList()
    @Volatile private var latestVideoTimeSec: Double = -1.0
    @Volatile private var isPlayerControlsVisible: Boolean = false
    @Volatile private var lastTimeReportMs: Long = 0L
    @Volatile private var isPlayerVisibleOnPage: Boolean = false
    @Volatile private var syncOffsetSec: Double = 0.0
    @Volatile private var playerTopCssPx: Float = -1f
    @Volatile private var playerBottomCssPx: Float = -1f
    @Volatile private var isTranslating: Boolean = false
    @Volatile private var isSearchingTitle: Boolean = false

    private var subtitleFontSizeSp: Float = 26f
    private var subtitlePosOffsetDp: Float = 24f
    private var menuAutoCloseSec: Int = 5

    private val autoCloseHandler = Handler(Looper.getMainLooper())
    private val autoCloseRunnable = Runnable {
        if (::menuContainer.isInitialized && menuContainer.visibility == View.VISIBLE && !isTranslating) {
            closeMenu()
        }
    }

    private val detectedSubtitleUrls = linkedSetOf<String>()
    private val capturedSubBodies = linkedMapOf<String, String>()
    private val searchTitleCache = mutableMapOf<String, String>()
    private val koreanTitleCache = mutableMapOf<String, String>()

    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .retryOnConnectionFailure(true)
        .followRedirects(true)
        .followSslRedirects(true)
        .build()

    private val adBlockHosts = listOf(
        "doubleclick.net", "googlesyndication.com", "googleadservices.com",
        "adnxs.com", "adsafeprotected.com", "exoclick.com", "popads.net",
        "popcash.net", "propellerads.com", "juicyads.com", "trafficjunky.com",
        "taboola.com", "outbrain.com", "yandex.ru/ads", "mc.yandex.ru",
        "adsterra.com", "hilltopads.net", "mgid.com", "adskeeper.com"
    )

    private val openAssLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        resetMenuAutoCloseTimer()
        uri?.let {
            try {
                val bytes = contentResolver.openInputStream(it)?.use { stream -> stream.readBytes() }
                    ?: throw Exception("파일을 읽을 수 없습니다.")
                applySubtitleBytes(bytes, "파일")
            } catch (e: Exception) {
                setStatus("파일 읽기 실패: ${e.message}")
            }
        }
    }

    private fun isTabletDevice(): Boolean {
        return resources.configuration.smallestScreenWidthDp >= 600
    }

    private fun defaultFontSizeSp(): Float {
        return if (isTabletDevice()) 26f else 20f
    }

    private fun defaultPosOffsetDp(): Float {
        return if (isTabletDevice()) 24f else 0f
    }

    private fun updateToggleButtonSizeForMode(isFullscreen: Boolean) {
        val density = resources.displayMetrics.density
        val sizePx = if (isFullscreen) (34f * density).toInt() else (60f * density).toInt()
        val marginBottomPx = if (isFullscreen) (36f * density).toInt() else (52f * density).toInt()

        btnToggleMenu.layoutParams = FrameLayout.LayoutParams(sizePx, sizePx)
        btnToggleMenu.setTextSize(TypedValue.COMPLEX_UNIT_SP, if (isFullscreen) 17f else 26f)

        val overlayLp = controlOverlay.layoutParams as FrameLayout.LayoutParams
        overlayLp.bottomMargin = marginBottomPx
        controlOverlay.layoutParams = overlayLp
    }

    private fun switchMenuPage(pageIndex: Int) {
        pageSubtitles.visibility = if (pageIndex == 0) View.VISIBLE else View.GONE
        pageSyncAndStyle.visibility = if (pageIndex == 1) View.VISIBLE else View.GONE
        pageApiSettings.visibility = if (pageIndex == 2) View.VISIBLE else View.GONE
        pageExtraSettings?.visibility = if (pageIndex == 3) View.VISIBLE else View.GONE

        val activeTint = ColorStateList.valueOf(Color.parseColor("#1565C0"))
        val inactiveTint = ColorStateList.valueOf(Color.parseColor("#2A2A2A"))
        btnTabSub.backgroundTintList = if (pageIndex == 0) activeTint else inactiveTint
        btnTabSync.backgroundTintList = if (pageIndex == 1) activeTint else inactiveTint
        btnTabApi.backgroundTintList = if (pageIndex == 2) activeTint else inactiveTint
        btnTabExtra?.backgroundTintList = if (pageIndex == 3) activeTint else inactiveTint
        resetMenuAutoCloseTimer()
    }

    private fun resetMenuAutoCloseTimer() {
        autoCloseHandler.removeCallbacks(autoCloseRunnable)
        if (::menuContainer.isInitialized && menuContainer.visibility == View.VISIBLE && menuAutoCloseSec in 3..10 && !isTranslating) {
            autoCloseHandler.postDelayed(autoCloseRunnable, menuAutoCloseSec * 1000L)
        }
    }

    private fun cancelMenuAutoCloseTimer() {
        autoCloseHandler.removeCallbacks(autoCloseRunnable)
    }

    private fun updateAutoCloseLabel() {
        tvAutoCloseSec?.text = if (menuAutoCloseSec == 0) "끔" else "${menuAutoCloseSec}초"
    }

    // ==================== 앱(APK) 자동 업데이트 ====================

    private fun getCurrentVersionCodeSafe(): Int {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                pInfo.longVersionCode.toInt()
            } else {
                @Suppress("DEPRECATION")
                pInfo.versionCode
            }
        } catch (_: Exception) {
            1
        }
    }

    private fun getCurrentVersionNameSafe(): String {
        return try {
            val pInfo = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                packageManager.getPackageInfo(packageName, PackageManager.PackageInfoFlags.of(0))
            } else {
                @Suppress("DEPRECATION")
                packageManager.getPackageInfo(packageName, 0)
            }
            pInfo.versionName ?: "1.0"
        } catch (_: Exception) {
            "1.0"
        }
    }

    private fun checkForAppUpdate(manualCheck: Boolean = false) {
        if (manualCheck) {
            tvAppVersionInfo?.text = "최신 버전 확인 중..."
        }

        scope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(UPDATE_JSON_URL)
                    .addHeader("Cache-Control", "no-cache")
                    .build()

                val jsonStr = httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
                    resp.body?.string() ?: ""
                }

                val localCode = getCurrentVersionCodeSafe()
                val obj = JSONObject(jsonStr)
                val remoteCode = obj.optInt("versionCode", localCode)
                val remoteName = obj.optString("versionName", "")
                val apkUrl = obj.optString("apkUrl", "").trim()
                val notes = obj.optString("notes", "새 버전이 있습니다.")

                withContext(Dispatchers.Main) {
                    if (remoteCode > localCode && apkUrl.startsWith("https://")) {
                        tvAppVersionInfo?.text = "새 버전 있음: $remoteName"
                        if (!isFinishing && !isDestroyed) {
                            cancelMenuAutoCloseTimer()
                            AlertDialog.Builder(this@MainActivity)
                                .setTitle("업데이트 알림 ($remoteName)")
                                .setMessage(notes)
                                .setPositiveButton("다운로드 및 설치") { _, _ ->
                                    downloadAndInstallApk(apkUrl)
                                }
                                .setNegativeButton("나중에") { _, _ ->
                                    resetMenuAutoCloseTimer()
                                }
                                .show()
                        }
                    } else if (manualCheck) {
                        tvAppVersionInfo?.text = "현재 최신 버전 (${getCurrentVersionNameSafe()})"
                        Toast.makeText(this@MainActivity, "이미 최신 버전입니다.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    if (manualCheck) {
                        tvAppVersionInfo?.text = "업데이트 확인 실패: ${e.message}"
                        Toast.makeText(this@MainActivity, "업데이트 확인 실패", Toast.LENGTH_SHORT).show()
                    }
                }
            }
        }
    }

    private fun downloadAndInstallApk(apkUrl: String) {
        setStatus("새 APK 다운로드 중...")
        tvAppVersionInfo?.text = "APK 다운로드 중..."
        Toast.makeText(this, "업데이트 파일 다운로드 중...", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            try {
                val updateDir = File(getExternalFilesDir(null), "updates").apply {
                    if (!exists()) mkdirs()
                }
                val apkFile = File(updateDir, "update_latest.apk")

                val req = Request.Builder().url(apkUrl).build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
                    val bytes = resp.body?.bytes() ?: throw Exception("빈 APK 파일")
                    apkFile.writeBytes(bytes)
                }

                withContext(Dispatchers.Main) {
                    setStatus("다운로드 완료 — 설치 화면 여는 중...")
                    tvAppVersionInfo?.text = "설치 화면 실행 중..."
                    installApkFile(apkFile)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    setStatus("업데이트 다운로드 실패: ${e.message}")
                    tvAppVersionInfo?.text = "다운로드 실패"
                    Toast.makeText(this@MainActivity, "다운로드 실패: ${e.message}", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    private fun installApkFile(apkFile: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            val intent = Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                Uri.parse("package:$packageName")
            )
            startActivity(intent)
            Toast.makeText(this, "'출처를 알 수 없는 앱 허용'을 켠 뒤 다시 시도해 주세요.", Toast.LENGTH_LONG).show()
            return
        }

        val apkUri = FileProvider.getUriForFile(
            this,
            "$packageName.fileprovider",
            apkFile
        )
        val installIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(apkUri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        startActivity(installIntent)
    }

    // ==================== 저장된 자막 목록(최대 10개 · 선입선출 내부 처리) ====================

    private fun getSubCacheDir(): File {
        val dir = File(filesDir, "sub_cache")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    private fun normalizePageKey(url: String): String {
        return url.substringBefore('#').trimEnd('/')
    }

    private fun loadSavedSubtitleEntries(): MutableList<SavedSubtitleEntry> {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val raw = prefs.getString(KEY_SAVED_SUBS_META, "[]") ?: "[]"
        val list = mutableListOf<SavedSubtitleEntry>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val fileName = obj.optString("fileName", "")
                val f = File(getSubCacheDir(), fileName)
                if (fileName.isNotBlank() && f.exists()) {
                    list.add(
                        SavedSubtitleEntry(
                            id = obj.optString("id", ""),
                            title = obj.optString("title", "저장된 자막"),
                            pageUrl = obj.optString("pageUrl", ""),
                            fileName = fileName,
                            cueCount = obj.optInt("cueCount", 0),
                            syncSec = obj.optDouble("syncSec", 0.0),
                            savedAtMs = obj.optLong("savedAtMs", 0L)
                        )
                    )
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun writeSavedSubtitleEntries(list: List<SavedSubtitleEntry>) {
        val arr = JSONArray()
        for (item in list) {
            arr.put(JSONObject().apply {
                put("id", item.id)
                put("title", item.title)
                put("pageUrl", item.pageUrl)
                put("fileName", item.fileName)
                put("cueCount", item.cueCount)
                put("syncSec", item.syncSec)
                put("savedAtMs", item.savedAtMs)
            })
        }
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString(KEY_SAVED_SUBS_META, arr.toString())
            .apply()
        updateRecentButtonLabel(list.size)
    }

    private fun updateRecentButtonLabel(count: Int = loadSavedSubtitleEntries().size) {
        runOnUiThread {
            if (::btnRecentSubs.isInitialized) {
                btnRecentSubs.text = "최근($count)"
            }
        }
    }

    private fun formatShortKoreanTitle(rawTitle: String, epNum: String, tag: String): String {
        val cleanBase = rawTitle
            .replace(Regex("""Watch\s+""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""Episode\s*\d+(?:\.\d+)?.*$""", RegexOption.IGNORE_CASE), "")
            .replace(Regex("""Re:?Anime.*$""", RegexOption.IGNORE_CASE), "")
            .trim()

        val korBase = koreanTitleCache[cleanBase]
            ?: if (cleanBase.any { it in '\uAC00'..'\uD7A3' }) {
                cleanBase
            } else {
                cleanBase.take(18).ifBlank { "작품" }
            }

        val epPart = if (epNum.isNotBlank()) " ${epNum}화" else ""
        return "$korBase$epPart ($tag)"
    }

    private fun buildCompactKoreanTitleAsync(sourceTag: String, onReady: (String) -> Unit) {
        val extractJs = """
            (function() {
                let title = "";
                let ep = "";
                const bodyText = document.body ? document.body.innerText : "";
                const m = bodyText.match(/Home\s*>\s*([^\n>]+)\s*>\s*Episode\s*(\d+(?:\.\d+)?)/i);
                if (m) {
                    title = m[1].trim();
                    ep = m[2].trim();
                } else {
                    const dt = document.title || "";
                    const em = dt.match(/Episode\s*(\d+(?:\.\d+)?)/i);
                    if (em) ep = em[1];
                    title = dt.replace(/Watch\s+/i, "").replace(/Episode\s*\d+.*$/i, "").replace(/Re:?Anime.*$/i, "").trim();
                }
                return JSON.stringify({ title: title, ep: ep });
            })();
        """.trimIndent()

        webView.evaluateJavascript(extractJs) { jsonStr ->
            var rawTitle = ""
            var ep = ""
            try {
                if (!jsonStr.isNullOrBlank() && jsonStr != "null") {
                    val obj = JSONObject(JSONTokener(jsonStr).nextValue().toString())
                    rawTitle = obj.optString("title", "").trim()
                    ep = obj.optString("ep", "").trim()
                }
            } catch (_: Exception) {}

            if (rawTitle.isBlank()) {
                onReady(formatShortKoreanTitle("", ep, sourceTag))
                return@evaluateJavascript
            }

            if (rawTitle.any { it in '\uAC00'..'\uD7A3' }) {
                koreanTitleCache[rawTitle] = rawTitle
                onReady(formatShortKoreanTitle(rawTitle, ep, sourceTag))
                return@evaluateJavascript
            }

            if (koreanTitleCache.containsKey(rawTitle)) {
                onReady(formatShortKoreanTitle(rawTitle, ep, sourceTag))
                return@evaluateJavascript
            }

            scope.launch(Dispatchers.IO) {
                var korTitle = ""
                try {
                    val encoded = URLEncoder.encode(rawTitle, "UTF-8")
                    val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=auto&tl=ko&dt=t&q=$encoded"
                    val req = Request.Builder().url(url).addHeader("User-Agent", "Mozilla/5.0").build()
                    httpClient.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val arr = JSONArray(resp.body?.string() ?: "")
                            val sentences = arr.getJSONArray(0)
                            val sb = StringBuilder()
                            for (i in 0 until sentences.length()) {
                                sb.append(sentences.getJSONArray(i).getString(0))
                            }
                            korTitle = sb.toString().trim()
                        }
                    }
                } catch (_: Exception) {}

                val finalTitle = if (korTitle.isNotBlank()) korTitle else rawTitle.take(18)
                koreanTitleCache[rawTitle] = finalTitle
                withContext(Dispatchers.Main) {
                    onReady(formatShortKoreanTitle(rawTitle, ep, sourceTag))
                }
            }
        }
    }

    private fun saveCurrentSubtitleToFifoCache(
        assText: String,
        cueCount: Int,
        displayTitle: String,
        syncSec: Double,
        existingId: String? = null
    ) {
        if (assText.isBlank() || cueCount <= 0) return
        val list = loadSavedSubtitleEntries()
        val pageKey = normalizePageKey(lastPageUrl)

        val targetId = existingId?.takeIf { it.isNotBlank() }
            ?: if (pageKey.isNotBlank()) {
                list.firstOrNull { it.pageUrl == pageKey }?.id
            } else {
                null
            } ?: "sub_${System.currentTimeMillis()}"

        val oldIdx = list.indexOfFirst { it.id == targetId }
        val fileName = if (oldIdx != -1) list[oldIdx].fileName else "$targetId.ass"
        if (oldIdx != -1) {
            list.removeAt(oldIdx)
        }

        while (list.size >= MAX_SAVED_SUBS) {
            val oldest = list.removeAt(0)
            try {
                File(getSubCacheDir(), oldest.fileName).delete()
            } catch (_: Exception) {}
        }

        try {
            File(getSubCacheDir(), fileName).writeText(assText, Charsets.UTF_8)
            val entry = SavedSubtitleEntry(
                id = targetId,
                title = displayTitle,
                pageUrl = pageKey,
                fileName = fileName,
                cueCount = cueCount,
                syncSec = syncSec,
                savedAtMs = System.currentTimeMillis()
            )
            list.add(entry)
            currentActiveSubId = targetId
            currentActiveSubTitle = displayTitle
            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_ACTIVE_SUB_ID, targetId)
                .apply()
            writeSavedSubtitleEntries(list)
        } catch (_: Exception) {}
    }

    private fun updateSavedSyncForActiveSubtitle(newSyncSec: Double) {
        if (currentActiveSubId.isBlank()) return
        val list = loadSavedSubtitleEntries()
        val idx = list.indexOfFirst { it.id == currentActiveSubId }
        if (idx != -1) {
            val cur = list[idx]
            list[idx] = cur.copy(syncSec = newSyncSec)
            writeSavedSubtitleEntries(list)
        }
    }

    private fun applySavedSubtitleEntry(entry: SavedSubtitleEntry, bindToCurrentPage: Boolean = true): Boolean {
        return try {
            val file = File(getSubCacheDir(), entry.fileName)
            if (!file.exists()) return false
            val assText = file.readText(Charsets.UTF_8)
            val parsed = parseAssToCues(assText)
            if (parsed.isEmpty()) return false

            rawAssContent = assText
            activeCues = parsed
            syncOffsetSec = entry.syncSec
            currentActiveSubId = entry.id
            currentActiveSubTitle = entry.title
            enableHideOriginalSubtitlesFlag()

            getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
                .putString(KEY_ACTIVE_SUB_ID, entry.id)
                .apply()

            if (bindToCurrentPage) {
                val curPage = normalizePageKey(lastPageUrl)
                if (curPage.isNotBlank() && curPage != entry.pageUrl) {
                    val list = loadSavedSubtitleEntries()
                    val idx = list.indexOfFirst { it.id == entry.id }
                    if (idx != -1) {
                        list[idx] = list[idx].copy(pageUrl = curPage)
                        writeSavedSubtitleEntries(list)
                    }
                }
            }

            runOnUiThread {
                updateSyncLabel()
                tvLoadedSubInfo.text = "${entry.title} · ${parsed.size}줄"
                tvStatusBanner.text = "자막 적용됨 (${String.format(Locale.US, "%+.1fs", syncOffsetSec)})"
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun restoreLastSavedSubtitleOnLaunch() {
        val list = loadSavedSubtitleEntries()
        updateRecentButtonLabel(list.size)
        if (list.isEmpty()) return

        val activeId = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_ACTIVE_SUB_ID, "") ?: ""
        val target = list.firstOrNull { it.id == activeId } ?: list.last()
        applySavedSubtitleEntry(target, bindToCurrentPage = false)
    }

    private fun showRecentSubtitlesDialog() {
        cancelMenuAutoCloseTimer()
        val list = loadSavedSubtitleEntries()
        if (list.isEmpty()) {
            resetMenuAutoCloseTimer()
            Toast.makeText(this, "저장된 자막이 없습니다. (최대 10개 자동 저장)", Toast.LENGTH_SHORT).show()
            return
        }

        val reversed = list.asReversed()
        val items = reversed.map { entry ->
            val activeMark = if (entry.id == currentActiveSubId && activeCues.isNotEmpty()) "✔ " else ""
            val syncStr = String.format(Locale.US, "%+.1fs", entry.syncSec)
            "$activeMark${entry.title} · 싱크 $syncStr"
        }.toTypedArray()

        AlertDialog.Builder(this)
            .setTitle("저장된 자막 목록 (${list.size}/${MAX_SAVED_SUBS}개)")
            .setItems(items) { _, idx ->
                val chosen = reversed[idx]
                if (applySavedSubtitleEntry(chosen, bindToCurrentPage = true)) {
                    Toast.makeText(this, "${chosen.title} 적용", Toast.LENGTH_SHORT).show()
                }
                resetMenuAutoCloseTimer()
            }
            .setNeutralButton("현재 자막 끄기") { _, _ ->
                turnOffCurrentSubtitleOnly("자막을 껐습니다.")
                resetMenuAutoCloseTimer()
            }
            .setNegativeButton("닫기") { _, _ ->
                resetMenuAutoCloseTimer()
            }
            .setOnCancelListener { resetMenuAutoCloseTimer() }
            .show()
    }

    private fun extractSubtitleFromZipIfNeeded(bytes: ByteArray): Pair<ByteArray, Boolean> {
        val isZip = bytes.size >= 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
        if (!isZip) return Pair(bytes, false)

        var fallbackBytes: ByteArray? = null
        ZipInputStream(ByteArrayInputStream(bytes)).use { zis ->
            var entry = zis.nextEntry
            while (entry != null) {
                if (!entry.isDirectory) {
                    val nameLower = entry.name.lowercase()
                    val isSubExt = nameLower.endsWith(".ass") ||
                        nameLower.endsWith(".smi") ||
                        nameLower.endsWith(".srt") ||
                        nameLower.endsWith(".vtt")

                    if (isSubExt) {
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(4096)
                        var len: Int
                        while (zis.read(buf).also { len = it } != -1) {
                            out.write(buf, 0, len)
                        }
                        val extracted = out.toByteArray()
                        if (fallbackBytes == null) fallbackBytes = extracted
                        if (extracted.isNotEmpty()) {
                            return Pair(extracted, true)
                        }
                    }
                }
                zis.closeEntry()
                entry = zis.nextEntry
            }
        }
        return if (fallbackBytes != null) Pair(fallbackBytes!!, true) else Pair(bytes, true)
    }

    private fun applySubtitleBytes(bytes: ByteArray, sourceLabel: String): Boolean {
        val (unpackedBytes, wasZip) = extractSubtitleFromZipIfNeeded(bytes)
        val finalTag = if (wasZip) "$sourceLabel/ZIP" else sourceLabel

        val decoded = decodeSubtitleBytes(unpackedBytes)
        val normalizedAss = normalizeAnySubtitleToAss(decoded)
        val parsed = parseAssToCues(normalizedAss)
        if (parsed.isEmpty()) {
            setStatus("자막 파일에서 대사를 찾지 못했습니다.")
            return false
        }

        rawAssContent = normalizedAss
        activeCues = parsed
        syncOffsetSec = 0.0
        enableHideOriginalSubtitlesFlag()

        buildCompactKoreanTitleAsync(finalTag) { compactTitle ->
            saveCurrentSubtitleToFifoCache(normalizedAss, parsed.size, compactTitle, syncOffsetSec)
            tvLoadedSubInfo.text = "$compactTitle · ${parsed.size}줄"
            tvStatusBanner.text = "자막 적용 및 저장 완료 (${parsed.size}줄)"
            Toast.makeText(this, "$compactTitle 적용 완료", Toast.LENGTH_SHORT).show()
            resetMenuAutoCloseTimer()
        }
        return true
    }

    private fun normalizeAnySubtitleToAss(decoded: String): String {
        val trimmed = decoded.trimStart()
        return when {
            trimmed.contains("Dialogue:", ignoreCase = true) -> decoded
            trimmed.contains("<SAMI", ignoreCase = true) || trimmed.contains("<SYNC", ignoreCase = true) -> convertSmiToAss(decoded)
            else -> convertVttOrSrtToAss(decoded)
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

    // ==================== 자막 큐 정리 및 영어 잔존 판별 ====================

    private fun sanitizeCuesForPlayback(rawCues: List<SubtitleCue>): List<SubtitleCue> {
        if (rawCues.isEmpty()) return emptyList()
        val sorted = rawCues
            .filter { it.text.isNotBlank() && it.endSec > it.startSec }
            .sortedBy { it.startSec }

        val result = ArrayList<SubtitleCue>(sorted.size)
        for (cue in sorted) {
            val prev = result.lastOrNull()
            if (prev != null && cue.startSec < prev.endSec) {
                val adjustedEnd = (cue.startSec - 0.02).coerceAtLeast(prev.startSec + 0.15)
                result[result.lastIndex] = prev.copy(endSec = adjustedEnd)
            }
            result.add(cue)
        }
        return result
    }

    private fun containsUntranslatedEnglish(text: String): Boolean {
        val cleaned = text
            .replace(Regex("""\{[^}]*\}"""), "")
            .replace("\\N", " ")
            .replace("\\n", " ")
            .replace(Regex("""https?://\S+"""), "")
        val words = Regex("""[A-Za-z]{2,}""").findAll(cleaned).map { it.value.lowercase() }.toList()
        if (words.isEmpty()) return false
        val allowed = setOf("ai", "bgm", "ost", "ed", "op", "pv", "cm", "tv", "sns", "gps", "ok")
        return words.any { it !in allowed }
    }

    inner class NativeBridge {
        @JavascriptInterface
        fun onVideoState(timeSec: Double, controlsVisible: Boolean) {
            latestVideoTimeSec = timeSec
            isPlayerControlsVisible = controlsVisible
            lastTimeReportMs = System.currentTimeMillis()
        }

        @JavascriptInterface
        fun onPlayerRect(visible: Boolean, topCssPx: Float, bottomCssPx: Float) {
            isPlayerVisibleOnPage = visible
            playerTopCssPx = topCssPx
            playerBottomCssPx = bottomCssPx
            runOnUiThread {
                updateSubtitlePositionInstant(customView != null)
            }
        }

        @JavascriptInterface
        fun onSubtitleUrlFound(url: String) {
            if (url.isNotBlank() && isLikelySubtitleUrl(url)) {
                synchronized(detectedSubtitleUrls) {
                    detectedSubtitleUrls.add(url)
                }
                runOnUiThread { updateDetectedCountLabel() }
            }
        }

        @JavascriptInterface
        fun onRawSubtitleCaptured(label: String, rawText: String) {
            val lowerLabel = label.lowercase()
            if (lowerLabel.endsWith(".ttf") || lowerLabel.endsWith(".otf") || lowerLabel.endsWith(".woff") || lowerLabel.endsWith(".woff2")) {
                return
            }
            if (rawText.contains("-->") || rawText.contains("Dialogue:", ignoreCase = true)) {
                val key = label.ifBlank { "캡처된 자막 #${capturedSubBodies.size + 1}" }
                synchronized(capturedSubBodies) {
                    capturedSubBodies[key] = rawText
                }
                runOnUiThread { updateDetectedCountLabel() }
            }
        }

        @JavascriptInterface
        fun hasCustomSubtitle(): Boolean {
            return activeCues.isNotEmpty()
        }

        @JavascriptInterface
        fun onKoreanSearchQuery(koreanQuery: String) {
            val trimmed = koreanQuery.trim()
            if (trimmed.isEmpty()) return
            runOnUiThread {
                translateAnimeTitleAndSearch(trimmed)
            }
        }
    }

    // ==================== 애니시아(anissia.net) 연동 기능 ====================

    private fun startAnissiaSubtitleFlow() {
        cancelMenuAutoCloseTimer()
        val extractJs = """
            (function() {
                let animeTitle = "";
                let episodeNum = "";

                const bodyText = document.body ? document.body.innerText : "";
                const crumbMatch = bodyText.match(/Home\s*>\s*([^\n>]+)\s*>\s*Episode\s*(\d+(?:\.\d+)?)/i);
                if (crumbMatch) {
                    animeTitle = crumbMatch[1].trim();
                    episodeNum = crumbMatch[2].trim();
                }

                if (!animeTitle) {
                    const docTitle = document.title || "";
                    const epM = docTitle.match(/Episode\s*(\d+(?:\.\d+)?)/i);
                    if (epM) episodeNum = epM[1];
                    animeTitle = docTitle.replace(/Watch\s+/i, "").replace(/Episode\s*\d+.*$/i, "").replace(/Re:?Anime.*$/i, "").replace(/[-|–]/g, " ").trim();
                }

                return JSON.stringify({ title: animeTitle, episode: episodeNum });
            })();
        """.trimIndent()

        webView.evaluateJavascript(extractJs) { resultJsonStr ->
            var detectedTitle = ""
            var detectedEp = ""
            try {
                if (!resultJsonStr.isNullOrBlank() && resultJsonStr != "null") {
                    val unquoted = JSONTokener(resultJsonStr).nextValue().toString()
                    val obj = JSONObject(unquoted)
                    detectedTitle = obj.optString("title", "").trim()
                    detectedEp = obj.optString("episode", "").trim()
                }
            } catch (_: Exception) {}

            if (detectedTitle.isNotBlank()) {
                searchAnissiaByOriginalOrEnglishTitle(detectedTitle, detectedEp)
            } else {
                promptManualAnissiaSearch("", detectedEp)
            }
        }
    }

    private fun resolveOriginalAndEnglishCandidates(rawTitle: String): List<String> {
        val candidates = linkedSetOf<String>()
        val cleaned = rawTitle.trim()
        if (cleaned.isNotBlank()) {
            candidates.add(cleaned)
        }

        try {
            val gql = """
                query (${'$'}search: String) {
                  Page(perPage: 5) {
                    media(search: ${'$'}search, type: ANIME) {
                      title { native romaji english }
                    }
                  }
                }
            """.trimIndent()
            val payload = JSONObject().apply {
                put("query", gql)
                put("variables", JSONObject().put("search", cleaned))
            }
            val req = Request.Builder()
                .url("https://graphql.anilist.co")
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    val mediaArr = JSONObject(body)
                        .optJSONObject("data")
                        ?.optJSONObject("Page")
                        ?.optJSONArray("media")

                    if (mediaArr != null) {
                        for (i in 0 until mediaArr.length()) {
                            val titleObj = mediaArr.getJSONObject(i).optJSONObject("title") ?: continue
                            val nativeTitle = titleObj.optString("native", "").trim()
                            val romajiTitle = titleObj.optString("romaji", "").trim()
                            val englishTitle = titleObj.optString("english", "").trim()

                            if (nativeTitle.isNotBlank() && nativeTitle != "null") candidates.add(nativeTitle)
                            if (romajiTitle.isNotBlank() && romajiTitle != "null") candidates.add(romajiTitle)
                            if (englishTitle.isNotBlank() && englishTitle != "null") candidates.add(englishTitle)
                        }
                    }
                }
            }
        } catch (_: Exception) {}

        val expanded = linkedSetOf<String>()
        for (item in candidates) {
            expanded.add(item)
            val shortWords = item.split(Regex("""\s+""")).filter { it.isNotBlank() }.take(2).joinToString(" ")
            if (shortWords.length >= 2 && shortWords != item) {
                expanded.add(shortWords)
            }
        }
        return expanded.toList()
    }

    private fun queryAnissiaAnimeList(keyword: String): List<AnissiaAnimeItem> {
        val results = mutableListOf<AnissiaAnimeItem>()
        try {
            val encoded = URLEncoder.encode(keyword, "UTF-8")
            val url = "https://api.anissia.net/anime/list/0?q=$encoded"
            val req = Request.Builder()
                .url(url)
                .addHeader("Accept", "application/json")
                .addHeader("User-Agent", "Mozilla/5.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    val root = JSONObject(body)
                    val contentArr = root.optJSONObject("data")?.optJSONArray("content")
                        ?: root.optJSONArray("content")
                    if (contentArr != null) {
                        for (i in 0 until contentArr.length()) {
                            val obj = contentArr.getJSONObject(i)
                            results.add(
                                AnissiaAnimeItem(
                                    animeNo = obj.optInt("animeNo", 0),
                                    subject = obj.optString("subject", ""),
                                    originalSubject = obj.optString("originalSubject", ""),
                                    captionCount = obj.optInt("captionCount", 0)
                                )
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return results
    }

    private fun queryAnissiaCaptions(animeNo: Int): List<AnissiaCaptionItem> {
        val list = mutableListOf<AnissiaCaptionItem>()
        try {
            val url = "https://api.anissia.net/anime/caption/animeNo/$animeNo"
            val req = Request.Builder()
                .url(url)
                .addHeader("Accept", "application/json")
                .addHeader("User-Agent", "Mozilla/5.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    val root = JSONObject(body)
                    val arr = root.optJSONArray("data") ?: JSONArray()
                    for (i in 0 until arr.length()) {
                        val obj = arr.getJSONObject(i)
                        val site = obj.optString("website", "").trim()
                        if (site.isNotBlank()) {
                            list.add(
                                AnissiaCaptionItem(
                                    episode = obj.optString("episode", ""),
                                    name = obj.optString("name", "제작자"),
                                    website = site,
                                    updDt = obj.optString("updDt", "")
                                )
                            )
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return list
    }

    private fun searchAnissiaByOriginalOrEnglishTitle(detectedTitle: String, episodeNum: String) {
        setStatus("애니시아 자동 조회 중: '$detectedTitle'...")
        Toast.makeText(this, "'$detectedTitle' 후보 자동 조회 중...", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            val candidates = resolveOriginalAndEnglishCandidates(detectedTitle)
            var foundAnimes = emptyList<AnissiaAnimeItem>()
            var matchedKeyword = detectedTitle

            for (kw in candidates) {
                val res = queryAnissiaAnimeList(kw)
                if (res.isNotEmpty()) {
                    foundAnimes = res
                    matchedKeyword = kw
                    break
                }
            }

            withContext(Dispatchers.Main) {
                if (foundAnimes.isEmpty()) {
                    setStatus("자동 조회 결과 없음 — 직접 검색창 열기")
                    promptManualAnissiaSearch(detectedTitle, episodeNum)
                } else if (foundAnimes.size == 1) {
                    loadAndShowAnissiaCaptions(foundAnimes[0], episodeNum)
                } else {
                    val titles = foundAnimes.map {
                        val orig = if (it.originalSubject.isNotBlank()) " / ${it.originalSubject}" else ""
                        "${it.subject}$orig (자막 ${it.captionCount}개)"
                    }.toMutableList()
                    titles.add("🔍 다른 제목으로 직접 검색...")

                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("애니시아 후보 선택 ($matchedKeyword)")
                        .setItems(titles.toTypedArray()) { _, idx ->
                            if (idx < foundAnimes.size) {
                                loadAndShowAnissiaCaptions(foundAnimes[idx], episodeNum)
                            } else {
                                promptManualAnissiaSearch(detectedTitle, episodeNum)
                            }
                        }
                        .setNegativeButton("취소") { _, _ -> resetMenuAutoCloseTimer() }
                        .setOnCancelListener { resetMenuAutoCloseTimer() }
                        .show()
                }
            }
        }
    }

    private fun promptManualAnissiaSearch(detectedTitle: String, episodeNum: String) {
        val epHint = if (episodeNum.isNotBlank()) " (현재 ${episodeNum}화)" else ""
        val input = EditText(this).apply {
            hint = "작품 제목 입력 (한글 / 영문 / 일문 원제)"
            setText(detectedTitle)
            setSelection(text.length)
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("애니시아 자막 검색$epHint")
            .setMessage("자동 조회할 제목을 확인하거나 수정해 검색하세요.")
            .setView(input)
            .setPositiveButton("검색") { _, _ ->
                val q = input.text.toString().trim()
                if (q.isNotEmpty()) {
                    searchAnissiaByOriginalOrEnglishTitle(q, episodeNum)
                } else {
                    resetMenuAutoCloseTimer()
                }
            }
            .setNegativeButton("취소") { _, _ -> resetMenuAutoCloseTimer() }
            .setOnCancelListener { resetMenuAutoCloseTimer() }
            .show()
    }

    private fun loadAndShowAnissiaCaptions(anime: AnissiaAnimeItem, targetEpisode: String) {
        setStatus("애니시아 자막 제작자 목록 불러오는 중...")
        scope.launch(Dispatchers.IO) {
            val captions = queryAnissiaCaptions(anime.animeNo)
            withContext(Dispatchers.Main) {
                if (captions.isEmpty()) {
                    setStatus("등록된 애니시아 자막이 없습니다.")
                    resetMenuAutoCloseTimer()
                    Toast.makeText(this@MainActivity, "등록된 자막 제작자가 없습니다.", Toast.LENGTH_SHORT).show()
                    return@withContext
                }

                val sorted = if (targetEpisode.isNotBlank()) {
                    captions.sortedByDescending {
                        val epClean = it.episode.replace(Regex("[^0-9.]"), "")
                        epClean == targetEpisode || epClean.toDoubleOrNull() == targetEpisode.toDoubleOrNull()
                    }
                } else {
                    captions
                }

                val epLabel = if (targetEpisode.isNotBlank()) " (${targetEpisode}화)" else ""
                val items = sorted.map {
                    val epStr = if (it.episode.isNotBlank()) "[${it.episode}화] " else ""
                    "$epStr${it.name} — ${it.website.substringAfter("://").take(32)}"
                }.toTypedArray()

                AlertDialog.Builder(this@MainActivity)
                    .setTitle("${anime.subject}$epLabel 자막 선택")
                    .setItems(items) { _, idx ->
                        openAnissiaCaptionDownloader(sorted[idx])
                    }
                    .setNeutralButton("다른 제목 검색") { _, _ ->
                        promptManualAnissiaSearch(anime.originalSubject.ifBlank { anime.subject }, targetEpisode)
                    }
                    .setNegativeButton("닫기") { _, _ -> resetMenuAutoCloseTimer() }
                    .setOnCancelListener { resetMenuAutoCloseTimer() }
                    .show()
            }
        }
    }

    private fun convertToDirectDownloadIfPossible(url: String): String {
        val gdriveRegex = Regex("""drive\.google\.com/file/d/([a-zA-Z0-9_-]+)""")
        val m1 = gdriveRegex.find(url)
        if (m1 != null) {
            return "https://drive.google.com/uc?export=download&id=${m1.groupValues[1]}"
        }
        val gdriveOpenRegex = Regex("""drive\.google\.com/open\?id=([a-zA-Z0-9_-]+)""")
        val m2 = gdriveOpenRegex.find(url)
        if (m2 != null) {
            return "https://drive.google.com/uc?export=download&id=${m2.groupValues[1]}"
        }
        return url
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun openAnissiaCaptionDownloader(caption: AnissiaCaptionItem) {
        val rawUrl = if (caption.website.startsWith("http")) caption.website else "https://${caption.website}"
        val directUrl = convertToDirectDownloadIfPossible(rawUrl)
        val lower = directUrl.lowercase().substringBefore('?')

        if (lower.endsWith(".smi") || lower.endsWith(".ass") || lower.endsWith(".srt") || lower.endsWith(".zip") || directUrl.contains("drive.google.com/uc?export=download")) {
            setStatus("애니시아 자막 다운로드 중 (${caption.name})...")
            scope.launch(Dispatchers.IO) {
                try {
                    val req = Request.Builder()
                        .url(directUrl)
                        .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36")
                        .build()
                    val resultBytes = httpClient.newCall(req).execute().use { resp ->
                        val cType = resp.header("Content-Type") ?: ""
                        if (resp.isSuccessful && !cType.contains("text/html", ignoreCase = true)) {
                            resp.body?.bytes()
                        } else {
                            null
                        }
                    }

                    withContext(Dispatchers.Main) {
                        if (resultBytes != null && resultBytes.isNotEmpty()) {
                            if (applySubtitleBytes(resultBytes, "애니시아")) {
                                return@withContext
                            }
                        }
                        showInAppCreatorWebView(rawUrl, caption.name)
                    }
                } catch (_: Exception) {
                    withContext(Dispatchers.Main) {
                        showInAppCreatorWebView(rawUrl, caption.name)
                    }
                }
            }
        } else {
            showInAppCreatorWebView(rawUrl, caption.name)
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showInAppCreatorWebView(siteUrl: String, creatorName: String) {
        var dialogRef: AlertDialog? = null

        val subWebView = WebView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                (resources.displayMetrics.heightPixels * 0.65).toInt()
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                useWideViewPort = true
                loadWithOverviewMode = true
                mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            }

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    val u = request?.url?.toString() ?: return false
                    val clean = u.lowercase().substringBefore('?')
                    if (clean.endsWith(".smi") || clean.endsWith(".ass") || clean.endsWith(".srt") || clean.endsWith(".zip")) {
                        fetchAndApplyFromCreator(u, creatorName) {
                            dialogRef?.dismiss()
                        }
                        return true
                    }
                    return false
                }
            }

            setDownloadListener { downloadUrl, userAgent, _, _, _ ->
                fetchAndApplyFromCreator(downloadUrl, creatorName, userAgent) {
                    dialogRef?.dismiss()
                }
            }

            loadUrl(siteUrl)
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val guide = TextView(this@MainActivity).apply {
                text = "다운로드 링크(.smi / .ass / .srt / .zip)를 터치하면 압축 해제 후 자동으로 영상에 적용됩니다."
                setTextColor(Color.parseColor("#FFD54F"))
                setBackgroundColor(Color.parseColor("#222222"))
                setPadding(32, 20, 32, 20)
                textSize = 12f
            }
            addView(guide)
            addView(subWebView)
        }

        dialogRef = AlertDialog.Builder(this)
            .setTitle("자막 제작자: $creatorName")
            .setView(container)
            .setNegativeButton("닫기") { d, _ ->
                subWebView.destroy()
                d.dismiss()
                resetMenuAutoCloseTimer()
            }
            .setOnDismissListener {
                subWebView.destroy()
                resetMenuAutoCloseTimer()
            }
            .create()

        dialogRef.show()
    }

    private fun fetchAndApplyFromCreator(
        downloadUrl: String,
        creatorName: String,
        userAgent: String = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/131.0.0.0 Mobile Safari/537.36",
        onSuccess: () -> Unit
    ) {
        setStatus("자막 파일 다운로드 및 자동 적용 중...")
        Toast.makeText(this, "자막 파일 감지됨! 자동 적용 중...", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            try {
                val cookies = CookieManager.getInstance().getCookie(downloadUrl) ?: ""
                val reqBuilder = Request.Builder()
                    .url(downloadUrl)
                    .addHeader("User-Agent", userAgent)
                if (cookies.isNotBlank()) {
                    reqBuilder.addHeader("Cookie", cookies)
                }

                val bytes = httpClient.newCall(reqBuilder.build()).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("HTTP ${resp.code}")
                    resp.body?.bytes() ?: throw Exception("빈 파일")
                }

                withContext(Dispatchers.Main) {
                    if (applySubtitleBytes(bytes, "애니시아")) {
                        onSuccess()
                    } else {
                        Toast.makeText(this@MainActivity, "자막 대사를 찾지 못했습니다. 파일을 확인해 주세요.", Toast.LENGTH_LONG).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "자막 받기 오류: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    // ==================== .SMI -> .ASS 변환 파서 ====================

    private fun convertSmiToAss(smiContent: String): String {
        val sb = StringBuilder("[Events]\nFormat: Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text\n")
        val normalized = smiContent.removePrefix("\uFEFF").replace("\r\n", "\n").replace("\r", "\n")

        val syncRegex = Regex("""<SYNC\s+Start\s*=\s*(\d+)[^>]*>""", RegexOption.IGNORE_CASE)
        val matches = syncRegex.findAll(normalized).toList()

        data class SmiEntry(val startMs: Long, val text: String)
        val entries = mutableListOf<SmiEntry>()

        for (i in matches.indices) {
            val startMs = matches[i].groupValues[1].toLongOrNull() ?: continue
            val contentStart = matches[i].range.last + 1
            val contentEnd = if (i + 1 < matches.size) matches[i + 1].range.first else normalized.length
            var rawChunk = normalized.substring(contentStart, contentEnd)

            rawChunk = rawChunk.replace(Regex("""<!--[\s\S]*?-->"""), "")
            rawChunk = rawChunk.replace(Regex("""</?(BODY|SAMI|HEAD|TITLE|STYLE|FONT|P|B|I|U|SPAN|DIV)[^>]*>""", RegexOption.IGNORE_CASE), "")
            rawChunk = rawChunk.replace(Regex("""<BR\s*/?>""", RegexOption.IGNORE_CASE), "\n")

            val decodedHtml = Html.fromHtml(rawChunk, Html.FROM_HTML_MODE_LEGACY).toString()
            val cleanText = decodedHtml
                .replace('\u00A0', ' ')
                .lines()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .joinToString("\\N")

            entries.add(SmiEntry(startMs, cleanText))
        }

        for (i in entries.indices) {
            val cur = entries[i]
            if (cur.text.isBlank()) continue
            val nextStartMs = if (i + 1 < entries.size) entries[i + 1].startMs else (cur.startMs + 4000L)
            val endMs = if (nextStartMs > cur.startMs) nextStartMs else (cur.startMs + 3000L)

            val startStr = msToAssTime(cur.startMs)
            val endStr = msToAssTime(endMs)
            sb.appendLine("Dialogue: 0,$startStr,$endStr,Default,,0,0,0,,${cur.text}")
        }

        return sb.toString()
    }

    private fun msToAssTime(ms: Long): String {
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        val cs = (ms % 1000) / 10
        return String.format(Locale.US, "%d:%02d:%02d.%02d", h, m, s, cs)
    }

    // ==================== 기존 검색 / 자막 / AI 번역 로직 ====================

    private fun resolveTitleViaFreeSources(koreanQuery: String): String {
        try {
            val gql = """
                query (${'$'}search: String) {
                  Media(search: ${'$'}search, type: ANIME, sort: POPULARITY_DESC) {
                    title { english romaji }
                  }
                }
            """.trimIndent()
            val payload = JSONObject().apply {
                put("query", gql)
                put("variables", JSONObject().put("search", koreanQuery))
            }
            val req = Request.Builder()
                .url("https://graphql.anilist.co")
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "application/json")
                .post(payload.toString().toRequestBody("application/json".toMediaType()))
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    val media = JSONObject(body).optJSONObject("data")?.optJSONObject("Media")
                    val titleObj = media?.optJSONObject("title")
                    val eng = titleObj?.optString("english", "")?.takeIf { it.isNotBlank() && it != "null" }
                    val rom = titleObj?.optString("romaji", "")?.takeIf { it.isNotBlank() && it != "null" }
                    if (!eng.isNullOrBlank()) return eng
                    if (!rom.isNullOrBlank()) return rom
                }
            }
        } catch (_: Exception) {}

        try {
            val encoded = URLEncoder.encode(koreanQuery, "UTF-8")
            val url = "https://translate.googleapis.com/translate_a/single?client=gtx&sl=ko&tl=en&dt=t&q=$encoded"
            val req = Request.Builder()
                .url(url)
                .addHeader("User-Agent", "Mozilla/5.0")
                .build()
            httpClient.newCall(req).execute().use { resp ->
                if (resp.isSuccessful) {
                    val body = resp.body?.string() ?: ""
                    val rootArr = JSONArray(body)
                    val sentences = rootArr.getJSONArray(0)
                    val sb = StringBuilder()
                    for (i in 0 until sentences.length()) {
                        sb.append(sentences.getJSONArray(i).getString(0))
                    }
                    val translated = sb.toString().trim()
                    if (translated.isNotBlank()) return translated
                }
            }
        } catch (_: Exception) {}

        return ""
    }

    private fun translateAnimeTitleAndSearch(koreanQuery: String) {
        val cached = searchTitleCache[koreanQuery]
        if (!cached.isNullOrBlank()) {
            applyTranslatedSearchToWeb(cached)
            return
        }

        if (isSearchingTitle) return
        isSearchingTitle = true
        Toast.makeText(this, "'$koreanQuery' 영문 제목 변환 검색 중...", Toast.LENGTH_SHORT).show()

        scope.launch(Dispatchers.IO) {
            try {
                var translatedTitle = resolveTitleViaFreeSources(koreanQuery)

                if (translatedTitle.isBlank()) {
                    val apiKey = getSavedApiKey()
                    if (apiKey.isNotBlank()) {
                        val prompt = """
                            Convert this Korean anime title into its exact official English or Romaji title.
                            Output ONLY the single title string, nothing else.
                            Korean query: $koreanQuery
                        """.trimIndent()

                        val requestJson = JSONObject().apply {
                            put("contents", JSONArray().apply {
                                put(JSONObject().apply {
                                    put("role", "user")
                                    put("parts", JSONArray().apply {
                                        put(JSONObject().put("text", prompt))
                                    })
                                })
                            })
                            put("generationConfig", JSONObject().apply {
                                put("temperature", 0.1)
                            })
                        }

                        for (modelName in SEARCH_FALLBACK_MODELS) {
                            val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent"
                            val req = Request.Builder()
                                .url(endpoint)
                                .addHeader("x-goog-api-key", apiKey)
                                .addHeader("Content-Type", "application/json")
                                .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
                                .build()

                            val result = httpClient.newCall(req).execute().use { resp ->
                                val body = resp.body?.string() ?: ""
                                Pair(resp.isSuccessful, body)
                            }

                            if (result.first) {
                                translatedTitle = JSONObject(result.second)
                                    .getJSONArray("candidates")
                                    .getJSONObject(0)
                                    .getJSONObject("content")
                                    .getJSONArray("parts")
                                    .getJSONObject(0)
                                    .getString("text")
                                    .trim()
                                    .removeSurrounding("\"")
                                    .lineSequence()
                                    .firstOrNull()
                                    ?.trim() ?: ""
                                if (translatedTitle.isNotEmpty()) break
                            }
                        }
                    }
                }

                if (translatedTitle.isNotEmpty()) {
                    searchTitleCache[koreanQuery] = translatedTitle
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "검색 실행: $translatedTitle", Toast.LENGTH_SHORT).show()
                        applyTranslatedSearchToWeb(translatedTitle)
                    }
                } else {
                    withContext(Dispatchers.Main) {
                        Toast.makeText(this@MainActivity, "제목을 찾지 못했습니다. 영문 제목으로 입력해 주세요.", Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(this@MainActivity, "검색 오류: ${e.message}", Toast.LENGTH_SHORT).show()
                }
            } finally {
                isSearchingTitle = false
            }
        }
    }

    private fun applyTranslatedSearchToWeb(englishTitle: String) {
        val escaped = JSONObject.quote(englishTitle)
        val js = """
            (function() {
                const title = $escaped;
                const inputs = Array.from(document.querySelectorAll('input[type="search"], input[type="text"], input[placeholder*="Type to search" i], input[placeholder*="Search" i]'));
                let targetInput = inputs.find(el => el.offsetParent !== null && (el.value && /[가-힣]/.test(el.value)))
                               || inputs.find(el => el.offsetParent !== null);
                if (targetInput) {
                    targetInput.focus();
                    const nativeSetter = Object.getOwnPropertyDescriptor(window.HTMLInputElement.prototype, 'value').set;
                    if (nativeSetter) {
                        nativeSetter.call(targetInput, title);
                    } else {
                        targetInput.value = title;
                    }
                    targetInput.dispatchEvent(new Event('input', { bubbles: true }));
                    targetInput.dispatchEvent(new Event('change', { bubbles: true }));

                    setTimeout(function() {
                        const clickables = Array.from(document.querySelectorAll('button, a, div[role="button"], span'));
                        const actionBtn = clickables.find(el => {
                            const txt = (el.textContent || '').trim();
                            return (txt === 'Apply' || txt.startsWith('Filter')) && el.offsetParent !== null;
                        });
                        if (actionBtn) {
                            actionBtn.click();
                            const innerBtn = actionBtn.querySelector('button') || actionBtn.parentElement?.querySelector('button');
                            if (innerBtn) innerBtn.click();
                        }

                        targetInput.dispatchEvent(new KeyboardEvent('keydown', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                        targetInput.dispatchEvent(new KeyboardEvent('keyup', { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true }));
                    }, 150);
                } else {
                    window.location.href = 'https://reanime.cz/search?keyword=' + encodeURIComponent(title);
                }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    private fun isLikelySubtitleUrl(url: String): Boolean {
        val lower = url.lowercase().substringBefore('?')
        if (lower.endsWith(".ttf") || lower.endsWith(".otf") || lower.endsWith(".woff") || lower.endsWith(".woff2") ||
            lower.endsWith(".ts") || lower.endsWith(".m4s") || lower.endsWith(".mp4") ||
            lower.endsWith(".jpg") || lower.endsWith(".png") || lower.endsWith(".css") || lower.endsWith(".js")
        ) {
            return false
        }
        return lower.endsWith(".vtt") || lower.endsWith(".srt") || lower.endsWith(".ass") || lower.endsWith(".smi")
    }

    private fun updateTranslateProgress(percent: Int, visible: Boolean = true) {
        runOnUiThread {
            if (!visible) {
                layoutTranslateProgress.visibility = View.GONE
                pbTranslateProgress.progress = 0
                tvTranslatePercent.text = "0%"
            } else {
                val clamped = percent.coerceIn(0, 100)
                layoutTranslateProgress.visibility = View.VISIBLE
                pbTranslateProgress.progress = clamped
                tvTranslatePercent.text = "$clamped%"
            }
        }
    }

    private fun setRetryTranslateVisible(visible: Boolean) {
        runOnUiThread {
            if (::btnRetryTranslate.isInitialized) {
                btnRetryTranslate.visibility = if (visible) View.VISIBLE else View.GONE
            }
        }
    }

    private fun turnOffCurrentSubtitleOnly(reason: String) {
        activeCues = emptyList()
        rawAssContent = ""
        latestVideoTimeSec = -1.0
        isPlayerControlsVisible = false
        runOnUiThread {
            tvNativeSubtitle.text = ""
            tvNativeSubtitle.visibility = View.GONE
            tvLoadedSubInfo.text = "자막 꺼짐 ('최근'에서 다시 적용 가능)"
            updateTranslateProgress(0, visible = false)
            setRetryTranslateVisible(false)
            tvStatusBanner.text = reason
        }
    }

    private fun handlePageChangedPreserveSubtitle(newUrl: String) {
        latestVideoTimeSec = -1.0
        isPlayerControlsVisible = false
        synchronized(detectedSubtitleUrls) { detectedSubtitleUrls.clear() }
        synchronized(capturedSubBodies) { capturedSubBodies.clear() }

        val pageKey = normalizePageKey(newUrl)
        val matchedSaved = loadSavedSubtitleEntries().lastOrNull { it.pageUrl == pageKey }
        if (matchedSaved != null) {
            applySavedSubtitleEntry(matchedSaved, bindToCurrentPage = false)
            return
        }

        runOnUiThread {
            updateTranslateProgress(0, visible = false)
            updateDetectedCountLabel()
            if (activeCues.isNotEmpty()) {
                tvStatusBanner.text = "페이지 이동 — 기존 자막·싱크 유지됨"
            } else {
                tvStatusBanner.text = "준비 완료"
            }
        }
    }

    private fun updateDetectedCountLabel() {
        val total = synchronized(capturedSubBodies) { capturedSubBodies.size } +
                synchronized(detectedSubtitleUrls) { detectedSubtitleUrls.size }
        if (total > 0) {
            tvDetectedSubCount.text = "감지된 자막 ${total}개 준비됨"
            tvDetectedSubCount.setTextColor(Color.parseColor("#88FF88"))
        } else {
            tvDetectedSubCount.text = "Reanime 자막 자동 감지 대기중"
            tvDetectedSubCount.setTextColor(Color.parseColor("#999999"))
        }
    }

    private fun setStatus(msg: String) {
        runOnUiThread {
            tvStatusBanner.text = msg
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
        tvStatusBanner = findViewById(R.id.tvStatusBanner)
        tvLoadedSubInfo = findViewById(R.id.tvLoadedSubInfo)
        tvDetectedSubCount = findViewById(R.id.tvDetectedSubCount)
        tvSyncOffset = findViewById(R.id.tvSyncOffset)
        tvSubStyleInfo = findViewById(R.id.tvSubStyleInfo)
        tvAutoCloseSec = findViewById(R.id.tvAutoCloseSec)
        sbAutoCloseSec = findViewById(R.id.sbAutoCloseSec)
        tvAppVersionInfo = findViewById(R.id.tvAppVersionInfo)
        layoutTranslateProgress = findViewById(R.id.layoutTranslateProgress)
        pbTranslateProgress = findViewById(R.id.pbTranslateProgress)
        tvTranslatePercent = findViewById(R.id.tvTranslatePercent)
        menuContainer = findViewById(R.id.menuContainer)
        controlOverlay = findViewById(R.id.controlOverlay)
        btnToggleMenu = findViewById(R.id.btnToggleMenu)
        btnRecentSubs = findViewById(R.id.btnRecentSubs)
        btnRetryTranslate = findViewById(R.id.btnRetryTranslate)

        pageSubtitles = findViewById(R.id.pageSubtitles)
        pageSyncAndStyle = findViewById(R.id.pageSyncAndStyle)
        pageApiSettings = findViewById(R.id.pageApiSettings)
        pageExtraSettings = findViewById(R.id.pageExtraSettings)
        btnTabSub = findViewById(R.id.btnTabSub)
        btnTabSync = findViewById(R.id.btnTabSync)
        btnTabApi = findViewById(R.id.btnTabApi)
        btnTabExtra = findViewById(R.id.btnTabExtra)

        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        subtitleFontSizeSp = prefs.getFloat(KEY_SUB_FONT_SP, defaultFontSizeSp()).coerceIn(12f, 44f)
        subtitlePosOffsetDp = prefs.getFloat(KEY_SUB_POS_DP, defaultPosOffsetDp()).coerceIn(-80f, 220f)
        menuAutoCloseSec = prefs.getInt(KEY_AUTO_CLOSE_SEC, 5).let {
            if (it == 0) 0 else it.coerceIn(3, 10)
        }
        sbAutoCloseSec?.progress = menuAutoCloseSec
        updateAutoCloseLabel()
        tvAppVersionInfo?.text = "현재 버전: ${getCurrentVersionNameSafe()}"

        updateSubStyleLabel()
        updateToggleButtonSizeForMode(false)
        switchMenuPage(0)

        tvNativeSubtitle.setShadowLayer(6f, 2f, 2f, Color.BLACK)

        restoreLastSavedSubtitleOnLaunch()

        webView.addJavascriptInterface(NativeBridge(), "AndroidBridge")
        registerUniversalIframeScript()

        webView.setOnScrollChangeListener { _, _, _, _, _ ->
            if (customView == null && activeCues.isNotEmpty()) {
                updateSubtitlePositionInstant(false)
            }
        }

        sbAutoCloseSec?.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                val adjusted = if (progress in 1..2) 3 else progress.coerceIn(0, 10)
                if (adjusted != progress && fromUser) {
                    seekBar?.progress = adjusted
                }
                menuAutoCloseSec = adjusted
                updateAutoCloseLabel()
                if (fromUser) {
                    prefs.edit().putInt(KEY_AUTO_CLOSE_SEC, menuAutoCloseSec).apply()
                    resetMenuAutoCloseTimer()
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {
                cancelMenuAutoCloseTimer()
            }

            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                resetMenuAutoCloseTimer()
            }
        })

        findViewById<Button>(R.id.btnCheckUpdate)?.setOnClickListener {
            cancelMenuAutoCloseTimer()
            checkForAppUpdate(manualCheck = true)
        }

        btnTabSub.setOnClickListener { switchMenuPage(0) }
        btnTabSync.setOnClickListener { switchMenuPage(1) }
        btnTabApi.setOnClickListener { switchMenuPage(2) }
        btnTabExtra?.setOnClickListener { switchMenuPage(3) }

        btnToggleMenu.setOnClickListener {
            if (menuContainer.visibility == View.VISIBLE) {
                closeMenu()
            } else {
                openMenu()
            }
        }

        findViewById<TextView>(R.id.btnClosePanel)?.setOnClickListener {
            closeMenu()
        }

        findViewById<Button>(R.id.btnClearSub)?.setOnClickListener {
            turnOffCurrentSubtitleOnly("자막을 껐습니다.")
            Toast.makeText(this, "자막을 껐습니다.", Toast.LENGTH_SHORT).show()
            resetMenuAutoCloseTimer()
        }

        btnRecentSubs.setOnClickListener {
            showRecentSubtitlesDialog()
        }

        findViewById<Button>(R.id.btnAnissiaSub)?.setOnClickListener {
            startAnissiaSubtitleFlow()
        }

        findViewById<Button>(R.id.btnApiKey)?.setOnClickListener {
            showApiKeyDialog()
        }

        findViewById<Button>(R.id.btnReloadPage)?.setOnClickListener {
            resetMenuAutoCloseTimer()
            setStatus("페이지 새로고침 중...")
            webView.reload()
        }

        findViewById<Button>(R.id.btnLoadAss)?.setOnClickListener {
            cancelMenuAutoCloseTimer()
            openAssLauncher.launch(arrayOf("*/*"))
        }

        btnRetryTranslate.setOnClickListener {
            resetMenuAutoCloseTimer()
            if (isTranslating) {
                Toast.makeText(this, "이미 번역이 진행 중입니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (rawAssContent.isNotEmpty()) {
                translateAssWithGemini(rawAssContent)
            } else {
                detectAllSubtitlesAndPrompt()
            }
        }

        findViewById<Button>(R.id.btnAiTranslate)?.setOnClickListener {
            resetMenuAutoCloseTimer()
            if (isTranslating) {
                Toast.makeText(this, "이미 번역이 진행 중입니다.", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (getSavedApiKey().isBlank()) {
                Toast.makeText(this, "먼저 API 키 탭에서 Gemini API 키를 입력해 주세요.", Toast.LENGTH_SHORT).show()
                switchMenuPage(2)
                showApiKeyDialog()
                return@setOnClickListener
            }

            if (rawAssContent.isNotEmpty()) {
                translateAssWithGemini(rawAssContent)
            } else {
                detectAllSubtitlesAndPrompt()
            }
        }

        findViewById<Button>(R.id.btnSyncMinus01)?.setOnClickListener { adjustSync(-0.1); resetMenuAutoCloseTimer() }
        findViewById<Button>(R.id.btnSyncPlus01)?.setOnClickListener { adjustSync(0.1); resetMenuAutoCloseTimer() }
        findViewById<Button>(R.id.btnSyncMinus1)?.setOnClickListener { adjustSync(-1.0); resetMenuAutoCloseTimer() }
        findViewById<Button>(R.id.btnSyncPlus1)?.setOnClickListener { adjustSync(1.0); resetMenuAutoCloseTimer() }
        tvSyncOffset.setOnClickListener {
            syncOffsetSec = 0.0
            updateSyncLabel()
            updateSavedSyncForActiveSubtitle(0.0)
            setStatus("자막 싱크가 0.0초로 초기화되었습니다.")
            resetMenuAutoCloseTimer()
        }

        findViewById<Button>(R.id.btnFontMinus)?.setOnClickListener {
            subtitleFontSizeSp = (subtitleFontSizeSp - 2f).coerceAtLeast(12f)
            saveSubStylePrefs()
            updateSubStyleLabel()
            updateSubtitlePositionInstant(customView != null)
            resetMenuAutoCloseTimer()
        }
        findViewById<Button>(R.id.btnFontPlus)?.setOnClickListener {
            subtitleFontSizeSp = (subtitleFontSizeSp + 2f).coerceAtMost(44f)
            saveSubStylePrefs()
            updateSubStyleLabel()
            updateSubtitlePositionInstant(customView != null)
            resetMenuAutoCloseTimer()
        }
        findViewById<Button>(R.id.btnPosUp)?.setOnClickListener {
            subtitlePosOffsetDp = (subtitlePosOffsetDp + 10f).coerceAtMost(220f)
            saveSubStylePrefs()
            updateSubStyleLabel()
            updateSubtitlePositionInstant(customView != null)
            resetMenuAutoCloseTimer()
        }
        findViewById<Button>(R.id.btnPosDown)?.setOnClickListener {
            subtitlePosOffsetDp = (subtitlePosOffsetDp - 10f).coerceAtLeast(-80f)
            saveSubStylePrefs()
            updateSubStyleLabel()
            updateSubtitlePositionInstant(customView != null)
            resetMenuAutoCloseTimer()
        }
        tvSubStyleInfo.setOnClickListener {
            subtitleFontSizeSp = defaultFontSizeSp()
            subtitlePosOffsetDp = defaultPosOffsetDp()
            saveSubStylePrefs()
            updateSubStyleLabel()
            updateSubtitlePositionInstant(customView != null)
            setStatus("자막 크기 및 위치가 기본값으로 초기화되었습니다.")
            resetMenuAutoCloseTimer()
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

                if (isLikelySubtitleUrl(url)) {
                    synchronized(detectedSubtitleUrls) {
                        detectedSubtitleUrls.add(url)
                    }
                    runOnUiThread { updateDetectedCountLabel() }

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

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (!url.isNullOrBlank() && url != lastPageUrl) {
                    lastPageUrl = url
                    handlePageChangedPreserveSubtitle(url)
                }
            }

            override fun doUpdateVisitedHistory(view: WebView?, url: String?, isReload: Boolean) {
                super.doUpdateVisitedHistory(view, url, isReload)
                if (!url.isNullOrBlank() && url != lastPageUrl) {
                    lastPageUrl = url
                    handlePageChangedPreserveSubtitle(url)
                }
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

                updateToggleButtonSizeForMode(true)
                updateSubtitlePositionInstant(true)
                tvNativeSubtitle.bringToFront()
                controlOverlay.bringToFront()
                menuContainer.bringToFront()

                requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                hideSystemUI()
            }

            override fun onHideCustomView() {
                if (customView == null) return

                fullscreenContainer.removeView(customView)
                fullscreenContainer.visibility = View.GONE

                customView = null
                customViewCallback?.onCustomViewHidden()

                updateToggleButtonSizeForMode(false)
                updateSubtitlePositionInstant(false)
                tvNativeSubtitle.bringToFront()
                controlOverlay.bringToFront()
                menuContainer.bringToFront()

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
        checkForAppUpdate(manualCheck = false)
        webView.loadUrl("https://reanime.cz/")
    }

    private fun openMenu() {
        updateDetectedCountLabel()
        updateRecentButtonLabel()
        menuContainer.visibility = View.VISIBLE
        menuContainer.bringToFront()
        controlOverlay.visibility = View.GONE
        resetMenuAutoCloseTimer()
    }

    private fun closeMenu() {
        cancelMenuAutoCloseTimer()
        menuContainer.visibility = View.GONE
        controlOverlay.visibility = View.VISIBLE
        controlOverlay.bringToFront()
        btnToggleMenu.text = "+"
    }

    private fun adjustSync(deltaSec: Double) {
        val raw = syncOffsetSec + deltaSec
        syncOffsetSec = (raw * 10.0).roundToLong() / 10.0
        updateSyncLabel()
        updateSavedSyncForActiveSubtitle(syncOffsetSec)
    }

    private fun updateSyncLabel() {
        val sign = if (syncOffsetSec > 0) "+" else ""
        tvSyncOffset.text = String.format(Locale.US, "싱크: %s%.1fs (터치 시 초기화)", sign, syncOffsetSec)
    }

    private fun saveSubStylePrefs() {
        getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putFloat(KEY_SUB_FONT_SP, subtitleFontSizeSp)
            .putFloat(KEY_SUB_POS_DP, subtitlePosOffsetDp)
            .apply()
    }

    private fun updateSubStyleLabel() {
        val sign = if (subtitlePosOffsetDp >= 0) "+" else ""
        tvSubStyleInfo.text = String.format(
            Locale.US,
            "크기: %.0fsp | 위치: %s%.0fdp (초기화)",
            subtitleFontSizeSp,
            sign,
            subtitlePosOffsetDp
        )
    }

    private fun registerUniversalIframeScript() {
        val universalJs = """
            (function() {
                window.__reanimeHideSub = false;
                window.__reanimeAutoClickedOff = false;

                function isSubFileUrl(u) {
                    if (!u) return false;
                    const clean = String(u).toLowerCase().split('?')[0];
                    return clean.endsWith('.vtt') || clean.endsWith('.srt') || clean.endsWith('.ass') || clean.endsWith('.smi');
                }

                function sendCapturedSubtitle(label, text) {
                    if (!text || typeof text !== 'string') return;
                    if (text.indexOf('-->') === -1 && text.indexOf('Dialogue:') === -1) return;
                    if (window.AndroidBridge) {
                        window.AndroidBridge.onRawSubtitleCaptured(label, text);
                    } else if (window.top) {
                        window.top.postMessage({ __reanimeRawSub: { label: label, text: text } }, '*');
                    }
                }

                if (!window.__reanimeFetchHooked && window.fetch) {
                    window.__reanimeFetchHooked = true;
                    const origFetch = window.fetch;
                    window.fetch = function() {
                        const reqUrl = (typeof arguments[0] === 'string') ? arguments[0] : (arguments[0] && arguments[0].url ? arguments[0].url : '');
                        return origFetch.apply(this, arguments).then(function(resp) {
                            try {
                                if (isSubFileUrl(reqUrl)) {
                                    const fileName = reqUrl.split('/').pop().split('?')[0] || '자막 트랙';
                                    resp.clone().text().then(function(txt) {
                                        sendCapturedSubtitle(fileName, txt);
                                    }).catch(function(){});
                                }
                            } catch(e) {}
                            return resp;
                        });
                    };
                }

                if (!window.__reanimeXhrHooked && window.XMLHttpRequest) {
                    window.__reanimeXhrHooked = true;
                    const origOpen = XMLHttpRequest.prototype.open;
                    const origSend = XMLHttpRequest.prototype.send;
                    XMLHttpRequest.prototype.open = function(method, url) {
                        this.__reanimeUrl = String(url || '');
                        return origOpen.apply(this, arguments);
                    };
                    XMLHttpRequest.prototype.send = function() {
                        this.addEventListener('load', function() {
                            try {
                                if (typeof this.responseText === 'string' && isSubFileUrl(this.__reanimeUrl)) {
                                    const fileName = this.__reanimeUrl.split('/').pop().split('?')[0] || '자막 트랙';
                                    sendCapturedSubtitle(fileName, this.responseText);
                                }
                            } catch(e) {}
                        });
                        return origSend.apply(this, arguments);
                    };
                }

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

                let cachedPlayerEl = null;
                let lastReportedTop = -9999;
                let lastReportedBottom = -9999;
                let lastReportedVisible = false;

                function reportPlayerRectFast() {
                    if (window !== window.top || !window.AndroidBridge) return;
                    try {
                        if (!cachedPlayerEl || !document.contains(cachedPlayerEl)) {
                            cachedPlayerEl = null;
                            const iframes = document.querySelectorAll('iframe');
                            for (let i = 0; i < iframes.length; i++) {
                                const r = iframes[i].getBoundingClientRect();
                                if (r.width > 200 && r.height > 120) {
                                    cachedPlayerEl = iframes[i];
                                    break;
                                }
                            }
                            if (!cachedPlayerEl) {
                                const v = document.querySelector('video');
                                if (v) cachedPlayerEl = v;
                            }
                        }

                        if (cachedPlayerEl) {
                            const rect = cachedPlayerEl.getBoundingClientRect();
                            if (rect.width < 100 || rect.height < 80) {
                                cachedPlayerEl = null;
                                if (lastReportedVisible) {
                                    lastReportedVisible = false;
                                    window.AndroidBridge.onPlayerRect(false, -1, -1);
                                }
                                return;
                            }
                            const isVisible = rect.bottom > 45 && rect.top < window.innerHeight;
                            if (isVisible !== lastReportedVisible || Math.abs(rect.bottom - lastReportedBottom) > 0.3) {
                                lastReportedVisible = isVisible;
                                lastReportedTop = rect.top;
                                lastReportedBottom = rect.bottom;
                                window.AndroidBridge.onPlayerRect(isVisible, rect.top, rect.bottom);
                            }
                        } else if (lastReportedVisible) {
                            lastReportedVisible = false;
                            window.AndroidBridge.onPlayerRect(false, -1, -1);
                        }
                    } catch(e) {}
                }

                if (window === window.top) {
                    let lastKoreanSearchTs = 0;
                    let lastKoreanSearchWord = "";
                    function tryInterceptKoreanSearch(rawVal, eventToCancel) {
                        const trimmed = (rawVal || "").trim();
                        if (!trimmed || !/[가-힣]/.test(trimmed)) return false;
                        const now = Date.now();
                        if (trimmed === lastKoreanSearchWord && (now - lastKoreanSearchTs < 3000)) {
                            if (eventToCancel) {
                                eventToCancel.preventDefault();
                                eventToCancel.stopPropagation();
                            }
                            return true;
                        }
                        lastKoreanSearchTs = now;
                        lastKoreanSearchWord = trimmed;
                        if (eventToCancel) {
                            eventToCancel.preventDefault();
                            eventToCancel.stopPropagation();
                        }
                        if (window.AndroidBridge) {
                            window.AndroidBridge.onKoreanSearchQuery(trimmed);
                        }
                        return true;
                    }

                    document.addEventListener('submit', function(e) {
                        const form = e.target;
                        if (form && form.querySelectorAll) {
                            const inp = form.querySelector('input[type="search"], input[type="text"], input');
                            if (inp && tryInterceptKoreanSearch(inp.value, e)) return;
                        }
                    }, true);

                    document.addEventListener('keydown', function(e) {
                        if (e.key === 'Enter' || e.keyCode === 13) {
                            const el = e.target;
                            if (el && el.tagName === 'INPUT') {
                                tryInterceptKoreanSearch(el.value, e);
                            }
                        }
                    }, true);

                    document.addEventListener('click', function(e) {
                        const btn = e.target && e.target.closest ? e.target.closest('button, [role="button"], a, div') : null;
                        if (!btn) return;
                        const txt = (btn.textContent || '').trim();
                        if (txt === 'Apply' || txt.startsWith('Filter') || btn.closest('form, header, nav, [class*="search" i], [id*="search" i]')) {
                            const inp = document.querySelector('input[placeholder*="Type to search" i], input[type="search"], input[type="text"]');
                            if (inp && inp.value && /[가-힣]/.test(inp.value)) {
                                tryInterceptKoreanSearch(inp.value, e);
                            }
                        }
                    }, true);

                    window.addEventListener('scroll', reportPlayerRectFast, { passive: true, capture: true });
                    window.addEventListener('touchmove', reportPlayerRectFast, { passive: true });
                    window.addEventListener('resize', reportPlayerRectFast, { passive: true });

                    function rafLoop() {
                        reportPlayerRectFast();
                        requestAnimationFrame(rafLoop);
                    }
                    requestAnimationFrame(rafLoop);

                    window.addEventListener('message', function(e) {
                        try {
                            if (!e.data) return;
                            if (e.data.__reanimeTime !== undefined && window.AndroidBridge) {
                                window.AndroidBridge.onVideoState(Number(e.data.__reanimeTime), Boolean(e.data.__reanimeControls));
                            }
                            if (e.data.__reanimeSubUrl && window.AndroidBridge) {
                                window.AndroidBridge.onSubtitleUrlFound(String(e.data.__reanimeSubUrl));
                            }
                            if (e.data.__reanimeRawSub && window.AndroidBridge) {
                                window.AndroidBridge.onRawSubtitleCaptured(
                                    String(e.data.__reanimeRawSub.label || ''),
                                    String(e.data.__reanimeRawSub.text || '')
                                );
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

                function detectControlsVisible(videoEl) {
                    if (videoEl.paused) return true;
                    const artPlayer = document.querySelector('.art-video-player');
                    if (artPlayer) {
                        return artPlayer.classList.contains('art-control-show') || artPlayer.classList.contains('art-hover');
                    }
                    const plyrEl = document.querySelector('.plyr');
                    if (plyrEl) {
                        return !plyrEl.classList.contains('plyr--hide-controls');
                    }
                    const candidates = document.querySelectorAll('[class*="bottom"], [class*="control"], [class*="bar"]');
                    for (let i = 0; i < candidates.length; i++) {
                        const el = candidates[i];
                        const r = el.getBoundingClientRect();
                        if (r.height >= 28 && r.height <= 90 && r.width > 180 && r.bottom > window.innerHeight - 30) {
                            const st = window.getComputedStyle(el);
                            if (st.display !== 'none' && st.visibility !== 'hidden' && parseFloat(st.opacity || '1') > 0.15) {
                                return true;
                            }
                        }
                    }
                    return false;
                }

                function pushVideoStateNow() {
                    const vids = document.querySelectorAll('video');
                    for (let i = 0; i < vids.length; i++) {
                        const v = vids[i];
                        if (v.readyState > 0 && !isNaN(v.currentTime) && v.duration > 0) {
                            const ctrlVisible = detectControlsVisible(v);
                            if (window.AndroidBridge) {
                                window.AndroidBridge.onVideoState(v.currentTime, ctrlVisible);
                            } else if (window.top) {
                                window.top.postMessage({ __reanimeTime: v.currentTime, __reanimeControls: ctrlVisible }, '*');
                            }
                            break;
                        }
                    }
                }

                document.addEventListener('timeupdate', pushVideoStateNow, true);

                setInterval(function() {
                    try {
                        if (window === window.top) {
                            if (window.AndroidBridge && window.AndroidBridge.hasCustomSubtitle()) {
                                window.__reanimeHideSub = true;
                                applyHideSubtitlesInCurrentFrame();
                                document.querySelectorAll('iframe').forEach(function(f) {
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

                        pushVideoStateNow();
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
                }, 80);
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

    private fun updateSubtitlePositionInstant(isFullscreen: Boolean) {
        val density = resources.displayMetrics.density
        val controlsShown = isPlayerControlsVisible
        val userOffsetPx = subtitlePosOffsetDp * density

        val lp = tvNativeSubtitle.layoutParams as FrameLayout.LayoutParams
        if (isFullscreen) {
            val baseBottomMargin = if (controlsShown) (82f * density) else (24f * density)
            lp.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            lp.topMargin = 0
            lp.bottomMargin = (baseBottomMargin + userOffsetPx).toInt().coerceAtLeast((8f * density).toInt())
            tvNativeSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, subtitleFontSizeSp)
            tvNativeSubtitle.translationY = 0f
            tvNativeSubtitle.layoutParams = lp
            return
        }

        val nonFullSizeSp = (subtitleFontSizeSp * 0.72f).coerceAtLeast(13f)
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        lp.topMargin = 0
        lp.bottomMargin = 0
        tvNativeSubtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, nonFullSizeSp)
        tvNativeSubtitle.layoutParams = lp

        val scale = webView.scale.takeIf { it > 0f } ?: density
        val playerTopPx = playerTopCssPx * scale
        val playerBottomPx = playerBottomCssPx * scale
        val insetPx = if (controlsShown) (62f * density) else (16f * density)
        val textHeight = if (tvNativeSubtitle.height > 0) tvNativeSubtitle.height.toFloat() else (36f * density)

        val targetY = if (playerBottomPx > 45f * density) {
            playerBottomPx - textHeight - insetPx - userOffsetPx
        } else {
            (220f * density) - userOffsetPx
        }

        val minTopBound = (playerTopPx + 4f * density).coerceAtLeast(0f)
        tvNativeSubtitle.translationY = targetY.coerceAtLeast(minTopBound)
    }

    private fun startNativeSubtitleRenderLoop() {
        scope.launch(Dispatchers.Main) {
            while (isActive) {
                val cues = activeCues
                val isFullscreen = customView != null
                val hasFreshVideoSignal = (System.currentTimeMillis() - lastTimeReportMs) < 1500L

                if (cues.isEmpty() || (!isFullscreen && !isPlayerVisibleOnPage) || !hasFreshVideoSignal) {
                    if (tvNativeSubtitle.visibility != View.GONE) {
                        tvNativeSubtitle.visibility = View.GONE
                    }
                } else {
                    val now = latestVideoTimeSec
                    if (now >= 0) {
                        val targetTime = now + syncOffsetSec
                        val matched = cues.filter { targetTime >= it.startSec && targetTime < it.endSec }
                        if (matched.isNotEmpty()) {
                            val combined = matched.joinToString("\n") { it.text }
                            if (tvNativeSubtitle.text.toString() != combined) {
                                tvNativeSubtitle.text = combined
                            }
                            if (tvNativeSubtitle.visibility != View.VISIBLE) {
                                tvNativeSubtitle.visibility = View.VISIBLE
                            }
                            updateSubtitlePositionInstant(isFullscreen)
                            tvNativeSubtitle.bringToFront()
                            if (controlOverlay.visibility == View.VISIBLE) {
                                controlOverlay.bringToFront()
                            }
                            if (menuContainer.visibility == View.VISIBLE) {
                                menuContainer.bringToFront()
                            }
                        } else if (tvNativeSubtitle.visibility != View.GONE) {
                            tvNativeSubtitle.visibility = View.GONE
                        }
                    }
                }
                delay(40)
            }
        }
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
        cancelMenuAutoCloseTimer()
        val input = EditText(this).apply {
            hint = "AIzaSy..."
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
            setText(getSavedApiKey())
            setSelection(text.length)
            setPadding(48, 32, 48, 32)
        }

        AlertDialog.Builder(this)
            .setTitle("Google Gemini API 키 설정")
            .setMessage("Google AI Studio(aistudio.google.com)에서 발급받은 API 키(AIza...)를 붙여넣으세요.")
            .setView(input)
            .setPositiveButton("저장") { _, _ ->
                val entered = input.text.toString().replace("\\s".toRegex(), "")
                saveApiKey(entered)
                if (entered.isNotEmpty()) {
                    setStatus("Gemini API 키가 저장되었습니다.")
                } else {
                    setStatus("API 키가 삭제되었습니다.")
                }
                resetMenuAutoCloseTimer()
            }
            .setNegativeButton("취소") { _, _ -> resetMenuAutoCloseTimer() }
            .setOnCancelListener { resetMenuAutoCloseTimer() }
            .show()
    }

    private fun detectAllSubtitlesAndPrompt() {
        val labels = mutableListOf<String>()
        val isCapturedList = mutableListOf<Boolean>()
        val payloads = mutableListOf<String>()

        synchronized(capturedSubBodies) {
            for ((label, rawText) in capturedSubBodies) {
                labels.add("자막(원문 캡처): $label")
                isCapturedList.add(true)
                payloads.add(rawText)
            }
        }

        synchronized(detectedSubtitleUrls) {
            for (u in detectedSubtitleUrls) {
                val fileName = u.substringAfterLast('/').substringBefore('?')
                if (labels.none { it.contains(fileName) }) {
                    labels.add("자막 URL: $fileName")
                    isCapturedList.add(false)
                    payloads.add(u)
                }
            }
        }

        when {
            payloads.isEmpty() -> {
                setStatus("감지된 자막 없음 — 재생 후 CC를 켜거나 파일을 첨부하세요.")
                resetMenuAutoCloseTimer()
                Toast.makeText(
                    this,
                    "자막이 감지되지 않았습니다. 영상을 재생하고 플레이어 자막(CC)을 한 번 켠 뒤 다시 눌러주세요.",
                    Toast.LENGTH_LONG
                ).show()
            }
            payloads.size == 1 -> {
                if (isCapturedList[0]) {
                    prepareRawTextAndTranslate(payloads[0])
                } else {
                    downloadSubtitleAndTranslate(payloads[0])
                }
            }
            else -> {
                cancelMenuAutoCloseTimer()
                AlertDialog.Builder(this)
                    .setTitle("한국어로 번역할 원본 자막 선택")
                    .setItems(labels.toTypedArray()) { _, which ->
                        if (isCapturedList[which]) {
                            prepareRawTextAndTranslate(payloads[which])
                        } else {
                            downloadSubtitleAndTranslate(payloads[which])
                        }
                    }
                    .setNegativeButton("취소") { _, _ -> resetMenuAutoCloseTimer() }
                    .setOnCancelListener { resetMenuAutoCloseTimer() }
                    .show()
            }
        }
    }

    private fun prepareRawTextAndTranslate(rawSub: String) {
        val assConverted = normalizeAnySubtitleToAss(rawSub)
        if (!assConverted.contains("Dialogue:")) {
            setStatus("오류: 자막 대사(Dialogue)가 비어 있습니다.")
            resetMenuAutoCloseTimer()
            Toast.makeText(this, "선택한 항목에 자막 대사가 없습니다.", Toast.LENGTH_SHORT).show()
            return
        }
        rawAssContent = assConverted
        translateAssWithGemini(assConverted)
    }

    private fun downloadSubtitleAndTranslate(subUrl: String) {
        setStatus("원본 자막 다운로드 중...")
        updateTranslateProgress(5, visible = true)
        scope.launch(Dispatchers.IO) {
            try {
                val req = Request.Builder()
                    .url(subUrl)
                    .addHeader("Referer", "https://reanime.cz/")
                    .addHeader("Origin", "https://reanime.cz")
                    .addHeader("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36")
                    .build()

                val rawSub = httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) throw Exception("자막 다운로드 HTTP ${resp.code}")
                    resp.body?.string() ?: ""
                }

                withContext(Dispatchers.Main) {
                    prepareRawTextAndTranslate(rawSub)
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    handleTranslateError("자막 다운로드 오류: ${e.message}")
                }
            }
        }
    }

    private fun handleTranslateError(errMessage: String) {
        cancelMenuAutoCloseTimer()
        updateTranslateProgress(0, visible = false)
        setRetryTranslateVisible(true)
        setStatus("API 번역 오류 — '번역 새로고침'으로 다시 시도하세요.")

        AlertDialog.Builder(this)
            .setTitle("AI 번역 오류")
            .setMessage("$errMessage\n\nAPI 연결이 실패했거나 응답이 지연되었습니다. 번역 새로고침으로 바로 다시 시도할 수 있습니다.")
            .setPositiveButton("번역 새로고침") { _, _ ->
                if (rawAssContent.isNotEmpty()) {
                    translateAssWithGemini(rawAssContent)
                } else {
                    detectAllSubtitlesAndPrompt()
                }
            }
            .setNegativeButton("닫기") { _, _ -> resetMenuAutoCloseTimer() }
            .setOnCancelListener { resetMenuAutoCloseTimer() }
            .show()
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
                        .replace(Regex("""(?<=[가-힣.!?,\s])N(?=[가-힣])"""), "\n")
                        .trim()
                    if (cleanText.isNotEmpty()) {
                        result.add(SubtitleCue(start, end, cleanText))
                    }
                }
            }
        }
        return sanitizeCuesForPlayback(result)
    }

    private fun parseAssTimeToSec(t: String): Double {
        val parts = t.trim().split(":")
        if (parts.size != 3) return 0.0
        val h = parts[0].toDoubleOrNull() ?: 0.0
        val m = parts[1].toDoubleOrNull() ?: 0.0
        val s = parts[2].toDoubleOrNull() ?: 0.0
        return h * 3600.0 + m * 60.0 + s
    }

    private fun extractJsonArrayFromResponse(responseStr: String): JSONArray {
        val rawText = JSONObject(responseStr)
            .getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()

        val jsonStart = rawText.indexOf('[')
        val jsonEnd = rawText.lastIndexOf(']')
        val contentStr = if (jsonStart != -1 && jsonEnd > jsonStart) {
            rawText.substring(jsonStart, jsonEnd + 1)
        } else {
            rawText.removePrefix("```json").removeSuffix("```").trim()
        }
        return JSONArray(contentStr)
    }

    private fun buildTranslateRequest(modelName: String, apiKey: String, systemPrompt: String, batch: List<String>): Request {
        val isGemma = modelName.startsWith("gemma", ignoreCase = true)
        val endpoint = "https://generativelanguage.googleapis.com/v1beta/models/$modelName:generateContent"

        val requestJson = JSONObject().apply {
            if (isGemma) {
                val combinedPrompt = "$systemPrompt\n\nInput JSON array:\n${JSONArray(batch)}"
                put("contents", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("parts", JSONArray().apply {
                            put(JSONObject().put("text", combinedPrompt))
                        })
                    })
                })
                put("generationConfig", JSONObject().apply {
                    put("temperature", 0.2)
                })
            } else {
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
                    put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
                })
            }
        }

        return Request.Builder()
            .url(endpoint)
            .addHeader("x-goog-api-key", apiKey)
            .addHeader("Content-Type", "application/json")
            .post(requestJson.toString().toRequestBody("application/json".toMediaType()))
            .build()
    }

    private fun translateAssWithGemini(assContent: String) {
        val apiKey = getSavedApiKey()
        if (apiKey.isBlank()) {
            switchMenuPage(2)
            showApiKeyDialog()
            return
        }

        isTranslating = true
        cancelMenuAutoCloseTimer()
        setRetryTranslateVisible(false)
        setStatus("AI 번역 준비 중...")
        updateTranslateProgress(5, visible = true)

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
                        updateTranslateProgress(0, visible = false)
                        setStatus("번역할 자막 대사가 없습니다.")
                    }
                    isTranslating = false
                    return@launch
                }

                val systemPrompt = """
                    You are a professional anime subtitle translator translating from ANY source language into natural Korean.
                    Rules:
                    1. Translate EVERY line accurately into natural Korean conversational tone (구어체) matching character context. Do NOT leave English dialogue untranslated.
                    2. Convert Japanese/Korean names in Western order (Given + Family) to Family + Given order (e.g., "Tanjiro Kamado" -> "카마도 탄지로").
                    3. Watch out for reversed/mirrored on-screen text (sign/typesetting) written backwards in English (e.g., "ESRUC" is "CURSE" backwards -> translate as "저주"). Never leave reversed English words untranslated.
                    4. Keep ASS line break "\N" (with backslash) intact or use a single space; never output standalone "N" without backslash.
                    5. Output ONLY a valid JSON array of translated Korean strings matching the exact count and order of the input array.
                """.trimIndent()

                val chunkSize = 100
                val totalChunks = (originalTexts.size + chunkSize - 1) / chunkSize
                var currentModelIdx = 0

                for ((chunkIdx, startIdx) in (originalTexts.indices step chunkSize).withIndex()) {
                    val endIdx = minOf(startIdx + chunkSize, originalTexts.size)
                    val batch = originalTexts.subList(startIdx, endIdx)

                    val startPct = (startIdx * 100) / originalTexts.size
                    updateTranslateProgress(maxOf(5, startPct), visible = true)

                    var responseStr = ""
                    var chunkSuccess = false
                    var lastErr = ""

                    while (currentModelIdx < TRANSLATE_MODELS.size && !chunkSuccess) {
                        val activeModel = TRANSLATE_MODELS[currentModelIdx]
                        setStatus("AI 번역 중 [$activeModel]... (${chunkIdx + 1}/$totalChunks 구간, $endIdx/${originalTexts.size}줄)")

                        val req = buildTranslateRequest(activeModel, apiKey, systemPrompt, batch)

                        var attempt = 0
                        var executed = false
                        while (attempt < 2 && !executed) {
                            attempt++
                            try {
                                httpClient.newCall(req).execute().use { resp ->
                                    val bodyText = resp.body?.string() ?: ""
                                    if (resp.isSuccessful) {
                                        responseStr = bodyText
                                        chunkSuccess = true
                                    } else {
                                        val apiErrMsg = try {
                                            JSONObject(bodyText).getJSONObject("error").getString("message")
                                        } catch (_: Exception) {
                                            resp.message
                                        }
                                        lastErr = "HTTP ${resp.code}: $apiErrMsg"

                                        if (resp.code == 429 || resp.code == 404) {
                                            currentModelIdx++
                                            if (currentModelIdx < TRANSLATE_MODELS.size) {
                                                setStatus("${TRANSLATE_MODELS[currentModelIdx]} 모델로 전환 중...")
                                            }
                                        } else {
                                            throw Exception(lastErr)
                                        }
                                    }
                                }
                                executed = true
                            } catch (netErr: Exception) {
                                lastErr = netErr.message ?: "네트워크 오류"
                                if (attempt < 2) {
                                    setStatus("연결 재시도 중...")
                                    delay(1000)
                                } else {
                                    throw Exception(lastErr)
                                }
                            }
                        }
                    }

                    if (!chunkSuccess) {
                        throw Exception("번역 요청 실패 ($lastErr)")
                    }

                    val translatedArray = extractJsonArrayFromResponse(responseStr)

                    for (j in 0 until translatedArray.length()) {
                        if (startIdx + j < dialogueIndices.size) {
                            val lineIdx = dialogueIndices[startIdx + j]
                            val cols = lines[lineIdx].trimStart().substring(9).split(",").toMutableList()
                            val head = cols.subList(0, 9).joinToString(",")
                            lines[lineIdx] = "Dialogue:$head,${translatedArray.getString(j)}"
                        }
                    }

                    val donePct = (endIdx * 100) / originalTexts.size
                    updateTranslateProgress(donePct, visible = true)

                    val partialAss = lines.joinToString("\n")
                    val parsedPartial = parseAssToCues(partialAss)
                    withContext(Dispatchers.Main) {
                        activeCues = parsedPartial
                        enableHideOriginalSubtitlesFlag()
                    }

                    if (endIdx < originalTexts.size) {
                        delay(1500)
                    }
                }

                val leftoverIndices = dialogueIndices.indices.filter { idx ->
                    val cols = lines[dialogueIndices[idx]].trimStart().substring(9).split(",")
                    val currentText = if (cols.size >= 10) cols.subList(9, cols.size).joinToString(",") else ""
                    containsUntranslatedEnglish(currentText)
                }

                if (leftoverIndices.isNotEmpty() && leftoverIndices.size <= 150) {
                    setStatus("영어 잔존 자막 ${leftoverIndices.size}줄 자동 재번역 중...")
                    val leftoverBatch = leftoverIndices.map { originalTexts[it] }
                    val retryModel = TRANSLATE_MODELS.first()
                    val retryReq = buildTranslateRequest(retryModel, apiKey, systemPrompt, leftoverBatch)
                    try {
                        httpClient.newCall(retryReq).execute().use { resp ->
                            if (resp.isSuccessful) {
                                val retryArr = extractJsonArrayFromResponse(resp.body?.string() ?: "")
                                for (k in 0 until minOf(leftoverIndices.size, retryArr.length())) {
                                    val lineIdx = dialogueIndices[leftoverIndices[k]]
                                    val cols = lines[lineIdx].trimStart().substring(9).split(",").toMutableList()
                                    val head = cols.subList(0, 9).joinToString(",")
                                    lines[lineIdx] = "Dialogue:$head,${retryArr.getString(k)}"
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }

                val finishedAss = lines.joinToString("\n")
                rawAssContent = finishedAss
                val finalParsed = parseAssToCues(finishedAss)
                withContext(Dispatchers.Main) {
                    activeCues = finalParsed
                    enableHideOriginalSubtitlesFlag()
                    setRetryTranslateVisible(false)
                    buildCompactKoreanTitleAsync("AI번역") { compactTitle ->
                        saveCurrentSubtitleToFifoCache(finishedAss, finalParsed.size, compactTitle, syncOffsetSec)
                        tvLoadedSubInfo.text = "$compactTitle · ${finalParsed.size}줄"
                        updateTranslateProgress(100, visible = true)
                        setStatus("한국어 번역 완료 및 저장됨! (총 ${originalTexts.size}줄)")
                        Toast.makeText(this@MainActivity, "한국어 자막 번역 완료!", Toast.LENGTH_SHORT).show()
                        resetMenuAutoCloseTimer()
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    handleTranslateError(e.message ?: "알 수 없는 오류")
                }
            } finally {
                isTranslating = false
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
        cancelMenuAutoCloseTimer()
        scope.cancel()
    }
}
