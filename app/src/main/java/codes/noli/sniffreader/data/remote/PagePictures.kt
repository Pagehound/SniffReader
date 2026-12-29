package codes.noli.sniffreader.data.remote

import codes.noli.sniffreader.BuildConfig
import okhttp3.Cache
import okhttp3.CacheControl
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dispatcher
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * The pictures on the internet that a book links to. The page view doesn't get them by itself: it waits for as long as a
 * slow server likes, and the book doesn't open. One that comes too late is there the next time.
 */
class PagePictures(http: OkHttpClient, folder: File) {
    private val cache = Cache(folder, 50L * 1024 * 1024)
    // Each one is in memory for a moment, twice. So there are only a few at once, and one host can't take every turn.
    private val http = http.newBuilder().cache(cache).callTimeout(30, TimeUnit.SECONDS)
        .dispatcher(Dispatcher().apply { maxRequests = 8; maxRequestsPerHost = 4 }).build()

    /** Comes back at once, but not on the main thread. Whoever reads it waits for the picture, for [wait] ms from now at most, and gets an [IOException] then. */
    fun get(address: String, wait: Long): InputStream? {
        val url = address.toHttpUrlOrNull() ?: return null
        val until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(wait)
        val got = CompletableFuture<ByteArray>()
        val request = Request.Builder().url(url).header("User-Agent", "SniffReader/${BuildConfig.VERSION_NAME}")
        // One that's here already doesn't have to queue behind a server that says nothing.
        runCatching { http.newCall(request.cacheControl(HERE).build()).execute().use(::bytes) }.onSuccess { return it.inputStream() }
        http.newCall(request.cacheControl(ANY_AGE).build()).enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) { got.completeExceptionally(e) }
            override fun onResponse(call: Call, response: Response) {
                // Whatever goes wrong, too little memory for one: it's only a picture.
                try { got.complete(response.use(::bytes)) } catch (e: Throwable) { got.completeExceptionally(e) }
            }
        })
        return object : InputStream() {
            private val picture by lazy {
                try { ByteArrayInputStream(got.get(until - System.nanoTime(), TimeUnit.NANOSECONDS)) } catch (e: Exception) { throw IOException("no picture", e) }
            }
            override fun read() = picture.read()
            override fun read(b: ByteArray, off: Int, len: Int) = picture.read(b, off, len)
        }
    }

    private fun bytes(r: Response): ByteArray {
        if (!r.isSuccessful) throw IOException("the server answered ${r.code}")
        val source = r.body.source()
        if (source.request(LARGEST + 1)) throw IOException("too large")
        return source.readByteArray()
    }

    fun forget() {
        http.dispatcher.cancelAll() // Or one still on its way would be kept after all.
        try { cache.evictAll() } catch (_: IOException) { /* Android clears this folder too, when it needs the space. */ }
    }

    private companion object {
        const val LARGEST = 5L * 1024 * 1024
        val ANY_AGE = CacheControl.Builder().maxStale(Int.MAX_VALUE, TimeUnit.SECONDS).build()
        val HERE = CacheControl.Builder().maxStale(Int.MAX_VALUE, TimeUnit.SECONDS).onlyIfCached().build()
    }
}
