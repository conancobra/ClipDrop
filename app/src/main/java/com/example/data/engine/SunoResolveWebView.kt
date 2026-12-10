package com.example.data.engine

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.MusicNote
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.ui.theme.DarkSurfaceCard
import com.example.ui.theme.DarkSurfaceElevated
import com.example.ui.theme.NeonCyan
import com.example.ui.theme.SunoAmber
import com.example.ui.theme.TextPrimaryDark
import com.example.ui.theme.TextSecondaryDark
import kotlinx.coroutines.delay
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

private class ResolveState(initialUrl: String, initialUuid: String?) {
    @Volatile var latestMp3Url: String? = null
    @Volatile var audioUrlDiscoveredAt: Long = 0L
    @Volatile var latestUrl: String = initialUrl
    @Volatile var latestUuid: String? = initialUuid
    @Volatile var latestTitle: String? = null
    @Volatile var latestImage: String? = null
    @Volatile var latestDesc: String? = null
    @Volatile var latestHtml: String = ""
    @Volatile var lastPlayClickAt: Long = System.currentTimeMillis()
    @Volatile var failedAudioUrls: Set<String> = emptySet()
    @Volatile var decryptedFilePath: String? = null
    @Volatile var decryptedMimeType: String? = null
    @Volatile var httpConfirmDelayScheduled: Boolean = false
    @Volatile var mseActive: Boolean = false
    @Volatile var lastMseActivityAt: Long = 0L
    @Volatile var mseBytes: Long = 0L
    @Volatile var interactiveMode: Boolean = false
    @Volatile var sawAuthPage: Boolean = false
}

private fun isAuthOrLoginUrl(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return lower.contains("accounts.google.") ||
        lower.contains("accounts.suno.") ||
        lower.contains("clerk.") ||
        lower.contains("/sign-in") ||
        lower.contains("/sign-up") ||
        lower.contains("/login") ||
        lower.contains("oauth") ||
        lower.contains("appleid.apple.com") ||
        lower.contains("discord.com/oauth2") ||
        (!lower.contains("suno.com") && !lower.contains("suno.ai") && lower.startsWith("http"))
}

private fun isEncryptedOrMseStreamUrl(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    return url.contains(".m4a", ignoreCase = true) ||
        url.contains("cloudfront.net", ignoreCase = true)
}

private fun isIgnoredPlaceholderAudio(url: String): Boolean {
    val lower = url.lowercase(Locale.ROOT)
    return lower.contains("forbidden") ||
        lower.contains("/sil-") ||
        lower.contains("sil-100") ||
        lower.contains("silence") ||
        lower.contains("blank.mp3") ||
        lower.contains("empty.mp3")
}

private fun isUsableAudioCandidate(url: String?): Boolean {
    if (url.isNullOrBlank()) return false
    if (isIgnoredPlaceholderAudio(url)) return false
    return url.contains(".mp3", ignoreCase = true) ||
        url.contains(".m4a", ignoreCase = true) ||
        url.contains(".aac", ignoreCase = true) ||
        url.contains("audiopipe.suno.ai", ignoreCase = true) ||
        (url.contains("suno", ignoreCase = true) &&
            (url.contains("Key-Pair-Id=", ignoreCase = true) || url.contains("Signature=", ignoreCase = true)))
}

