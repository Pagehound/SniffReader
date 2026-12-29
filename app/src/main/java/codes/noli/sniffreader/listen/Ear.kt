package codes.noli.sniffreader.listen

import codes.noli.sniffreader.data.folder.AudioUnavailable
import codes.noli.sniffreader.domain.isFolderAudio
import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaDataSource
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Process
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSpec
import codes.noli.sniffreader.data.Ears
import codes.noli.sniffreader.data.account.AbsAccountStore
import codes.noli.sniffreader.data.local.RecordingEntity
import codes.noli.sniffreader.domain.AudioText
import codes.noli.sniffreader.domain.Heard
import codes.noli.sniffreader.domain.Words
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.coroutineContext

/**
 * Recognises what's said in a recording, on the device. It reads the audio itself, apart from the player, through the
 * same store. Nothing it hears is kept, and nothing leaves the device.
 *
 * The model takes 90 MB, so it's loaded for the first sample and dropped half a minute after the last one.
 */
@OptIn(UnstableApi::class)
class Ear(private val context: Context, private val scope: CoroutineScope, private val store: AudioStore, private val absAccounts: AbsAccountStore) : Ears {
    private val one = Mutex()
    private var model: OnlineRecognizer? = null
    private var dropping: Job? = null
    /** How many want it for her. */
    private val hers = AtomicInteger()
    /** She needs it herself. */
    private class Hers : RuntimeException()
    // Separate idle-expiring threads so a gentle pass never lowers the next plugged-in run's priority.
    // The decoder itself is shared and still yields to the reader between steps.
    private fun analysisThread(gentle: Boolean) = ThreadPoolExecutor(0, 1, 10, TimeUnit.SECONDS, LinkedBlockingQueue()) { job ->
        Thread({
            Process.setThreadPriority(if (gentle) Process.THREAD_PRIORITY_BACKGROUND else Process.THREAD_PRIORITY_DEFAULT)
            job.run()
        }, if (gentle) "ahead-battery" else "ahead")
    }.asCoroutineDispatcher()
    private val powered by lazy { analysisThread(false) }
    private val slowly by lazy { analysisThread(true) }

    override suspend fun hear(r: RecordingEntity, start: Double, seconds: Double): List<Heard> {
        hers.incrementAndGet()
        return try { withContext(Dispatchers.Default) { one.withLock { heard(r, start, seconds, if (r.itemId.isFolderAudio) store.folderSource() else store.ear()) {} } } } finally { hers.decrementAndGet() }
    }

    override suspend fun ahead(r: RecordingEntity, start: Double, seconds: Double, gentle: Boolean): List<Heard>? = withContext(if (gentle) slowly else powered) {
        val run = coroutineContext
        fun check() {
            run.ensureActive() // Unplugging or disabling battery analysis can interrupt a piece.
            if (hers.get() > 0) throw Hers()
        }
        try { check(); one.withLock { heard(r, start, seconds, if (r.itemId.isFolderAudio) store.folderSource() else store.here(), ::check) } } catch (_: Hers) { null }
    }

    /** The model goes at once, unless it's needed. */
    override suspend fun rest() { if (hers.get() == 0) one.withLock { if (hers.get() == 0) drop() } }

    private fun drop() { dropping?.cancel(); model?.release(); model = null }

    /** [check] is asked again and again, and throws when it shall stop. */
    private suspend fun heard(r: RecordingEntity, start: Double, seconds: Double, from: DataSource.Factory, check: () -> Unit): List<Heard> {
        dropping?.cancel()
        try {
            val her = if (r.itemId.isFolderAudio) null else absAccounts.current() ?: throw IOException("signed out")
            val files = AudioText.files(r.files)
            val f = files.lastOrNull { it.start <= start } ?: files.first()
            // A sample stops where its file ends.
            val at = (start - f.start).coerceIn(0.0, (f.seconds - 1).coerceAtLeast(0.0))
            val place = store.place(her, r.itemId, f)
            val (first, sound) = Pieces(from, place.uri, place.key, f.size).use { p ->
                try { sample(at, minOf(seconds, f.seconds - at), check) { it.setDataSource(p) } } catch (e: Exception) { if (e is kotlinx.coroutines.CancellationException) throw e; throw p.failure ?: e }.also { p.failure?.let { throw it } }
            }
            coroutineContext.ensureActive()
            return listen(sound, check).map { (word, t) -> Heard(word, f.start + first + t) }
        } catch (e: AudioUnavailable) {
            store.unavailable(r.accountKey, r.itemId, e.current)
            throw e
        } finally {
            dropping = scope.launch(Dispatchers.Default) { delay(IDLE); one.withLock { drop() } }
        }
    }

    private fun listen(sound: FloatArray, check: () -> Unit): List<Pair<String, Double>> {
        check()
        val rec = model ?: load().also { model = it }
        val s = rec.createStream("")
        try {
            s.acceptWaveform(sound, RATE); s.acceptWaveform(FloatArray(RATE / 2), RATE); s.inputFinished()
            while (rec.isReady(s)) { check(); rec.decode(s) }
            val r = rec.getResult(s)
            // A word is several tokens, and the first of them begins with a space.
            val words = ArrayList<Pair<StringBuilder, Double>>()
            r.tokens.forEachIndexed { i, k ->
                if (words.isEmpty() || k.firstOrNull() == ' ' || k.firstOrNull() == '\u2581') words += StringBuilder(k.trim(' ', '\u2581')) to r.timestamps[i].toDouble()
                else words.last().first.append(k)
            }
            return words.flatMap { (w, at) -> Words.of(w.toString()).map { it to at } }
        } finally { s.release() }
    }

