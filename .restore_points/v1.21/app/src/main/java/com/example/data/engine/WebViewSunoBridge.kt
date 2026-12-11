package com.example.data.engine

import android.annotation.SuppressLint
import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.movableContentOf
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.io.OutputStream
import java.text.DecimalFormat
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

class WebViewSunoBridge {
    private val _activeTask = MutableStateFlow<WebViewTask?>(null)
    val activeTask: StateFlow<WebViewTask?> = _activeTask.asStateFlow()

    suspend fun resolveWithWebView(
        url: String,
        knownSongUuid: String? = null
    ): WebViewResolveResult {
        logSuno("WebViewBridge", "Starte ResolvePage für $url (knownUuid=$knownSongUuid)")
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
        logSuno("WebViewBridge", "Starte DownloadMp3 für Referer=$refererUrl")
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

    fun cancelActiveTask() {
        val current = _activeTask.value
        when (current) {
            is WebViewTask.ResolvePage -> {
                if (!current.deferred.isCompleted) {
                    current.deferred.completeExceptionally(IOException("Analyse abgebrochen."))
                }
            }
            is WebViewTask.DownloadMp3 -> {
                if (!current.deferred.isCompleted) {
                    current.deferred.completeExceptionally(IOException("Download abgebrochen."))
                }
            }
            null -> Unit
        }
        _activeTask.value = null
    }
}

@Composable
fun SunoWebViewHost(
    task: WebViewTask?,
    onCancelTask: () -> Unit
) {
    when (task) {
        is WebViewTask.ResolvePage -> {
            ResolveWebViewRunner(
                task = task,
                onCancel = onCancelTask
            )
        }

        is WebViewTask.DownloadMp3 -> {
            DownloadWebViewRunner(
                task = task,
                onCancel = onCancelTask
            )
        }

        null -> Unit
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun DownloadWebViewRunner(
    task: WebViewTask.DownloadMp3,
    onCancel: () -> Unit
) {
    var showChallengeDialog by remember(task) { mutableStateOf(false) }

    LaunchedEffect(task) {
        delay(6000L)
        if (!task.deferred.isCompleted) {
            logSuno("WebViewDL", "Timeout >6s -> zeige Autorisierungs-Dialog")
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
                                logSuno("WebViewDL_JS", message)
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
                                    logSuno("WebViewDL", "Chunk-Fehler: ${err.message}")
                                    if (!task.deferred.isCompleted) {
                                        task.deferred.completeExceptionally(err)
                                    }
                                }
                            }

                            @JavascriptInterface
                            fun onDownloadComplete(totalReceived: Long, contentType: String, sourceUrl: String) {
                                logSuno("WebViewDL", "Download komplett: $totalReceived Bytes ($contentType)")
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
                                logSuno("WebViewDL", "Download-Fehler: $message")
                                if (!task.deferred.isCompleted) {
                                    task.deferred.completeExceptionally(IOException("Browser-Download fehlgeschlagen: $message"))
                                }
                            }
                        }

                        addJavascriptInterface(bridge, "ClipDropSunoBridge")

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
                                    if (!isChallenge && started.compareAndSet(false, true)) {
                                        val candidateJson = JSONArray(task.candidateUrls).toString()
                                        val js = """
                                            (async function() {
                                              const urls = $candidateJson;
                                              let lastStatus = 'unknown';
                                              for (const targetUrl of urls) {
                                                for (const credMode of ['omit', 'include']) {
                                                  try {
                                                    window.ClipDropSunoBridge.onLog('fetch ' + targetUrl + ' (cred=' + credMode + ')');
                                                    const resp = await fetch(targetUrl, { credentials: credMode, mode: 'cors' });
                                                    const ct = (resp.headers.get('content-type') || '').toLowerCase();
                                                    const total = Number(resp.headers.get('content-length') || -1);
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
                                                      window.ClipDropSunoBridge.onDownloadChunk(btoa(binary), received, total);
                                                    }
                                                    if (received >= 24576) {
                                                      window.ClipDropSunoBridge.onDownloadComplete(received, ct, targetUrl);
                                                      return;
                                                    }
                                                    lastStatus = 'Empfangene Datei zu klein (' + received + ' Bytes)';
                                                  } catch (e) {
                                                    lastStatus = e.toString();
                                                  }
                                                }
                                              }
                                              window.ClipDropSunoBridge.onDownloadError(lastStatus);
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
                                    logSuno("WebViewDL_HTTP", "HTTP ${errorResponse.statusCode} on ${request.url}")
                                }
                                super.onReceivedHttpError(view, request, errorResponse)
                            }

                            override fun onPageFinished(view: WebView, url: String) {
                                super.onPageFinished(view, url)
                                tryStartDownload(view)
                            }
                        }

                        loadUrl(task.refererUrl)
                    }
                }
            )
        }
    }

    if (showChallengeDialog) {
        val borderColor = Color(0xFF2B3548)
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
                color = DarkSurfaceCard,
                border = BorderStroke(1.dp, borderColor)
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
                                text = "Suno-Download wird autorisiert",
                                style = MaterialTheme.typography.titleMedium,
                                color = TextPrimaryDark
                            )
                            Text(
                                text = "Falls eine Sicherheitsabfrage erscheint, kurz bestätigen.",
                                style = MaterialTheme.typography.bodySmall,
                                color = TextSecondaryDark
                            )
                        }
                        TextButton(
                            onClick = {
                                task.deferred.completeExceptionally(IOException("Download abgebrochen."))
                                onCancel()
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("suno_webview_dl_cancel_button")
                        ) {
                            Text("Abbrechen", color = SunoAmber)
                        }
                    }
                    LinearProgressIndicator(
                        modifier = Modifier.fillMaxWidth(),
                        color = NeonCyan,
                        trackColor = DarkSurfaceElevated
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

internal class PassthroughWebView(context: Context) : WebView(context) {
    @Volatile
    var passThroughTouches: Boolean = false

    override fun dispatchTouchEvent(ev: MotionEvent?): Boolean {
        if (passThroughTouches) return false
        return super.dispatchTouchEvent(ev)
    }
}

@SuppressLint("SetJavaScriptEnabled")
internal fun createConfiguredWebView(context: Context): PassthroughWebView {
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

internal fun logSuno(stage: String, message: String) {
    Log.d("ClipDropSuno", "[$stage] $message")
}

internal fun formatSunoBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 KB"
    val df = DecimalFormat("#0.0")
    return if (bytes >= 1024L * 1024L) {
        "${df.format(bytes / (1024.0 * 1024.0))} MB"
    } else {
        "${(bytes / 1024L).coerceAtLeast(1L)} KB"
    }
}
