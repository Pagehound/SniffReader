package codes.noli.sniffreader.log

import android.util.Log
import java.io.File
import java.time.LocalDateTime
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** Logcat plus a small rolling file she can share from Settings. Never log passwords or book text. */
object SrLog {
    private const val MAX_BYTES = 512 * 1024L
    private val writer = Executors.newSingleThreadExecutor { r -> Thread(r, "sr-log").apply { isDaemon = true } }
    @Volatile private var dir: File? = null

    fun start(directory: File) {
        dir = directory
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            write("CRASH", "app", "uncaught on ${t.name}", e)
            writer.shutdown()
            writer.awaitTermination(1, TimeUnit.SECONDS)
            previous?.uncaughtException(t, e)
        }
    }

    fun i(tag: String, message: String) { Log.i("SR_$tag", message); write("I", tag, message, null) }
    fun w(tag: String, message: String, e: Throwable? = null) { Log.w("SR_$tag", message, e); write("W", tag, message, e) }

    /** Budget markers: logcat only. */
    fun perf(message: String) { Log.i("SR_PERF", message) }

    fun files(): List<File> = listOfNotNull(dir).flatMap { listOf(File(it, "previous.log"), File(it, "current.log")) }.filter { it.exists() }

    private fun write(level: String, tag: String, message: String, e: Throwable?) {
        val d = dir ?: return
        val line = "${LocalDateTime.now()} $level $tag $message" + (e?.let { "\n" + Log.getStackTraceString(it) } ?: "") + "\n"
        runCatching {
            writer.execute {
                runCatching {
                    d.mkdirs()
                    val f = File(d, "current.log")
                    if (f.length() > MAX_BYTES) f.renameTo(File(d, "previous.log"))
                    f.appendText(line)
                }
            }
        }
    }
}
