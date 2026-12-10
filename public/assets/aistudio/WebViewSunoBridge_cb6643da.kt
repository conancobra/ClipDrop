package com.example.data.network

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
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
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.debug.DiagnosticLogger
import com.example.ui.components.formatBytes
import com.example.ui.theme.StudioAmber
import com.example.ui.theme.StudioBorder
import com.example.ui.theme.StudioDeck
import com.example.ui.theme.StudioTextSecondary
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.atomic.AtomicBoolean

data class WebViewResolveResult(
    val finalUrl: String,
    val songUuid: String?,
    val mp3Url: String?,
    val title: String?,
    val artist: String?,
    val coverImageUrl: String?,
    val tags: String?,
    val durationSeconds: Int?,
    val htmlSnapshot: String?,
    val userAgent: String,
    val decryptedFilePath: String? = null,
    val decryptedMimeType: String? = null
)

data class WebViewDownloadResult(
    val bytesWritten: Long,
    val contentType: String?,
    val sourceUrl: String
)

sealed interface WebViewTask {
    data class ResolvePage(
        val url: String,
        val knownSongUuid: String? = null,
        val deferred: CompletableDeferred<WebViewResolveResult>
    ) : WebViewTask

    data class DownloadMp3(
        val candidateUrls: List<String>,
        val refererUrl: String,
        val outputStream: OutputStream,
        val onProgress: (Long, Long) -> Unit,
        val deferred: CompletableDeferred<WebViewDownloadResult>
    ) : WebViewTask
}

object SunoSessionHeaders {
    @Volatile
    var userAgent: String =
        "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Mobile Safari/537.36"

    fun cookieHeaderFor(url: String): String? {
        return runCatching {
            val manager = CookieManager.getInstance()
            manager.flush()
            val direct = manager.getCookie(url).orEmpty()
            val suno = manager.getCookie("https://suno.com").orEmpty()
            val sunoAi = manager.getCookie("https://suno.ai").orEmpty()
            val cdn1 = manager.getCookie("https://cdn1.suno.ai").orEmpty()
            val cdn2 = manager.getCookie("https://cdn2.suno.ai").orEmpty()
            val audiopipe = manager.getCookie("https://audiopipe.suno.ai").orEmpty()
            val combined = listOf(direct, suno, sunoAi, cdn1, cdn2, audiopipe)
                .filter { it.isNotBlank() }
                .distinct()
                .joinToString("; ")
            combined.takeIf { it.isNotBlank() }
        }.getOrNull()
    }
}

class WebViewSunoBridge(
    private val logger: DiagnosticLogger? = null
) {
    private val _activeTask = MutableStateFlow<WebViewTask?>(null)
    val activeTask: StateFlow<WebViewTask?> = _activeTask.asStateFlow()

    suspend fun resolveWithWebView(
        url: String,
        knownSongUuid: String? = null
    ): WebViewResolveResult {
        logger?.log("WebViewBridge", "Starte ResolvePage für $url (knownUuid=$knownSongUuid)")
        val deferred = CompletableDeferred<WebViewResolveResult>()
        _activeTask.value = WebViewTask.ResolvePage(
            url = url,
            knownSongUuid = knownSongUuid,
            deferred = deferred
        )
        return try {
            deferred.await()
        } finally {
            if ((_activeTask.value as? WebViewTask.ResolvePage)?.deferred === deferred) {
                _activeTask.value = null
            }
        }
    }

    suspend fun downloadMp3WithWebView(
        candidateUrls: List<String>,
        refererUrl: String,
        outputStream: OutputStream,
        onProgress: (Long, Long) -> Unit
    ): WebViewDownloadResult {
        logger?.log("WebViewBridge", "Starte DownloadMp3 für Referer=$refererUrl, Kandidaten=$candidateUrls")
        val deferred = CompletableDeferred<WebViewDownloadResult>()
        _activeTask.value = WebViewTask.DownloadMp3(
            candidateUrls = candidateUrls,
            refererUrl = refererUrl,
            outputStream = outputStream,
            onProgress = onProgress,
            deferred = deferred
        )
        return try {
            deferred.await()
        } finally {
            if ((_activeTask.value as? WebViewTask.DownloadMp3)?.deferred === deferred) {
                _activeTask.value = null
            }
        }
    }
}