    private fun load() = OnlineRecognizer(context.assets, OnlineRecognizerConfig().apply {
        featConfig = FeatureConfig(RATE, 80, 0f)
        modelConfig = OnlineModelConfig().apply {
            transducer = OnlineTransducerModelConfig("ear/encoder.int8.onnx", "ear/decoder.int8.onnx", "ear/joiner.int8.onnx")
            tokens = "ear/tokens.txt"; numThreads = 1
        }
        enableEndpoint = false
    })

    private companion object {
        const val RATE = 16_000
        const val IDLE = 30_000L

        /** 16 kHz in one channel from [start] on, and the second it really begins at. */
        suspend fun sample(start: Double, seconds: Double, check: () -> Unit, open: (MediaExtractor) -> Unit): Pair<Double, FloatArray> {
            val ex = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                open(ex)
                val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") } ?: throw IOException("no sound in it")
                val format = ex.getTrackFormat(track)
                ex.selectTrack(track)
                ex.seekTo((start * 1e6).toLong(), MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!).also { codec = it }
                c.configure(format, null, null, 0); c.start()
                var rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE); var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT); var float = false
                val end = ((start + seconds) * 1e6).toLong()
                var first = -1L; var fed = false
                val mono = Growing((seconds * rate * 1.1).toInt())
                val info = MediaCodec.BufferInfo()
                while (true) {
                    coroutineContext.ensureActive(); check()
                    if (!fed) c.dequeueInputBuffer(5_000).let { i ->
                        if (i < 0) return@let
                        val n = ex.readSampleData(c.getInputBuffer(i)!!, 0)
                        if (n < 0 || ex.sampleTime > end) { c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true }
                        else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                    val o = c.dequeueOutputBuffer(info, 5_000)
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) c.outputFormat.let {
                        rate = it.getInteger(MediaFormat.KEY_SAMPLE_RATE); channels = it.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        float = it.containsKey(MediaFormat.KEY_PCM_ENCODING) && it.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    }
                    if (o < 0) continue
                    if (info.size > 0) {
                        if (first < 0) first = info.presentationTimeUs
                        val b = c.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                        if (float) { val x = b.asFloatBuffer(); while (x.remaining() >= channels) { var s = 0f; repeat(channels) { s += x.get() }; mono += s / channels } }
                        else { val x = b.asShortBuffer(); while (x.remaining() >= channels) { var s = 0f; repeat(channels) { s += x.get() / 32768f }; mono += s / channels } }
                    }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
                return (if (first < 0) start else first / 1e6) to resample(mono.values, mono.size, rate)
            } catch (e: CancellationException) { throw e // It's an IllegalStateException, too.
            } catch (e: IllegalStateException) { throw IOException("this format can't be read here", e) // MediaCodec's word for a recording it can't play.
            } catch (e: IllegalArgumentException) { throw IOException("this format can't be read here", e)
            } finally { codec?.release(); ex.release() }
        }

        private class Growing(n: Int) { var values = FloatArray(n.coerceAtLeast(1_024)); var size = 0; operator fun plusAssign(f: Float) { if (size == values.size) values = values.copyOf(size * 2); values[size++] = f } }

        /** The mean over each step, which is enough for speech. */
        private fun resample(a: FloatArray, n: Int, from: Int): FloatArray {
            val step = from.toDouble() / RATE
            return FloatArray((n / step).toInt()) { i ->
                val s = (i * step).toInt(); val e = maxOf(s + 1, ((i + 1) * step).toInt()).coerceAtMost(n)
                var x = 0f; for (k in s until e) x += a[k]
                if (e > s) x / (e - s) else 0f
            }
        }
    }

    /** A file of a recording for Android's own reader, in pieces. They get bigger while it reads on: an index of 10 MB takes a few requests, and a sample only what it needs. */
    private class Pieces(private val sources: DataSource.Factory, private val uri: Uri, private val key: String, private val length: Long) : MediaDataSource() {
        private var piece = ByteArray(0)
        private var at = -1L
        private var step = FIRST
        /** Android takes a read that failed for the end of the file. Then nothing would be heard, as if nobody spoke. */
        @Volatile var failure: IOException? = null; private set

        @Synchronized override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int = try { read(position, buffer, offset, size) } catch (e: IOException) { failure = e; throw e }

        private fun read(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= length) return -1
            if (at < 0 || position !in at until at + piece.size) {
                step = if (at >= 0 && position == at + piece.size) minOf(step * 2, LAST) else FIRST
                val n = minOf(step.toLong(), length - position).toInt()
                val b = ByteArray(n); var got = 0
                val s = sources.createDataSource()
                try {
                    s.open(DataSpec.Builder().setUri(uri).setKey(key).setPosition(position).setLength(n.toLong()).build())
                    while (got < n) { val r = s.read(b, got, n - got); if (r == C.RESULT_END_OF_INPUT) break; got += r }
                } finally { s.close() }
                if (got == 0) throw IOException("nothing there")
                piece = if (got == n) b else b.copyOf(got); at = position
            }
            val from = (position - at).toInt(); val n = minOf(size, piece.size - from)
            System.arraycopy(piece, from, buffer, offset, n)
            return n
        }
        override fun getSize() = length
        override fun close() {}

        private companion object { const val FIRST = 64 * 1024; const val LAST = 2 * 1024 * 1024 }
    }
}
