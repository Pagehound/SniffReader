package codes.noli.sniffreader.reader

import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.view.KeyEvent
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProxyConfig
import androidx.webkit.ProxyController
import androidx.webkit.WebViewFeature
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.ByteArrayInputStream
import java.io.InputStream
import kotlin.coroutines.resume

/**
 * No page view gets to the internet: whatever isn't answered by [RenderGuard] goes to a proxy that doesn't exist. Has to
 * come before the first book. The guard alone isn't enough: Readium starts to load a chapter just before it's in place,
 * so the chapter itself can come without the guard's rules, and a script's WebSocket never comes by there at all.
 * Comes back when it's done. Should Android never say so, she can read all the same.
 */
suspend fun keepPagesOffline() {
    if (!WebViewFeature.isFeatureSupported(WebViewFeature.PROXY_OVERRIDE)) return // Older than 2018. The guard's rules are all there is.
    val nowhere = ProxyConfig.Builder().addProxyRule("127.0.0.1:1").removeImplicitRules().build()
    withTimeoutOrNull(1_000) {
        suspendCancellableCoroutine { done -> ProxyController.getInstance().setProxyOverride(nowhere, Runnable::run) { if (done.isActive) done.resume(Unit) } }
    } ?: SrLog.w("reader", "pages may not be offline yet")
}

/**
 * Readium's own client, plus what it lacks. Without it the whole app dies when Android stops the process that
 * draws the pages, which it does when memory runs low.
 */
class RenderGuard(
    private val inner: WebViewClient, private val picture: (url: String, wait: Long) -> InputStream?, private val onGone: (WebView) -> Unit,
    private val now: () -> Long = SystemClock::elapsedRealtime,
) : WebViewClient() {
    /** When the chapter began to load. */
    @Volatile private var since = now()
    @Volatile private var finished = false

    override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean { onGone(view); return true }

    override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) = inner.shouldOverrideUrlLoading(view, request)
    override fun shouldOverrideKeyEvent(view: WebView, event: KeyEvent) = inner.shouldOverrideKeyEvent(view, event)
    override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) = inner.onPageStarted(view, url, favicon)
    override fun onPageFinished(view: WebView, url: String?) { finished = true; inner.onPageFinished(view, url) }
    override fun onPageCommitVisible(view: WebView, url: String?) = inner.onPageCommitVisible(view, url)
    /** Whatever isn't in the book stays out. Pictures with https, and nothing else, may come in when she allows it in Settings. */
    override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? = when {
        request.url.scheme !in WEB -> inner.shouldInterceptRequest(view, request)
        request.url.host in BOOK -> (if (request.url.scheme == "https" && request.url.port == -1) inner.shouldInterceptRequest(view, request) else null)
            ?.apply { responseHeaders = responseHeaders.orEmpty() + SCRIPTS } ?: nothing()
        else -> if (isPicture(request)) fromInternet(request.url) else nothing()
    }.also { if (request.isForMainFrame) { since = now(); finished = false } }

    /**
     * The page only shows when every picture is there or given up. So they share one deadline, well before the reader's own.
     * Later ones hold up nothing: a book can ask for a picture only when she comes near it.
     */
    private fun fromInternet(url: Uri): WebResourceResponse {
        val left = if (finished) PICTURES else since + PICTURES - now()
        // Even without time left: it may be here already, or else it is when she opens the book again.
        return picture(url.toString(), left.coerceAtLeast(0))?.let { WebResourceResponse(kind(url), null, it) } ?: nothing()
    }

    /** The page view finds out by itself which kind it is, but not when it's an SVG. Wikipedia has PNGs called "x.svg.png", and formulas under "/svg/". */
    private fun kind(url: Uri) = url.path.orEmpty().lowercase().let { if ("svg" in it && it.substringAfterLast('.') !in BITMAPS) "image/svg+xml" else "image/jpeg" }

    private fun nothing() = WebResourceResponse("text/plain", "utf-8", 404, "Not in the book", emptyMap(), ByteArrayInputStream(ByteArray(0)))

    private fun isPicture(r: WebResourceRequest) = r.url.scheme == "https" && r.method == "GET" && !r.isForMainFrame && r.requestHeaders.entries.any { (k, v) -> k.equals("Accept", ignoreCase = true) && v.startsWith("image/") }

    private companion object {
        const val PICTURES = 3_000L
        val BITMAPS = setOf("png", "jpg", "jpeg", "gif", "webp", "avif", "bmp")
        val WEB = setOf("http", "https")
        /** Readium's names for the book itself and for its own files. */
        val BOOK = setOf("readium_package", "readium_assets")
        /**
         * For old page views, where [keepPagesOffline] does nothing. Neither closes everything: a book made for it could still
         * get a few words out with WebRTC or a name lookup, and with the address of a picture when those are allowed.
         */
        val SCRIPTS = "Content-Security-Policy" to "connect-src 'self' https://readium_package https://readium_assets"
    }

    override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) = inner.onReceivedError(view, request, error)
    override fun onReceivedHttpError(view: WebView, request: WebResourceRequest, response: WebResourceResponse) = inner.onReceivedHttpError(view, request, response)
}