@Composable
fun SunoWebViewHost(
    task: WebViewTask?,
    logger: DiagnosticLogger? = null,
    onCancelTask: () -> Unit
) {
    when (task) {
        is WebViewTask.ResolvePage -> {
            ResolveWebViewRunner(
                task = task,
                logger = logger,
                onCancel = onCancelTask
            )
        }

        is WebViewTask.DownloadMp3 -> {
            DownloadWebViewRunner(
                task = task,
                logger = logger,
                onCancel = onCancelTask
            )
        }

        null -> Unit
    }
}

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
    val lower = url.lowercase()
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
    val lower = url.lowercase()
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
private fun ResolveWebViewRunner(
    task: WebViewTask.ResolvePage,
    logger: DiagnosticLogger?,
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
                logger?.log("WebViewResolve", "Timeout (${elapsed}ms, mseActive=${st?.mseActive}) -> öffne interaktiven Dialog")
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
                wv.evaluateJavascript("window.__tpManualMode = true; window.dispatchEvent(new Event('resize'));", null)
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
                    logger?.log("WebViewResolve", "UA=${settings.userAgentString}")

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
                            .find(value)?.value?.lowercase()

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
                            logger?.log(
                                "WebViewResolve",
                                "Fertig: finalUrl=${result.finalUrl}, uuid=${result.songUuid}, mp3Url=${result.mp3Url}, decrypted=${result.decryptedFilePath != null}, title=${result.title}"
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
                            logger?.log("WebViewResolveJS", msg)
                        }

                        @JavascriptInterface
                        fun onDecryptedBlobStart(totalBytes: Long, mimeType: String, magicHex: String, magicAscii: String) {
                            synchronized(blobLock) {
                                runCatching { activeBlobOut?.close() }
                                activeBlobOut = null
                                runCatching { activeBlobFile?.delete() }
                                val f = File(ctx.cacheDir, "tp_wv_dec_${System.currentTimeMillis()}.bin")
                                activeBlobFile = f
                                activeBlobOut = FileOutputStream(f, false)
                            }
                            logger?.log(
                                "DecryptedBlob",
                                "Start: total=$totalBytes, mime='$mimeType', magic=$magicHex ($magicAscii)"
                            )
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
                                logger?.log(
                                    "DecryptedBlob",
                                    "Fertig: ${finishedFile.length()} Bytes (expected=$totalBytes, mime='$mimeType') -> ${finishedFile.name}"
                                )
                                state.decryptedFilePath = finishedFile.absolutePath
                                state.decryptedMimeType = mimeType.takeIf { it.isNotBlank() }
                                if (state.latestMp3Url == null) {
                                    state.latestMp3Url = state.latestUuid?.let { "https://suno.com/embed/$it" } ?: state.latestUrl
                                }
                                mainHandler.post { tryCompleteIfReady(forceConfirmed = true) }
                            } else {
                                logger?.log("DecryptedBlob", "Verworfen: Datei zu klein (${finishedFile?.length() ?: 0} Bytes)")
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
                            logger?.log("DecryptedBlobErr", msg)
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
                            logger?.log(
                                "MSEProgress",
                                "bytes=$totalBytes, buffered=${bufferedSec}s/${if (durationSec > 0) "${durationSec}s" else "?"}"
                            )
                        }

                        @JavascriptInterface
                        fun onAudioUrlDiscovered(url: String, source: String, confirmedPlayable: Boolean) {
                            if (isIgnoredPlaceholderAudio(url)) {
                                logger?.log("WebViewSpy", "[$source] Ignoriere Platzhalter: $url")
                                return
                            }
                            logger?.log("WebViewSpy", "[$source|confirmed=$confirmedPlayable] url=$url")
                            if (isUsableAudioCandidate(url) && url !in state.failedAudioUrls) {
                                recordAudioUrl(url)
                                val waitForBlobDecryption = (confirmedPlayable && source == "fetch_audio_ok") ||
                                    isEncryptedOrMseStreamUrl(url)
                                if (waitForBlobDecryption) {
                                    if (!state.httpConfirmDelayScheduled) {
                                        state.httpConfirmDelayScheduled = true
                                        mainHandler.postDelayed({
                                            if (!completed.get() && !state.mseActive && state.decryptedFilePath == null) {
                                                logger?.log("WebViewResolve", "Blob-Wartefenster (6s) abgelaufen -> Fallback auf URL")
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
                    addJavascriptInterface(bridge, "TonePullResolveBridge")

                    val spyAndAutoPlayScript = """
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
                              window.TonePullResolveBridge.onBridgeLog(label + ' bytes=' + u8.length + ', mime=' + mimeType + ', head=' + headHex + ' (' + headAscii + ')');
                              if (headAscii.trim().startsWith('<') || headAscii.trim().startsWith('{')) {
                                window.TonePullResolveBridge.onDecryptedBlobError('Kein Audio-Header: ' + headAscii);
                                return false;
                              }
                              window.TonePullResolveBridge.onDecryptedBlobStart(u8.length, mimeType || '', headHex, headAscii);
                              const chunkSize = 98304;
                              for (let off = 0; off < u8.length; off += chunkSize) {
                                const slice = u8.subarray(off, Math.min(off + chunkSize, u8.length));
                                window.TonePullResolveBridge.onDecryptedBlobChunk(uint8ToBase64(slice));
                              }
                              window.TonePullResolveBridge.onDecryptedBlobComplete(u8.length, mimeType || '');
                              return true;
                            } catch (err) {
                              window.TonePullResolveBridge.onDecryptedBlobError(String(err));
                              return false;
                            }
                          };

                          const extractBlobUrl = async (blobUrl, trigger) => {
                            if (!blobUrl || typeof blobUrl !== 'string' || !blobUrl.startsWith('blob:')) return;
                            if (window.__tpExtractingBlob || window.__tpExtractedBlob) return;
                            const storedBlob = window.__tpBlobs && window.__tpBlobs[blobUrl];
                            if (storedBlob && storedBlob instanceof Blob) {
                              if (storedBlob.size < 24000) return;
                              if ((storedBlob.type || '').toLowerCase().startsWith('image/')) return;
                              window.__tpExtractingBlob = true;
                              try {
                                const buf = await storedBlob.arrayBuffer();
                                if (sendArrayBufferToKotlin(new Uint8Array(buf), storedBlob.type || 'audio/mp4', 'Blob(' + trigger + ')')) {
                                  window.__tpExtractedBlob = true;
                                }
                              } catch (e) {
                                window.TonePullResolveBridge.onDecryptedBlobError('storedBlob.arrayBuffer: ' + e);
                              } finally {
                                window.__tpExtractingBlob = false;
                              }
                              return;
                            }

                            const msRec = window.__tpMediaSources && window.__tpMediaSources[blobUrl];
                            if (msRec) {
                              window.TonePullResolveBridge.onBridgeLog('MediaSource erkannt bei ' + trigger + ', chunks=' + msRec.chunks.length + ', mime=' + msRec.mime);
                              return;
                            }

                            window.__tpExtractingBlob = true;
                            try {
                              const r = await fetch(blobUrl);
                              const b = await r.blob();
                              if (b && b.size >= 24000 && !(b.type || '').toLowerCase().startsWith('image/')) {
                                const buf = await b.arrayBuffer();
                                if (sendArrayBufferToKotlin(new Uint8Array(buf), b.type || 'audio/mp4', 'FetchBlob(' + trigger + ')')) {
                                  window.__tpExtractedBlob = true;
                                }
                              }
                            } catch (e) {
                              window.TonePullResolveBridge.onBridgeLog('fetch(blob) Fehler: ' + e);
                            } finally {
                              window.__tpExtractingBlob = false;
                            }
                          };

                          if (!window.__tpSpyInstalled) {
                            window.__tpSpyInstalled = true;
                            window.__tpBlobs = window.__tpBlobs || {};
                            window.__tpMediaSources = window.__tpMediaSources || {};

                            const origCreateObjectURL = URL.createObjectURL.bind(URL);
                            URL.createObjectURL = function(obj) {
                              const url = origCreateObjectURL(obj);
                              try {
                                if (obj instanceof Blob) {
                                  window.__tpBlobs[url] = obj;
                                  window.TonePullResolveBridge.onBridgeLog('createObjectURL(Blob): size=' + obj.size + ', type=' + obj.type);
                                  if (obj.size >= 100000 && !(obj.type || '').toLowerCase().startsWith('image/')) {
                                    setTimeout(() => extractBlobUrl(url, 'createObjectURL'), 20);
                                  }
                                } else if (typeof MediaSource !== 'undefined' && obj instanceof MediaSource) {
                                  const rec = { ms: obj, sb: null, chunks: [], mime: '', totalLen: 0, flushed: false, pumpStarted: false, lastAppendAt: Date.now(), lastProgressLogAt: 0 };
                                  window.__tpMediaSources[url] = rec;
                                  const flushMse = (why) => {
                                    if (rec.flushed || rec.chunks.length === 0 || rec.totalLen < 24000) return;
                                    rec.flushed = true;
                                    window.TonePullResolveBridge.onBridgeLog('MSE flush (' + why + '): chunks=' + rec.chunks.length + ', bytes=' + rec.totalLen);
                                    const combined = new Uint8Array(rec.totalLen);
                                    let pos = 0;
                                    for (const c of rec.chunks) {
                                      combined.set(c, pos);
                                      pos += c.length;
                                    }
                                    if (sendArrayBufferToKotlin(combined, rec.mime || 'audio/mp4', 'MSE(' + why + ')')) {
                                      window.__tpExtractedBlob = true;
                                    }
                                  };
                                  const startMsePump = () => {
                                    if (rec.pumpStarted) return;
                                    rec.pumpStarted = true;
                                    const pumpTimer = setInterval(() => {
                                      try {
                                        if (rec.flushed || window.__tpExtractedBlob) {
                                          clearInterval(pumpTimer);
                                          return;
                                        }
                                        const now = Date.now();
                                        const idleMs = now - rec.lastAppendAt;
                                        let mediaEl = window.__tpLastMediaEl || null;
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
                                            window.TonePullResolveBridge.onMseProgress(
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
                                              window.TonePullResolveBridge.onBridgeLog(
                                                'MSE pump seek -> ' + targetTime.toFixed(1) + 's / ' + (Number.isFinite(dur) ? dur.toFixed(1) : '?') + 's (bytes=' + rec.totalLen + ')'
                                              );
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
                                      } catch (e) {
                                        window.TonePullResolveBridge.onBridgeLog('MSE pump Err: ' + e);
                                      }
                                    }, 180);
                                  };
                                  const origAddSb = obj.addSourceBuffer.bind(obj);
                                  obj.addSourceBuffer = function(mime) {
                                    rec.mime = mime || '';
                                    window.TonePullResolveBridge.onBridgeLog('MediaSource.addSourceBuffer: ' + mime);
                                    window.TonePullResolveBridge.onMseProgress(0, 0, -1);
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
                                        if (rec.chunks.length <= 4 || rec.chunks.length % 12 === 0) {
                                          window.TonePullResolveBridge.onBridgeLog('MSE appendBuffer #' + rec.chunks.length + ' +' + copy.length + ' (total=' + rec.totalLen + ')');
                                        }
                                        startMsePump();
                                      } catch (_) {}
                                      return origAppend(buf);
                                    };
                                    return sb;
                                  };
                                  const origEos = obj.endOfStream.bind(obj);
                                  obj.endOfStream = function() {
                                    window.TonePullResolveBridge.onBridgeLog('MediaSource.endOfStream (total=' + rec.totalLen + ')');
                                    flushMse('endOfStream');
                                    return origEos.apply(this, arguments);
                                  };
                                  rec.flushMse = flushMse;
                                  window.TonePullResolveBridge.onBridgeLog('createObjectURL(MediaSource): ' + url);
                                }
                              } catch (_) {}
                              return url;
                            };

                            const origRevokeObjectURL = URL.revokeObjectURL.bind(URL);
                            URL.revokeObjectURL = function(url) {
                              if (window.__tpBlobs && window.__tpBlobs[url]) {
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
                                    window.TonePullResolveBridge.onAudioUrlDiscovered(u, src, !!confirmed);
                                  }
                                }
                              } catch (_) {}
                            };
                            const attachMediaHooks = (el, srcTag) => {
                              try {
                                if (!el) return;
                                window.__tpLastMediaEl = el;
                                if (el.__tpHooked) return;
                                el.__tpHooked = true;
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
                                    window.TonePullResolveBridge.onBridgeLog('fetch_audio ' + url + ' (' + resp.status + ', ct=' + ct + ')');
                                    if (resp.ok && !isIgnored(url)) report(url, 'fetch_audio_ok', true);
                                  } else {
                                    const clone = resp.clone();
                                    clone.text().then(txt => {
                                      if (txt && txt.length < 30000 && (txt.includes('audio_url') || txt.includes('.mp3') || txt.includes('.m4a') || txt.includes('Policy=') || txt.includes('audiopipe') || url.includes('/api/clip'))) {
                                        window.TonePullResolveBridge.onBridgeLog('fetch_resp ' + url + ' (' + resp.status + '): ' + txt.slice(0, 320));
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
                              this.__tpUrl = url;
                              if (typeof url === 'string' && (url.includes('.mp3') || url.includes('.m4a') || url.includes('cloudfront') || url.includes('audiopipe') || url.includes('cdn'))) {
                                if (!isIgnored(url)) report(url, 'xhr_open', false);
                              }
                              this.addEventListener('load', () => {
                                try {
                                  const txt = typeof this.responseText === 'string' ? this.responseText : '';
                                  if (txt && txt.length < 30000 && (txt.includes('audio_url') || txt.includes('.mp3') || txt.includes('.m4a') || txt.includes('Policy='))) {
                                    window.TonePullResolveBridge.onBridgeLog('xhr_resp ' + this.__tpUrl + ' (' + this.status + '): ' + txt.slice(0, 320));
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
                                window.TonePullResolveBridge.onAudioUrlDiscovered(u, 'dom_media', el.readyState >= 2);
                              }
                            }
                          });

                          if (!realTrackPlaying && !window.__tpClickedPlay && !window.__tpManualMode) {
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
                              const lbl = (target.getAttribute('aria-label') || target.innerText || 'embed_svg_play').trim();
                              window.__tpClickedPlay = true;
                              window.TonePullResolveBridge.onBridgeLog('Klicke Play-Button (' + playCandidates.length + '): ' + lbl);
                              target.dispatchEvent(new MouseEvent('mousedown', { bubbles: true, cancelable: true }));
                              target.dispatchEvent(new MouseEvent('mouseup', { bubbles: true, cancelable: true }));
                              target.click();
                            }
                          }
                        })();
                    """.trimIndent()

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

                                logger?.log(
                                    "WebViewDom",
                                    "href=$href, uuid=${state.latestUuid}, isChallenge=$isChallenge, mp3=${state.latestMp3Url}, mse=${state.mseActive}, htmlLen=${html.length}"
                                )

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
                                        logger?.log("WebViewResolve", "Noch kein Audio-Stream nach 3.5s -> wechsle zu: $fallbackUrl")
                                        view.loadUrl(fallbackUrl)
                                    } else if (now - state.lastPlayClickAt > 2000L) {
                                        state.lastPlayClickAt = now
                                        view.evaluateJavascript("window.__tpClickedPlay = false;", null)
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
                                logger?.log("WebViewResolve", "Blockiere App-Upsell/DeepLink: $reqUrl")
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
                            logger?.log("WebViewResolve", "onPageStarted: $url")
                            val manualFlag = if (state.interactiveMode) "window.__tpManualMode = true;" else ""
                            view.evaluateJavascript("$manualFlag\n$spyAndAutoPlayScript", null)
                            super.onPageStarted(view, url, favicon)
                        }

                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse
                        ) {
                            val reqUrl = request.url.toString()
                            if (request.isForMainFrame || reqUrl.contains("suno", ignoreCase = true)) {
                                logger?.log(
                                    "WebViewResolveHTTP",
                                    "HTTP ${errorResponse.statusCode} (main=${request.isForMainFrame}) -> $reqUrl"
                                )
                            }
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
                                logger?.log(
                                    "WebViewResolveErr",
                                    "NetError ${error.errorCode}: ${error.description} -> ${request.url}"
                                )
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
                                logger?.log("WebViewResolveInt", "Request: $reqUrl")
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
                            logger?.log("WebViewResolve", "onPageFinished: $url")
                            val uuid = state.latestUuid
                            if (state.sawAuthPage &&
                                uuid != null &&
                                !isAuthOrLoginUrl(url) &&
                                (url.contains("suno.com", ignoreCase = true) || url.contains("suno.ai", ignoreCase = true)) &&
                                !url.contains(uuid, ignoreCase = true)
                            ) {
                                state.sawAuthPage = false
                                val songUrl = "https://suno.com/song/$uuid"
                                logger?.log("WebViewResolve", "Login abgeschlossen -> navigiere zurück zum Song: $songUrl")
                                view.loadUrl(songUrl)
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
                    logger?.log("WebViewResolve", "loadUrl($initialUrl)")
                    loadUrl(initialUrl)
                }
            }
        )
        }
    }

    if (showInteractiveChallenge) {
        Dialog(
            onDismissRequest = {
                logger?.log("WebViewResolve", "Dialog vom Nutzer geschlossen")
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
                color = StudioDeck,
                border = BorderStroke(1.dp, StudioBorder)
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
                                text = "Suno-Player im Studio-Browser",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            val subtitleText = if (isMseStreaming) {
                                "Audio-Stream wird geladen… (${formatBytes(mseProgressBytes)})"
                            } else {
                                "Melde dich bei Bedarf an und tippe auf Play – danach startet der Abruf automatisch."
                            }
                            Text(
                                text = subtitleText,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (isMseStreaming) StudioAmber else StudioTextSecondary
                            )
                        }
                        TextButton(
                            onClick = {
                                logger?.log("WebViewResolve", "Abbrechen geklickt")
                                task.deferred.completeExceptionally(IOException("Sicherheitsprüfung abgebrochen."))
                                onCancel()
                            },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Text("Abbrechen", color = StudioAmber)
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
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Zurück",
                                tint = StudioTextSecondary
                            )
                        }
                        IconButton(
                            onClick = { webViewHolder[0]?.reload() },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Neu laden",
                                tint = StudioTextSecondary
                            )
                        }
                        val songUuid = resolveStateHolder[0]?.latestUuid ?: task.knownSongUuid
                        if (songUuid != null) {
                            OutlinedButton(
                                onClick = {
                                    webViewHolder[0]?.loadUrl("https://suno.com/song/$songUuid")
                                },
                                modifier = Modifier.minimumInteractiveComponentSize(),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, StudioBorder),
                                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp)
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.MusicNote,
                                    contentDescription = null,
                                    tint = StudioAmber,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text(
                                    text = "Song-Seite",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }

                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = StudioAmber,
                        trackColor = StudioBorder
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

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun DownloadWebViewRunner(
    task: WebViewTask.DownloadMp3,
    logger: DiagnosticLogger?,
    onCancel: () -> Unit
) {
    var showChallengeDialog by remember(task) { mutableStateOf(false) }

    LaunchedEffect(task) {
        delay(6000L)
        if (!task.deferred.isCompleted) {
            logger?.log("WebViewDL", "Timeout >6s -> zeige Autorisierungs-Dialog")
            showChallengeDialog = true
        }
    }

    val webViewHolder = remember(task) { arrayOfNulls<PassthroughWebView>(1) }
    val mainHandler = remember(task) { Handler(Looper.getMainLooper()) }
    val pollRunnableHolder = remember(task) { arrayOfNulls<Runnable>(1) }

    LaunchedEffect(showChallengeDialog) {
        webViewHolder[0]?.let { wv ->
            wv.passThroughTouches = !showChallengeDialog
            wv.isFocusable = showChallengeDialog
            wv.isFocusableInTouchMode = showChallengeDialog
            wv.importantForAccessibility = if (showChallengeDialog) {
                View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
            } else {
                View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            if (showChallengeDialog) {
                wv.evaluateJavascript("window.dispatchEvent(new Event('resize'));", null)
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
                        passThroughTouches = !showChallengeDialog
                        isFocusable = showChallengeDialog
                        isFocusableInTouchMode = showChallengeDialog
                        importantForAccessibility = if (showChallengeDialog) {
                            View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
                        } else {
                            View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                        }
                        val started = AtomicBoolean(false)

                        val bridge = object {
                            @JavascriptInterface
                            fun onLog(message: String) {
                                logger?.log("WebViewDL_JS", message)
                            }

                            @JavascriptInterface
                            fun onDownloadChunk(base64Chunk: String, receivedBytes: Long, totalBytes: Long) {
                                runCatching {
                                    val bytes = Base64.decode(base64Chunk, Base64.DEFAULT)
                                    synchronized(task.outputStream) {
                                        task.outputStream.write(bytes)
                                    }
                                    task.onProgress(receivedBytes, totalBytes)
                                }.onFailure { err ->
                                    logger?.log("WebViewDL", "Chunk-Fehler: ${err.message}")
                                    if (!task.deferred.isCompleted) {
                                        task.deferred.completeExceptionally(err)
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun onDownloadComplete(totalReceived: Long, contentType: String, sourceUrl: String) {
                                logger?.log("WebViewDL", "Download komplett: $totalReceived Bytes ($contentType) von $sourceUrl")
                                runCatching {
                                    synchronized(task.outputStream) {
                                        task.outputStream.flush()
                                    }
                                }
                                if (!task.deferred.isCompleted) {
                                    task.deferred.complete(
                                        WebViewDownloadResult(
                                            bytesWritten = totalReceived,
                                            contentType = contentType.takeIf { it.isNotBlank() },
                                            sourceUrl = sourceUrl
                                        )
                                    )
                                }
                            }

                            @JavascriptInterface
                            fun onDownloadError(message: String) {
                                logger?.log("WebViewDL", "Download-Fehler: $message")
                                if (!task.deferred.isCompleted) {
                                    task.deferred.completeExceptionally(IOException("Browser-Download fehlgeschlagen: $message"))
                                }
                            }
                        }

                    addJavascriptInterface(bridge, "TonePullBridge")

                    fun tryStartDownload(view: WebView) {
                        if (started.get() || task.deferred.isCompleted) return
                        val checkReadyScript = """
                            (function() {
                              const html = document.documentElement ? document.documentElement.outerHTML : '';
                              return JSON.stringify({
                                href: window.location.href,
                                isChallenge: html.includes('Just a moment') || html.includes('cf-turnstile') || html.includes('Checking your browser'),
                                len: html.length
                              });
                            })();
                        """.trimIndent()
                        view.evaluateJavascript(checkReadyScript) { readyRaw ->
                            runCatching {
                                val unwrapped = JSONObject("{\"v\":$readyRaw}").getString("v")
                                val json = JSONObject(unwrapped)
                                val isChallenge = json.optBoolean("isChallenge", true)
                                val href = json.optString("href", "")
                                logger?.log("WebViewDL", "PageState href=$href, isChallenge=$isChallenge, len=${json.optInt("len")}")
                                if (!isChallenge && started.compareAndSet(false, true)) {
                                    val candidateJson = JSONArray(task.candidateUrls).toString()
                                    val js = """
                                        (async function() {
                                          const urls = $candidateJson;
                                          let lastStatus = 'unknown';
                                          for (const targetUrl of urls) {
                                            for (const credMode of ['omit', 'include']) {
                                              try {
                                                window.TonePullBridge.onLog('fetch ' + targetUrl + ' (cred=' + credMode + ')');
                                                const resp = await fetch(targetUrl, { credentials: credMode, mode: 'cors' });
                                                const ct = (resp.headers.get('content-type') || '').toLowerCase();
                                                const total = Number(resp.headers.get('content-length') || -1);
                                                window.TonePullBridge.onLog('-> HTTP ' + resp.status + ' ct=' + (ct || 'none') + ' len=' + total);
                                                if (!resp.ok) {
                                                  lastStatus = 'HTTP ' + resp.status;
                                                  continue;
                                                }
                                                if (ct.includes('text/html') || ct.includes('application/xml') || ct.includes('text/xml') || ct.includes('application/json')) {
                                                  lastStatus = 'Ungültiger Content-Type: ' + ct;
                                                  continue;
                                                }
                                                if (total > 0 && total < 24576) {
                                                  lastStatus = 'Audio-Datei zu klein (' + total + ' Bytes)';
                                                  continue;
                                                }
                                                const reader = resp.body.getReader();
                                                let received = 0;
                                                while (true) {
                                                  const { done, value } = await reader.read();
                                                  if (done) break;
                                                  received += value.length;
                                                  let binary = '';
                                                  const chunkSize = 0x8000;
                                                  for (let i = 0; i < value.length; i += chunkSize) {
                                                    binary += String.fromCharCode.apply(null, value.subarray(i, i + chunkSize));
                                                  }
                                                  window.TonePullBridge.onDownloadChunk(btoa(binary), received, total);
                                                }
                                                if (received >= 24576) {
                                                  window.TonePullBridge.onDownloadComplete(received, ct, targetUrl);
                                                  return;
                                                }
                                                lastStatus = 'Empfangene Datei zu klein (' + received + ' Bytes)';
                                              } catch (e) {
                                                window.TonePullBridge.onLog('-> Exception: ' + e.toString());
                                                lastStatus = e.toString();
                                              }
                                            }
                                          }
                                          window.TonePullBridge.onDownloadError(lastStatus);
                                        })();
                                    """.trimIndent()
                                    view.evaluateJavascript(js, null)
                                }
                            }
                        }
                    }

                    val pollRunnable = object : Runnable {
                        override fun run() {
                            if (!started.get() && !task.deferred.isCompleted) {
                                tryStartDownload(this@apply)
                                mainHandler.postDelayed(this, 1100L)
                            }
                        }
                    }
                    pollRunnableHolder[0] = pollRunnable
                    mainHandler.postDelayed(pollRunnable, 1100L)

                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun onReceivedHttpError(
                            view: WebView,
                            request: WebResourceRequest,
                            errorResponse: WebResourceResponse
                        ) {
                            if (request.isForMainFrame) {
                                logger?.log("WebViewDL_HTTP", "HTTP ${errorResponse.statusCode} on ${request.url}")
                            }
                            super.onReceivedHttpError(view, request, errorResponse)
                        }

                        override fun onPageFinished(view: WebView, url: String) {
                            logger?.log("WebViewDL", "onPageFinished: $url")
                            super.onPageFinished(view, url)
                            tryStartDownload(view)
                        }
                    }

                    logger?.log("WebViewDL", "loadUrl(${task.refererUrl})")
                    loadUrl(task.refererUrl)
                }
            }
        )
        }
    }

    if (showChallengeDialog) {
        Dialog(
            onDismissRequest = {
                task.deferred.completeExceptionally(IOException("Download abgebrochen."))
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
                color = StudioDeck,
                border = BorderStroke(1.dp, StudioBorder)
            ) {
                Column(modifier = Modifier.fillMaxSize()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "MP3-Download wird autorisiert",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Falls eine Sicherheitsabfrage erscheint, kurz bestätigen.",
                                style = MaterialTheme.typography.bodySmall,
                                color = StudioTextSecondary
                            )
                        }
                        TextButton(
                            onClick = {
                                task.deferred.completeExceptionally(IOException("Download abgebrochen."))
                                onCancel()
                            },
                            modifier = Modifier.minimumInteractiveComponentSize()
                        ) {
                            Text("Abbrechen", color = StudioAmber)
                        }
                    }
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = StudioAmber,
                        trackColor = StudioBorder
                    )
                    Spacer(modifier = Modifier.height(4.dp))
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

private class PassthroughWebView(context: Context) : WebView(context) {
    @Volatile
    var passThroughTouches: Boolean = false

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (passThroughTouches) return false
        return super.dispatchTouchEvent(ev)
    }
}

@SuppressLint("SetJavaScriptEnabled")
private fun createConfiguredWebView(context: Context): PassthroughWebView {
    return PassthroughWebView(context).apply {
        val webView = this
        onResume()
        layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        )
        setInitialScale(0)
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }
        settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            loadsImagesAutomatically = true
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportZoom(true)
            builtInZoomControls = true
            displayZoomControls = false
            textZoom = 100
            mediaPlaybackRequiresUserGesture = false
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
    }
}