private fun hasSignedQueryOrCloudFrontCookie(url: String): Boolean {
    if (url.contains("Key-Pair-Id=", ignoreCase = true) ||
        url.contains("Signature=", ignoreCase = true) ||
        url.contains("Policy=", ignoreCase = true)
    ) {
        return true
    }
    val cdnCookies = runCatching { CookieManager.getInstance().getCookie(url).orEmpty() }.getOrDefault("")
    return cdnCookies.contains("CloudFront-", ignoreCase = true)
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun ResolveWebViewRunner(
    task: WebViewTask.ResolvePage,
    onCancel: () -> Unit
) {
    var showInteractiveChallenge by remember(task) { mutableStateOf(false) }
    var mseProgressBytes by remember(task) { mutableLongStateOf(0L) }
    var isMseStreaming by remember(task) { mutableStateOf(false) }
    val resolveStateHolder = remember(task) { arrayOfNulls<ResolveState>(1) }

    LaunchedEffect(task) {
        val started = System.currentTimeMillis()
        while (!task.deferred.isCompleted && !showInteractiveChallenge) {
            delay(1000L)
            val st = resolveStateHolder[0]
            val elapsed = System.currentTimeMillis() - started
            val mseRunning = st?.mseActive == true &&
                (System.currentTimeMillis() - (st.lastMseActivityAt)) < 6000L
            if (!task.deferred.isCompleted && (!mseRunning && elapsed >= 8000L || elapsed >= 28000L)) {
                logSuno("WebViewResolve", "Timeout (${elapsed}ms) -> öffne interaktiven Dialog")
                showInteractiveChallenge = true
            }
        }
    }

    val webViewHolder = remember(task) { arrayOfNulls<PassthroughWebView>(1) }
    val mainHandler = remember(task) { Handler(Looper.getMainLooper()) }
    val pollRunnableHolder = remember(task) { arrayOfNulls<Runnable>(1) }

    LaunchedEffect(showInteractiveChallenge) {
        resolveStateHolder[0]?.interactiveMode = showInteractiveChallenge
        webViewHolder[0]?.let { wv ->
            wv.passThroughTouches = !showInteractiveChallenge
            wv.isFocusable = showInteractiveChallenge
            wv.isFocusableInTouchMode = showInteractiveChallenge
            wv.importantForAccessibility = if (showInteractiveChallenge) {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            if (showInteractiveChallenge) {
                wv.evaluateJavascript("window.__cdManualMode = true; window.dispatchEvent(new Event('resize'));", null)
                wv.requestLayout()
            }
        }
    }

    DisposableEffect(task) {
        onDispose {
            pollRunnableHolder[0]?.let { mainHandler.removeCallbacks(it) }
            pollRunnableHolder[0] = null
            webViewHolder[0]?.let { wv ->
                wv.stopLoading()
                wv.onPause()
                wv.loadUrl("about:blank")
                wv.clearHistory()
                wv.destroy()
            }
            webViewHolder[0] = null
        }
    }

    val webViewContent = remember(task) {
        movableContentOf { modifier: Modifier ->
            AndroidView(
                modifier = modifier,
                factory = { ctx ->
                    createConfiguredWebView(ctx).apply {
                        webViewHolder[0] = this
                        passThroughTouches = !showInteractiveChallenge
                        isFocusable = showInteractiveChallenge
                        isFocusableInTouchMode = showInteractiveChallenge
                        importantForAccessibility = if (showInteractiveChallenge) {
                            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        } else {
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        }
                        SunoSessionHeaders.userAgent = settings.userAgentString

                        val completed = AtomicBoolean(false)
                        val triedEmbed = AtomicBoolean(false)
                        val state = ResolveState(task.url, task.knownSongUuid)
                        state.interactiveMode = showInteractiveChallenge
                        resolveStateHolder[0] = state
                        val startedAt = System.currentTimeMillis()
                        val blobLock = Any()
                        var activeBlobFile: File? = null
                        var activeBlobOut: FileOutputStream? = null

                        fun extractUuid(value: String): String? =
                            Regex("""[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}""")
                                .find(value)?.value?.lowercase(Locale.ROOT)

                        fun recordAudioUrl(url: String) {
                            if (state.latestMp3Url != url) {
                                state.latestMp3Url = url
                                state.audioUrlDiscoveredAt = System.currentTimeMillis()
                            } else if (state.audioUrlDiscoveredAt == 0L) {
                                state.audioUrlDiscoveredAt = System.currentTimeMillis()
                            }
                        }

                        fun finishSuccess(result: WebViewResolveResult) {
                            if (completed.compareAndSet(false, true)) {
                                pollRunnableHolder[0]?.let { mainHandler.removeCallbacks(it) }
                                runCatching { CookieManager.getInstance().flush() }
                                mainHandler.post {
                                    webViewHolder[0]?.let { wv ->
                                        runCatching {
                                            wv.evaluateJavascript(
                                                "try{document.querySelectorAll('audio,video').forEach(function(e){e.pause();e.muted=true;e.removeAttribute('src');e.load();});}catch(_){}",
                                                null
                                            )
                                            wv.stopLoading()
                                            wv.onPause()
                                        }
                                    }
                                }
                                logSuno(
                                    "WebViewResolve",
                                    "Fertig: uuid=${result.songUuid}, mp3Url=${result.mp3Url}, decrypted=${result.decryptedFilePath != null}"
                                )
                                task.deferred.complete(result)
                            }
                        }

                        fun tryCompleteIfReady(forceConfirmed: Boolean = false) {
                            val uuid = state.latestUuid ?: return
                            val mp3 = state.latestMp3Url ?: return
                            if (state.decryptedFilePath == null) {
                                if (!isUsableAudioCandidate(mp3)) return
                                if (mp3 in state.failedAudioUrls) return
                                if (state.mseActive && !forceConfirmed) return
                                if (isEncryptedOrMseStreamUrl(mp3) && !forceConfirmed) return
                                if (!forceConfirmed && !hasSignedQueryOrCloudFrontCookie(mp3)) return
                            }

                            finishSuccess(
                                WebViewResolveResult(
                                    finalUrl = state.latestUrl,
                                    songUuid = uuid,
                                    mp3Url = mp3,
                                    title = state.latestTitle,
                                    artist = null,
                                    coverImageUrl = state.latestImage,
                                    tags = state.latestDesc,
                                    durationSeconds = null,
                                    htmlSnapshot = state.latestHtml.takeIf { it.isNotBlank() },
                                    userAgent = SunoSessionHeaders.userAgent,
                                    decryptedFilePath = state.decryptedFilePath,
                                    decryptedMimeType = state.decryptedMimeType
                                )
                            )
                        }

                        val bridge = object {
                            @JavascriptInterface
                            fun onBridgeLog(msg: String) {
                                logSuno("WebViewResolveJS", msg)
                            }

                            @JavascriptInterface
                            fun onDecryptedBlobStart(totalBytes: Long, mimeType: String, magicHex: String, magicAscii: String) {
                                synchronized(blobLock) {
                                    runCatching { activeBlobOut?.close() }
                                    activeBlobOut = null
                                    runCatching { activeBlobFile?.delete() }
                                    val f = File(ctx.cacheDir, "cd_wv_dec_${System.currentTimeMillis()}.bin")
                                    activeBlobFile = f
                                    activeBlobOut = FileOutputStream(f, false)
                                }
                                logSuno("DecryptedBlob", "Start: total=$totalBytes, mime='$mimeType', magic=$magicHex ($magicAscii)")
                            }

                            @JavascriptInterface
                            fun onDecryptedBlobChunk(base64Chunk: String) {
                                synchronized(blobLock) {
                                    val out = activeBlobOut ?: return
                                    val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                                    out.write(bytes)
                                }
                            }

                            @JavascriptInterface
                            fun onDecryptedBlobComplete(totalBytes: Long, mimeType: String) {
                                val finishedFile: File?
                                synchronized(blobLock) {
                                    runCatching { activeBlobOut?.flush() }
                                    runCatching { activeBlobOut?.close() }
                                    activeBlobOut = null
                                    finishedFile = activeBlobFile
                                }
                                if (finishedFile != null && finishedFile.exists() && finishedFile.length() >= 24_000L) {
                                    logSuno("DecryptedBlob", "Fertig: ${finishedFile.length()} Bytes (expected=$totalBytes)")
                                    state.decryptedFilePath = finishedFile.absolutePath
                                    state.decryptedMimeType = mimeType.takeIf { it.isNotBlank() }
                                    if (state.latestMp3Url == null) {
                                        state.latestMp3Url = state.latestUuid?.let { "https://suno.com/embed/$it" } ?: state.latestUrl
                                    }
                                    mainHandler.post { tryCompleteIfReady(forceConfirmed = true) }
                                } else {
                                    runCatching { finishedFile?.delete() }
                                }
                            }

                            @JavascriptInterface
                            fun onDecryptedBlobError(msg: String) {
                                synchronized(blobLock) {
                                    runCatching { activeBlobOut?.close() }
                                    activeBlobOut = null
                                    runCatching { activeBlobFile?.delete() }
                                    activeBlobFile = null
                                }
                                logSuno("DecryptedBlobErr", msg)
                            }

                            @JavascriptInterface
                            fun onMseProgress(totalBytes: Long, bufferedSec: Int, durationSec: Int) {
                                state.mseActive = true
                                state.lastMseActivityAt = System.currentTimeMillis()
                                state.mseBytes = totalBytes
                                mainHandler.post {
                                    isMseStreaming = true
                                    mseProgressBytes = totalBytes
                                }
                            }

                            @JavascriptInterface
                            fun onAudioUrlDiscovered(url: String, source: String, confirmedPlayable: Boolean) {
                                if (isIgnoredPlaceholderAudio(url)) return
                                if (isUsableAudioCandidate(url) && url !in state.failedAudioUrls) {
                                    recordAudioUrl(url)
                                    val waitForBlobDecryption = (confirmedPlayable && source == "fetch_audio_ok") ||
                                        isEncryptedOrMseStreamUrl(url)
                                    if (waitForBlobDecryption) {
                                        if (!state.httpConfirmDelayScheduled) {
                                            state.httpConfirmDelayScheduled = true
                                            mainHandler.postDelayed({
                                                if (!completed.get() && !state.mseActive && state.decryptedFilePath == null) {
                                                    tryCompleteIfReady(forceConfirmed = true)
                                                }
                                            }, 6000L)
                                        }
                                    } else if (!state.mseActive) {
                                        tryCompleteIfReady(forceConfirmed = confirmedPlayable)
                                    }
                                }
                            }
                        }
                        addJavascriptInterface(bridge, "ClipDropSunoResolveBridge")

                        val spyAndAutoPlayScript = buildSunoSpyScript()

                        fun inspectDom(view: WebView) {
                            if (completed.get()) return
                            view.evaluateJavascript(spyAndAutoPlayScript, null)

                            val script = """
                                (function() {
                                  const ogAudio = document.querySelector('meta[property="og:audio:secure_url"], meta[property="og:audio"]')?.getAttribute('content') || '';
                                  const ogTitle = document.querySelector('meta[property="og:title"], meta[name="twitter:title"]')?.getAttribute('content') || document.title || '';
                                  const ogImage = document.querySelector('meta[property="og:image"], meta[name="twitter:image"]')?.getAttribute('content') || '';
                                  const ogDesc = document.querySelector('meta[property="og:description"], meta[name="description"]')?.getAttribute('content') || '';
                                  const canonical = document.querySelector('link[rel="canonical"]')?.getAttribute('href') || '';
                                  const audioTag = document.querySelector('audio')?.getAttribute('src') || '';
                                  const html = document.documentElement ? document.documentElement.outerHTML : '';
                                  const isChallenge = html.includes('Just a moment') || html.includes('cf-turnstile') || html.includes('Checking your browser');
                                  return JSON.stringify({
                                    href: window.location.href,
                                    canonical: canonical,
                                    ogAudio: ogAudio || audioTag,
                                    ogTitle: ogTitle,
                                    ogImage: ogImage,
                                    ogDesc: ogDesc,
                                    isChallenge: isChallenge,
                                    html: html.slice(0, 60000)
                                  });
                                })();
                            """.trimIndent()

                            view.evaluateJavascript(script) { raw ->
                                if (completed.get() || raw.isNullOrBlank() || raw == "null") return@evaluateJavascript
                                runCatching {
                                    val unwrapped = JSONObject("{\"v\":$raw}").getString("v")
                                    val json = JSONObject(unwrapped)
                                    val href = json.optString("href", state.latestUrl)
                                    val canonical = json.optString("canonical", "")
                                    val ogAudio = json.optString("ogAudio", "").takeIf { it.isNotBlank() }
                                    val ogTitle = json.optString("ogTitle", "").takeIf { it.isNotBlank() }
                                    val ogImage = json.optString("ogImage", "").takeIf { it.isNotBlank() }
                                    val ogDesc = json.optString("ogDesc", "").takeIf { it.isNotBlank() }
                                    val html = json.optString("html", "")
                                    val isChallenge = json.optBoolean("isChallenge", false)

                                    if (html.isNotBlank()) state.latestHtml = html
                                    if (ogTitle != null) state.latestTitle = ogTitle
                                    if (ogImage != null) state.latestImage = ogImage
                                    if (ogDesc != null) state.latestDesc = ogDesc

                                    val uuid = state.latestUuid
                                        ?: extractUuid(href)
                                        ?: extractUuid(canonical)
                                        ?: extractUuid(state.latestMp3Url.orEmpty())
                                        ?: extractUuid(ogAudio.orEmpty())
                                    if (uuid != null) state.latestUuid = uuid

                                    val normalizedHtml = html.replace("\\/", "/")
                                    val htmlAudioMatch = Regex(
                                        """https?://(?:cdn\d*\.suno\.ai|audiopipe\.suno\.ai|[a-z0-9-]+\.cloudfront\.net)[^"'\s\\<>]+(?:\.mp3|\.m4a|item_id=)[^"'\s\\<>]*""",
                                        RegexOption.IGNORE_CASE
                                    ).findAll(normalizedHtml)
                                        .map { it.value }
                                        .firstOrNull { isUsableAudioCandidate(it) && it !in state.failedAudioUrls }

                                    val foundMp3 = listOf(state.latestMp3Url, ogAudio, htmlAudioMatch)
                                        .firstOrNull { it != null && isUsableAudioCandidate(it) && it !in state.failedAudioUrls }
                                    if (foundMp3 != null) {
                                        recordAudioUrl(foundMp3)
                                    }

                                    val now = System.currentTimeMillis()
                                    val elapsed = now - startedAt
                                    val audioWaitElapsed = if (state.audioUrlDiscoveredAt > 0L) now - state.audioUrlDiscoveredAt else 0L
                                    val mseStalled = state.mseActive &&
                                        state.lastMseActivityAt > 0L &&
                                        (now - state.lastMseActivityAt > 15_000L)
                                    val isM4aStream = isEncryptedOrMseStreamUrl(state.latestMp3Url)
                                    val shouldForceComplete = state.decryptedFilePath != null ||
                                        mseStalled ||
                                        (!state.mseActive && state.latestMp3Url != null && !isM4aStream && audioWaitElapsed > 4_000L) ||
                                        (!state.mseActive && state.latestMp3Url != null && isM4aStream && audioWaitElapsed > 8_000L)
                                    tryCompleteIfReady(forceConfirmed = shouldForceComplete)

                                    val onAuthPage = isAuthOrLoginUrl(href)
                                    if (onAuthPage) {
                                        state.sawAuthPage = true
                                    }
                                    if (!completed.get() && !isChallenge && !state.interactiveMode && !onAuthPage && state.latestUuid != null) {
                                        if (state.latestMp3Url == null && elapsed > 3500L && triedEmbed.compareAndSet(false, true)) {
                                            val fallbackUrl = if (href.contains("/embed/", ignoreCase = true)) {
                                                "https://suno.com/song/${state.latestUuid}"
                                            } else {
                                                "https://suno.com/embed/${state.latestUuid}"
                                            }
                                            view.loadUrl(fallbackUrl)
                                        } else if (now - state.lastPlayClickAt > 2000L) {
                                            state.lastPlayClickAt = now
                                            view.evaluateJavascript("window.__cdClickedPlay = false;", null)
                                        }
                                    }
                                }
                            }
                        }

                        val pollRunnable = object : Runnable {
                            override fun run() {
                                if (!completed.get()) {
                                    inspectDom(this@apply)
                                    mainHandler.postDelayed(this, 900L)
                                }
                            }
                        }
                        pollRunnableHolder[0] = pollRunnable
                        mainHandler.postDelayed(pollRunnable, 1000L)

                        webChromeClient = WebChromeClient()
                        webViewClient = object : WebViewClient() {
                            override fun shouldOverrideUrlLoading(
                                view: WebView,
                                request: WebResourceRequest
                            ): Boolean {
                                val reqUrl = request.url.toString()
                                if (!reqUrl.startsWith("http", ignoreCase = true) ||
                                    reqUrl.contains("suno.sng.link", ignoreCase = true) ||
                                    reqUrl.contains("apps.apple.com", ignoreCase = true) ||
                                    reqUrl.contains("play.google.com", ignoreCase = true)
                                ) {
                                    return true
                                }
                                return false
                            }

                            override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                                state.latestUrl = url
                                if (isAuthOrLoginUrl(url)) {
                                    state.sawAuthPage = true
                                    state.latestMp3Url = null
                                    state.audioUrlDiscoveredAt = 0L
                                    state.httpConfirmDelayScheduled = false
                                    state.mseActive = false
                                    state.lastMseActivityAt = 0L
                                    state.mseBytes = 0L
                                    mainHandler.post {
                                        isMseStreaming = false
                                        mseProgressBytes = 0L
                                    }
                                }
                                val manualFlag = if (state.interactiveMode) "window.__cdManualMode = true;" else ""
                                view.evaluateJavascript("$manualFlag\n$spyAndAutoPlayScript", null)
                                super.onPageStarted(view, url, favicon)
                            }

                            override fun onReceivedHttpError(
                                view: WebView,
                                request: WebResourceRequest,
                                errorResponse: WebResourceResponse
                            ) {
                                val reqUrl = request.url.toString()
                                if (errorResponse.statusCode >= 400 && isUsableAudioCandidate(reqUrl)) {
                                    state.failedAudioUrls = state.failedAudioUrls + reqUrl
                                    if (state.latestMp3Url == reqUrl) {
                                        state.latestMp3Url = null
                                    }
                                }
                                super.onReceivedHttpError(view, request, errorResponse)
                            }

                            override fun onReceivedError(
                                view: WebView,
                                request: WebResourceRequest,
                                error: WebResourceError
                            ) {
                                if (request.isForMainFrame) {
                                    logSuno("WebViewResolveErr", "NetError ${error.errorCode}: ${error.description}")
                                }
                                super.onReceivedError(view, request, error)
                            }

                            override fun shouldInterceptRequest(
                                view: WebView,
                                request: WebResourceRequest
                            ): WebResourceResponse? {
                                val reqUrl = request.url.toString()
                                val isAudioHost = reqUrl.contains("suno", ignoreCase = true) ||
                                    reqUrl.contains("cloudfront.net", ignoreCase = true) ||
                                    reqUrl.contains("audiopipe", ignoreCase = true)
                                if (isAudioHost &&
                                    !isIgnoredPlaceholderAudio(reqUrl) &&
                                    (reqUrl.contains(".mp3", ignoreCase = true) ||
                                        reqUrl.contains(".m4a", ignoreCase = true) ||
                                        reqUrl.contains(".aac", ignoreCase = true) ||
                                        reqUrl.contains(".m3u8", ignoreCase = true) ||
                                        reqUrl.contains("audiopipe", ignoreCase = true) ||
                                        reqUrl.contains("Key-Pair-Id", ignoreCase = true) ||
                                        reqUrl.contains("/api/clip", ignoreCase = true) ||
                                        reqUrl.contains("stream", ignoreCase = true))
                                ) {
                                    if (isUsableAudioCandidate(reqUrl) && reqUrl !in state.failedAudioUrls) {
                                        recordAudioUrl(reqUrl)
                                        if (!state.mseActive && !isEncryptedOrMseStreamUrl(reqUrl)) {
                                            mainHandler.post { tryCompleteIfReady() }
                                        }
                                    }
                                }
                                return super.shouldInterceptRequest(view, request)
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                state.latestUrl = url
                                runCatching { CookieManager.getInstance().flush() }
                                val uuid = state.latestUuid
                                if (state.sawAuthPage &&
                                    uuid != null &&
                                    !isAuthOrLoginUrl(url) &&
                                    (url.contains("suno.com", ignoreCase = true) || url.contains("suno.ai", ignoreCase = true)) &&
                                    !url.contains(uuid, ignoreCase = true)
                                ) {
                                    state.sawAuthPage = false
                                    view.loadUrl("https://suno.com/song/$uuid")
                                    super.onPageFinished(view, url)
                                    return
                                }
                                if (state.interactiveMode && !state.mseActive) {
                                    state.httpConfirmDelayScheduled = false
                                }
                                inspectDom(view)
                                super.onPageFinished(view, url)
                            }
                        }

                        val initialUrl = task.knownSongUuid?.let { "https://suno.com/embed/$it" } ?: task.url
                        loadUrl(initialUrl)
                    }
                }
            )
        }
    }

    if (showInteractiveChallenge) {
        val borderColor = Color(0xFF2B3548)
        Dialog(
            onDismissRequest = {
                task.deferred.completeExceptionally(IOException("Analyse abgebrochen."))
                onCancel()
            },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                modifier = Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .imePadding()
                    .padding(6.dp),
                shape = RoundedCornerShape(20.dp),
                color = DarkSurfaceCard,
                border = BorderStroke(1.dp, borderColor)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 12.dp, end = 8.dp, top = 10.dp, bottom = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Suno-Browser (Sicherheitsprüfung)",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimaryDark
                            )
                            val subtitleText = if (isMseStreaming) {
                                "Audio-Stream wird geladen… (${formatSunoBytes(mseProgressBytes)})"
                            } else {
                                "Bestätige kurz die Abfrage oder tippe auf Play – der Download startet automatisch."
                            }
                            Text(
                                text = subtitleText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isMseStreaming) SunoAmber else TextSecondaryDark
                            )
                        }
                        TextButton(
                            onClick = {
                                task.deferred.completeExceptionally(IOException("Sicherheitsprüfung abgebrochen."))
                                onCancel()
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("suno_webview_cancel_button")
                        ) {
                            Text("Abbrechen", color = SunoAmber)
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        IconButton(
                            onClick = {
                                webViewHolder[0]?.let { wv ->
                                    if (wv.canGoBack()) wv.goBack()
                                }
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("suno_webview_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Zurück",
                                tint = TextSecondaryDark
                            )
                        }
                        IconButton(
                            onClick = { webViewHolder[0]?.reload() },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("suno_webview_reload_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Neu laden",
                                tint = TextSecondaryDark
                            )
                        }
                        val songUuid = resolveStateHolder[0]?.latestUuid ?: task.knownSongUuid
                        if (songUuid != null) {
                            OutlinedButton(
                                onClick = {
                                    webViewHolder[0]?.loadUrl("https://suno.com/song/$songUuid")
                                },
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("suno_webview_song_button"),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, borderColor),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.MusicNote,
                                    contentDescription = null,
                                    tint = SunoAmber,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Song-Seite",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = TextPrimaryDark
                                )
                            }
                        }
                    }

                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = NeonCyan,
                        trackColor = DarkSurfaceElevated
                    )
                    Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
                        webViewContent(Modifier.fillMaxSize())
                    }
                }
            }
        }
    } else {
        webViewContent(
            Modifier
                .fillMaxSize()
                .alpha(0.01f)
        )
    }
}

private fun buildSunoSpyScript(): String = """
    (function() {
      const isIgnored = (u) => {
        if (!u || typeof u !== 'string') return true;
        const l = u.toLowerCase();
        return l.includes('forbidden') || l.includes('/sil-') || l.includes('sil-100') || l.includes('silence') || l.includes('blank.mp3');
      };

      const uint8ToBase64 = (bytes) => {
        let binary = '';
        const step = 0x4000;
        for (let i = 0; i < bytes.length; i += step) {
          binary += String.fromCharCode.apply(null, bytes.subarray(i, i + step));
        }
        return btoa(binary);
      };

      const sendArrayBufferToKotlin = (u8, mimeType, label) => {
        try {
          if (!u8 || u8.length < 24000) return false;
          const headHex = Array.from(u8.subarray(0, 16)).map(b => b.toString(16).padStart(2, '0')).join(' ');
          const headAscii = Array.from(u8.subarray(0, 16)).map(b => (b >= 32 && b <= 126) ? String.fromCharCode(b) : '.').join('');
          window.ClipDropSunoResolveBridge.onBridgeLog(label + ' bytes=' + u8.length + ', mime=' + mimeType);
          if (headAscii.trim().startsWith('<') || headAscii.trim().startsWith('{')) {
            window.ClipDropSunoResolveBridge.onDecryptedBlobError('Kein Audio-Header: ' + headAscii);
            return false;
          }
          window.ClipDropSunoResolveBridge.onDecryptedBlobStart(u8.length, mimeType || '', headHex, headAscii);
          const chunkSize = 98304;
          for (let off = 0; off < u8.length; off += chunkSize) {
            const slice = u8.subarray(off, Math.min(off + chunkSize, u8.length));
            window.ClipDropSunoResolveBridge.onDecryptedBlobChunk(uint8ToBase64(slice));
          }
          window.ClipDropSunoResolveBridge.onDecryptedBlobComplete(u8.length, mimeType || '');
          return true;
        } catch (err) {
          window.ClipDropSunoResolveBridge.onDecryptedBlobError(String(err));
          return false;
        }
      };

      const extractBlobUrl = async (blobUrl, trigger) => {
        if (!blobUrl || typeof blobUrl !== 'string' || !blobUrl.startsWith('blob:')) return;
        if (window.__cdExtractingBlob || window.__cdExtractedBlob) return;
        const storedBlob = window.__cdBlobs && window.__cdBlobs[blobUrl];
        if (storedBlob && storedBlob instanceof Blob) {
          if (storedBlob.size < 24000) return;
          if ((storedBlob.type || '').toLowerCase().startsWith('image/')) return;
          window.__cdExtractingBlob = true;
          try {
            const buf = await storedBlob.arrayBuffer();
            if (sendArrayBufferToKotlin(new Uint8Array(buf), storedBlob.type || 'audio/mp4', 'Blob(' + trigger + ')')) {
              window.__cdExtractedBlob = true;
            }
          } catch (e) {
            window.ClipDropSunoResolveBridge.onDecryptedBlobError('storedBlob.arrayBuffer: ' + e);
          } finally {
            window.__cdExtractingBlob = false;
          }
          return;
        }

        const msRec = window.__cdMediaSources && window.__cdMediaSources[blobUrl];
        if (msRec) return;

        window.__cdExtractingBlob = true;
        try {
          const r = await fetch(blobUrl);
          const b = await r.blob();
          if (b && b.size >= 24000 && !(b.type || '').toLowerCase().startsWith('image/')) {
            const buf = await b.arrayBuffer();
            if (sendArrayBufferToKotlin(new Uint8Array(buf), b.type || 'audio/mp4', 'FetchBlob(' + trigger + ')')) {
              window.__cdExtractedBlob = true;
            }
          }
        } catch (_) {
        } finally {
          window.__cdExtractingBlob = false;
        }
      };

      if (!window.__cdSpyInstalled) {
        window.__cdSpyInstalled = true;
        window.__cdBlobs = window.__cdBlobs || {};
        window.__cdMediaSources = window.__cdMediaSources || {};

        const origCreateObjectURL = URL.createObjectURL.bind(URL);
        URL.createObjectURL = function(obj) {
          const url = origCreateObjectURL(obj);
          try {
            if (obj instanceof Blob) {
              window.__cdBlobs[url] = obj;
              if (obj.size >= 100000 && !(obj.type || '').toLowerCase().startsWith('image/')) {
                setTimeout(() => extractBlobUrl(url, 'createObjectURL'), 20);
              }
            } else if (typeof MediaSource !== 'undefined' && obj instanceof MediaSource) {
              const rec = { ms: obj, sb: null, chunks: [], mime: '', totalLen: 0, flushed: false, pumpStarted: false, lastAppendAt: Date.now(), lastProgressLogAt: 0 };
              window.__cdMediaSources[url] = rec;
              const flushMse = (why) => {
                if (rec.flushed || rec.chunks.length === 0 || rec.totalLen < 24000) return;
                rec.flushed = true;
                const combined = new Uint8Array(rec.totalLen);
                let pos = 0;
                for (const c of rec.chunks) {
                  combined.set(c, pos);
                  pos += c.length;
                }
                if (sendArrayBufferToKotlin(combined, rec.mime || 'audio/mp4', 'MSE(' + why + ')')) {
                  window.__cdExtractedBlob = true;
                }
              };
              const startMsePump = () => {
                if (rec.pumpStarted) return;
                rec.pumpStarted = true;
                const pumpTimer = setInterval(() => {
                  try {
                    if (rec.flushed || window.__cdExtractedBlob) {
                      clearInterval(pumpTimer);
                      return;
                    }
                    const now = Date.now();
                    const idleMs = now - rec.lastAppendAt;
                    let mediaEl = window.__cdLastMediaEl || null;
                    document.querySelectorAll('audio, video').forEach(el => {
                      el.muted = true;
                      if ((el.currentSrc || el.src || '').startsWith('blob:')) {
                        mediaEl = el;
                      }
                    });
                    if (mediaEl) {
                      mediaEl.muted = true;
                      try { if (mediaEl.playbackRate !== 16.0) mediaEl.playbackRate = 16.0; } catch (_) {}
                      if (mediaEl.paused && !mediaEl.ended) {
                        try { mediaEl.play().catch(() => {}); } catch (_) {}
                      }
                      const dur = mediaEl.duration;
                      const buf = mediaEl.buffered;
                      const bufEnd = (buf && buf.length > 0) ? buf.end(buf.length - 1) : 0;
                      if (rec.totalLen > 0 && now - rec.lastProgressLogAt > 650) {
                        rec.lastProgressLogAt = now;
                        window.ClipDropSunoResolveBridge.onMseProgress(
                          rec.totalLen,
                          Math.round(bufEnd),
                          Number.isFinite(dur) ? Math.round(dur) : -1
                        );
                      }
                      if (rec.totalLen > 0 && idleMs > 200 && bufEnd > 0.6 && (!rec.sb || !rec.sb.updating)) {
                        const targetTime = (Number.isFinite(dur) && dur > 0)
                          ? Math.min(dur - 0.15, bufEnd - 0.35)
                          : (bufEnd - 0.35);
                        if (targetTime > mediaEl.currentTime + 0.25) {
                          mediaEl.currentTime = targetTime;
                        }
                      }
                      const reachedEnd = Number.isFinite(dur) && dur > 0 && bufEnd >= dur - 0.6;
                      if (rec.ms && rec.ms.readyState === 'ended' && rec.totalLen >= 24000) {
                        clearInterval(pumpTimer);
                        flushMse('readyState_ended');
                        return;
                      }
                      if (reachedEnd && idleMs > 1200 && rec.totalLen >= 24000) {
                        clearInterval(pumpTimer);
                        flushMse('reached_duration');
                        return;
                      }
                    }
                    if (rec.totalLen >= 500000 && idleMs > 3800) {
                      clearInterval(pumpTimer);
                      flushMse('idle_timeout_' + rec.totalLen);
                    } else if (rec.totalLen >= 24000 && idleMs > 6500) {
                      clearInterval(pumpTimer);
                      flushMse('idle_timeout_short_' + rec.totalLen);
                    }
                  } catch (_) {}
                }, 180);
              };
              const origAddSb = obj.addSourceBuffer.bind(obj);
              obj.addSourceBuffer = function(mime) {
                rec.mime = mime || '';
                window.ClipDropSunoResolveBridge.onMseProgress(0, 0, -1);
                const sb = origAddSb(mime);
                rec.sb = sb;
                const origAppend = sb.appendBuffer.bind(sb);
                sb.appendBuffer = function(buf) {
                  try {
                    const view = buf instanceof ArrayBuffer ? new Uint8Array(buf) : new Uint8Array(buf.buffer, buf.byteOffset, buf.byteLength);
                    const copy = view.slice();
                    rec.chunks.push(copy);
                    rec.totalLen += copy.length;
                    rec.lastAppendAt = Date.now();
                    startMsePump();
                  } catch (_) {}
                  return origAppend(buf);
                };
                return sb;
              };
              const origEos = obj.endOfStream.bind(obj);
              obj.endOfStream = function() {
                flushMse('endOfStream');
                return origEos.apply(this, arguments);
              };
              rec.flushMse = flushMse;
            }
          } catch (_) {}
          return url;
        };

        const origRevokeObjectURL = URL.revokeObjectURL.bind(URL);
        URL.revokeObjectURL = function(url) {
          if (window.__cdBlobs && window.__cdBlobs[url]) {
            setTimeout(() => { try { origRevokeObjectURL(url); } catch (_) {} }, 15000);
            return;
          }
          return origRevokeObjectURL(url);
        };

        const report = (u, src, confirmed) => {
          try {
            if (typeof u === 'string' && u.length > 8 && !isIgnored(u)) {
              if (u.startsWith('blob:')) {
                extractBlobUrl(u, src);
              } else {
                window.ClipDropSunoResolveBridge.onAudioUrlDiscovered(u, src, !!confirmed);
              }
            }
          } catch (_) {}
        };
        const attachMediaHooks = (el, srcTag) => {
          try {
            if (!el) return;
            window.__cdLastMediaEl = el;
            if (el.__cdHooked) return;
            el.__cdHooked = true;
            el.muted = true;
            el.addEventListener('loadedmetadata', () => {
              const u = el.currentSrc || el.src;
              if (u && !isIgnored(u)) report(u, srcTag + ':loadedmetadata', true);
            });
            el.addEventListener('canplay', () => {
              const u = el.currentSrc || el.src;
              if (u && !isIgnored(u)) report(u, srcTag + ':canplay', true);
            });
            el.addEventListener('playing', () => {
              const u = el.currentSrc || el.src;
              if (u && !isIgnored(u)) report(u, srcTag + ':playing', true);
            });
          } catch (_) {}
        };

        const origAudio = window.Audio;
        window.Audio = function(src) {
          if (src) report(src, 'Audio()', false);
          const a = new origAudio(src);
          attachMediaHooks(a, 'Audio');
          return a;
        };
        window.Audio.prototype = origAudio.prototype;

        const desc = Object.getOwnPropertyDescriptor(HTMLMediaElement.prototype, 'src');
        if (desc && desc.set) {
          Object.defineProperty(HTMLMediaElement.prototype, 'src', {
            configurable: true,
            get: function() { return desc.get.call(this); },
            set: function(v) {
              report(v, 'HTMLMediaElement.src', false);
              attachMediaHooks(this, 'MediaEl');
              return desc.set.call(this, v);
            }
          });
        }

        const origPlay = HTMLMediaElement.prototype.play;
        HTMLMediaElement.prototype.play = function() {
          attachMediaHooks(this, 'MediaPlay');
          const u = this.currentSrc || this.src;
          if (u && !isIgnored(u)) report(u, 'HTMLMediaElement.play', false);
          return origPlay.apply(this, arguments);
        };

        const origFetch = window.fetch;
        window.fetch = async function(input, init) {
          const url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
          if (url && (url.includes('.mp3') || url.includes('.m4a') || url.includes('cloudfront') || url.includes('audiopipe') || url.includes('cdn') || url.includes('.m3u8'))) {
            if (!isIgnored(url)) report(url, 'fetch_req', false);
          }
          const resp = await origFetch.apply(this, arguments);
          try {
            if (url && (url.includes('/api/') || url.includes('clip') || url.includes('stream') || url.includes('cdn') || url.includes('cloudfront'))) {
              const ct = resp.headers ? (resp.headers.get('content-type') || '') : '';
              if (ct.includes('audio/') || url.includes('.mp3') || url.includes('.m4a')) {
                if (resp.ok && !isIgnored(url)) report(url, 'fetch_audio_ok', true);
              } else {
                const clone = resp.clone();
                clone.text().then(txt => {
                  if (txt && txt.length < 30000 && (txt.includes('audio_url') || txt.includes('.mp3') || txt.includes('.m4a') || txt.includes('Policy=') || txt.includes('audiopipe') || url.includes('/api/clip'))) {
                    const matches = txt.match(/https?:\/\/[^"'\s\\]+(?:\.mp3|\.m4a|audiopipe\.suno\.ai|\.m3u8)[^"'\s\\]*/gi);
                    if (matches) {
                      for (const m of matches) report(m.replace(/\\\//g, '/'), 'fetch_json', false);
                    }
                  }
                }).catch(() => {});
              }
            }
          } catch (_) {}
          return resp;
        };

        const origXhrOpen = XMLHttpRequest.prototype.open;
        XMLHttpRequest.prototype.open = function(method, url) {
          this.__cdUrl = url;
          if (typeof url === 'string' && (url.includes('.mp3') || url.includes('.m4a') || url.includes('cloudfront') || url.includes('audiopipe') || url.includes('cdn'))) {
            if (!isIgnored(url)) report(url, 'xhr_open', false);
          }
          this.addEventListener('load', () => {
            try {
              const txt = typeof this.responseText === 'string' ? this.responseText : '';
              if (txt && txt.length < 30000 && (txt.includes('audio_url') || txt.includes('.mp3') || txt.includes('.m4a') || txt.includes('Policy='))) {
                const matches = txt.match(/https?:\/\/[^"'\s\\]+(?:\.mp3|\.m4a|audiopipe\.suno\.ai|\.m3u8)[^"'\s\\]*/gi);
                if (matches) {
                  for (const m of matches) report(m.replace(/\\\//g, '/'), 'xhr_json', false);
                }
              }
            } catch (_) {}
          });
          return origXhrOpen.apply(this, arguments);
        };
      }

      let realTrackPlaying = false;
      document.querySelectorAll('audio, video').forEach(el => {
        el.muted = true;
        const u = el.currentSrc || el.src;
        if (u && !isIgnored(u)) {
          if (!el.paused) realTrackPlaying = true;
          if (u.startsWith('blob:')) {
            extractBlobUrl(u, 'dom_media');
          } else {
            window.ClipDropSunoResolveBridge.onAudioUrlDiscovered(u, 'dom_media', el.readyState >= 2);
          }
        }
      });

      if (!realTrackPlaying && !window.__cdClickedPlay && !window.__cdManualMode) {
        const visibleButtons = Array.from(document.querySelectorAll('button, [role="button"]')).filter(btn => {
          const rect = btn.getBoundingClientRect();
          return rect.width > 12 && rect.height > 12;
        });
        let playCandidates = visibleButtons.filter(btn => {
          const label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '') + ' ' + (btn.innerText || '')).trim().toLowerCase();
          return (label.includes('play') || label.includes('abspielen')) &&
            !label.includes('pause') &&
            !label.includes('playlist');
        });
        if (playCandidates.length === 0 && window.location.pathname.includes('/embed')) {
          playCandidates = visibleButtons.filter(btn => {
            const label = ((btn.getAttribute('aria-label') || '') + ' ' + (btn.getAttribute('title') || '') + ' ' + (btn.innerText || '')).trim().toLowerCase();
            return !label.includes('pause') && !label.includes('share') && !label.includes('teilen') && !label.includes('copy') && !label.includes('like') && btn.querySelector('svg');
          });
        }
        if (playCandidates.length > 0) {
          const target = playCandidates[0];
          window.__cdClickedPlay = true;
          target.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
          target.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
          target.click();
        }
      }
    })();
""".trimIndent()
