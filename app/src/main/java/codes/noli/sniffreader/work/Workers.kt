package codes.noli.sniffreader.work

import android.content.Context
import androidx.concurrent.futures.await
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.workDataOf
import codes.noli.sniffreader.SniffReaderApp
import codes.noli.sniffreader.data.Arranged
import codes.noli.sniffreader.data.DownloadResult
import codes.noli.sniffreader.data.SyncResult
import codes.noli.sniffreader.data.WorkQueue
import codes.noli.sniffreader.data.remote.ServerException
import codes.noli.sniffreader.listen.AudioResult
import codes.noli.sniffreader.log.SrLog
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.concurrent.TimeUnit

private const val ACCOUNT = "accountKey"
private const val BOOK = "bookId"
private const val ITEM = "itemId"
private const val HERE = "localOnly"
private const val TAG = "sniffreader"
/** Only what's for the Calibre server. */
private const val BOOKS = "sniffreader.books"
/** Only what's for Audiobookshelf. */
private const val AUDIO = "sniffreader.audio"

class WorkManagerQueue(private val context: Context, private val binding: suspend () -> String? = { null }) : WorkQueue {
    private val manager get() = WorkManager.getInstance(context)
    private val online = Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()

    /** A running download is left alone. One that's waiting out a long retry delay starts over now. */
    override suspend fun download(accountKey: String, bookId: Long) {
        val name = "download-$accountKey-$bookId"
        if (manager.getWorkInfosForUniqueWorkFlow(name).first().any { it.state == WorkInfo.State.RUNNING }) return
        manager.enqueueUniqueWork(name, ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<DownloadWorker>().setConstraints(online).addTag(TAG).addTag(BOOKS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 30, TimeUnit.SECONDS)
                .setInputData(workDataOf(ACCOUNT to accountKey, BOOK to bookId)).build())
    }

    override suspend fun cancelDownload(accountKey: String, bookId: Long) { manager.cancelUniqueWork("download-$accountKey-$bookId").await() }

    override suspend fun push(accountKey: String, bookId: Long) = sendChanges(accountKey)
    override suspend fun pushListening(accountKey: String, itemId: String) = sendChanges(accountKey)

    /** A moment later, so that five quick changes go out together. One that's running is never cut off. */
    override suspend fun sendChanges(accountKey: String) {
        val session = binding() ?: return
        val name = "pagehound-changes-$session"
        val queued = manager.getWorkInfosForUniqueWorkFlow(name).first()
        val running = queued.any { it.state == WorkInfo.State.RUNNING }
        if (running && queued.any { it.state == WorkInfo.State.BLOCKED }) return // The next one after the running one sends this too.
        manager.enqueueUniqueWork(name, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<PagehoundWorker>().setConstraints(online).addTag(TAG).addTag(BOOKS).setInitialDelay(5, TimeUnit.SECONDS)
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 60, TimeUnit.SECONDS).setInputData(workDataOf(ACCOUNT to session)).build())
    }

    /** One that's running or waiting out a delay is left alone: it asks for everything that's missing. */
    override fun lookUp(accountKey: String) {
        manager.enqueueUniqueWork("lookups-$accountKey", ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<LookupWorker>().setConstraints(online).addTag(TAG)
            .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 10, TimeUnit.MINUTES).setInputData(workDataOf(ACCOUNT to accountKey)).build())
    }

    /** A recording on the server costs some MB to listen to, so only over Wi-Fi. The last one asked for counts. */
    override suspend fun together(accountKey: String, bookId: Long, soon: Boolean, here: Boolean, itemId: String) {
        manager.enqueueUniqueWork("together-$accountKey-$bookId", ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<TogetherWorker>().addTag(TAG).setInitialDelay(if (soon) 2 else 60, TimeUnit.SECONDS)
                .setConstraints(Constraints.Builder().setRequiredNetworkType(if (here) NetworkType.NOT_REQUIRED else NetworkType.UNMETERED).setRequiresBatteryNotLow(true).build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 2, TimeUnit.MINUTES).setInputData(workDataOf(ACCOUNT to accountKey, BOOK to bookId, ITEM to itemId, HERE to here)).build())
    }

    private val schedulingAnalysis = Mutex()

    override suspend fun cancelWaitingGentle() = schedulingAnalysis.withLock {
        for (job in manager.getWorkInfosForUniqueWorkFlow("ahead").first()) {
            if (job.state == WorkInfo.State.ENQUEUED || job.state == WorkInfo.State.BLOCKED) {
                manager.cancelWorkById(job.id).await()
            }
        }
    }

    /** Commit the successor before returning the running worker's slot to Android. */
    override suspend fun ahead(accountKey: String, onCharger: Boolean, after: Long) = schedulingAnalysis.withLock {
        val name = if (onCharger) "ahead-charging" else "ahead"
        val queued = manager.getWorkInfosForUniqueWorkFlow(name).first()
        val running = queued.any { it.state == WorkInfo.State.RUNNING }
        fun request() = OneTimeWorkRequestBuilder<AheadWorker>()
            .setConstraints(Constraints.Builder().apply { if (onCharger) setRequiresCharging(true) else setRequiresBatteryNotLow(true) }.build())
            .addTag(TAG).setInitialDelay(after, TimeUnit.MILLISECONDS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 1, TimeUnit.MINUTES)
            .setInputData(workDataOf(ACCOUNT to accountKey))
        val blocked = queued.filter { it.state == WorkInfo.State.BLOCKED }
        // An upgrade can restore an old one-minute timer behind a live predecessor.
        // Preserve the dependency and the worker that's already decoding.
        if (onCharger && after == 0L) {
            for (next in blocked) if (next.initialDelayMillis > 0L) {
                manager.updateWork(request().setId(next.id).build()).await()
            }
        }
        if (running && blocked.isNotEmpty()) return@withLock
        val policy = when {
            running -> ExistingWorkPolicy.APPEND_OR_REPLACE
            onCharger && queued.any { it.state == WorkInfo.State.ENQUEUED && it.initialDelayMillis == 0L && it.runAttemptCount == 0 } -> ExistingWorkPolicy.KEEP
            else -> ExistingWorkPolicy.REPLACE
        }
        manager.enqueueUniqueWork(name, policy, request().build()).await()
        Unit
    }

    fun retireLegacy() {
        manager.cancelUniqueWork("sync")
        manager.cancelUniqueWork("audio-sync")
        for (type in listOf(PushWorker::class.java, ListeningWorker::class.java, ChangesWorker::class.java)) {
            manager.cancelAllWorkByTag(type.name)
        }
    }
    override fun syncAudio() = Unit

    /** Only over Wi-Fi: a recording has 800 MB. One that's cut off goes on where it was. */
    override suspend fun downloadAudio(accountKey: String) {
        val name = "audio-$accountKey"
        val queued = manager.getWorkInfosForUniqueWorkFlow(name).first()
        val running = queued.any { it.state == WorkInfo.State.RUNNING }
        if (running && queued.any { it.state == WorkInfo.State.BLOCKED }) return // The next one looks again at what's waiting.
        manager.enqueueUniqueWork(name, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE,
            OneTimeWorkRequestBuilder<AudioWorker>().setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED).build()).addTag(TAG).addTag(AUDIO)
                .setBackoffCriteria(BackoffPolicy.LINEAR, 30, TimeUnit.SECONDS).setInputData(workDataOf(ACCOUNT to accountKey)).build())
    }

    /** One verification lane per account. Replacing the constraints must not cancel a running hash. */
    private val scheduleMaps = Mutex()
    internal suspend fun verifyMaps(binding: String, battery: Boolean) = scheduleMaps.withLock {
        val name = "verify-maps-$binding"
        val active = manager.getWorkInfosForUniqueWorkFlow(name).first().filterNot { it.state.isFinished }
        val running = active.any { it.state == WorkInfo.State.RUNNING }
        if (running && active.any { it.state == WorkInfo.State.BLOCKED }) return@withLock
        val constraints = Constraints.Builder().setRequiredNetworkType(NetworkType.UNMETERED)
            .apply { if (battery) setRequiresBatteryNotLow(true) else setRequiresCharging(true) }.build()
        val request = OneTimeWorkRequestBuilder<MapWorker>().setConstraints(constraints).addTag(TAG).addTag(BOOKS)
            .setBackoffCriteria(BackoffPolicy.LINEAR, 5, TimeUnit.MINUTES)
            .setInputData(workDataOf(ACCOUNT to binding)).build()
        manager.enqueueUniqueWork(name, if (running) ExistingWorkPolicy.APPEND_OR_REPLACE else ExistingWorkPolicy.REPLACE, request).await()
        Unit
    }

    override fun hourlySync() {
        manager.enqueueUniquePeriodicWork("pagehound-hourly", ExistingPeriodicWorkPolicy.KEEP,
            PeriodicWorkRequestBuilder<PagehoundWorker>(1, TimeUnit.HOURS).addTag(TAG).setConstraints(
                Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).setRequiresBatteryNotLow(true).build())
                .setInitialDelay(1, TimeUnit.HOURS).build())
    }

    override fun cancelBooks() { manager.cancelAllWorkByTag(BOOKS) }
    override fun cancelAudio() { manager.cancelAllWorkByTag(AUDIO) }
    override fun cancelHourly() { manager.cancelUniqueWork("pagehound-hourly") }
    override fun cancelAll() { manager.cancelAllWorkByTag(TAG) }
}

private val CoroutineWorker.app get() = (applicationContext as SniffReaderApp).container

class DownloadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result =
        if (!app.hosted.canDownload(inputData.getLong(BOOK, 0))) Result.success() else when (app.downloader.download(inputData.getString(ACCOUNT)!!, inputData.getLong(BOOK, 0), attempt = runAttemptCount + 1)) {
            DownloadResult.READY -> Result.success().also { app.queueMaps() }
            DownloadResult.RETRY -> Result.retry()
            else -> Result.success()
        }
}

/** A pre-upgrade WorkSpec can wake the application before any Activity. Never dispatch it. */
abstract class RetiredWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    final override suspend fun doWork() = Result.success()
}
class PushWorker(context: Context, params: WorkerParameters) : RetiredWorker(context, params)
class ChangesWorker(context: Context, params: WorkerParameters) : RetiredWorker(context, params)
class SyncWorker(context: Context, params: WorkerParameters) : RetiredWorker(context, params)
class AudioSyncWorker(context: Context, params: WorkerParameters) : RetiredWorker(context, params)
class ListeningWorker(context: Context, params: WorkerParameters) : RetiredWorker(context, params)

/** A completed server job needs no phone CPU until both original editions are present.
 * Leave the library sync lock free during long media checks. */
class MapWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        app.initialized.await()
        val s = app.pagehound.current()?.takeIf { it.binding == inputData.getString(ACCOUNT) } ?: return Result.success()
        val a = app.accounts.current()?.takeIf { it.binding == s.binding } ?: return Result.success()
        val waiting = app.maps.waiting(a, s)
        for ((index, entry) in waiting.withIndex()) {
            // Give the reader and player priority. Limit Gentle to one pair per turn.
            if (!app.maps.canInstall() || index > 0 && !app.power.first().pluggedIn) return Result.retry()
            if (!app.maps.install(a, s, entry) && !app.maps.canInstall()) return Result.retry()
        }
        return Result.success()
    }
}

class PagehoundWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        app.initialized.await()
        val s = app.pagehound.current() ?: return Result.success()
        val expected = inputData.getString(ACCOUNT)
        if (expected != null && expected != s.binding) return Result.success()
        val result = app.library.syncHosted(s.binding)
        // Android may stop the app as soon as this work is over.
        if (result == SyncResult.OK) app.waveforms.keep()
        return when (result) {
            SyncResult.OFFLINE, SyncResult.FAILED -> if (runAttemptCount < 5) Result.retry() else Result.success()
            else -> Result.success()
        }
    }
}

/** Nothing depends on it, so it gives up quietly. The next sync starts it again. */
class LookupWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val account = app.accounts.current()?.takeIf { it.key == inputData.getString(ACCOUNT) } ?: return Result.success()
        return try {
            app.lookups.run(account)
            app.queue.sendChanges(account.key) // What was found goes to the server.
            Result.success()
        } catch (e: ServerException) { if (runAttemptCount < 3) Result.retry() else Result.success() }
    }
}

class AudioWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result = (if (app.sounds.download(inputData.getString(ACCOUNT)!!, attempt = runAttemptCount + 1) == AudioResult.RETRY) Result.retry() else Result.success()).also { app.ahead.look(); app.queueMaps(); app.waveforms.keep() }
}

class TogetherWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (app.accounts.current()?.key != inputData.getString(ACCOUNT)) return Result.success()
        // Older requests only identify a book and cannot safely choose a new recording for it.
        val item = inputData.getString(ITEM) ?: return Result.success()
        val a = app.together.arrange(inputData.getLong(BOOK, 0), expected = item, localOnly = inputData.getBoolean(HERE, true))
        app.ahead.look() // It may have just been proven, and the ear is free again.
        return if (a == Arranged.BUSY || a == Arranged.LATER && runAttemptCount < 8) Result.retry() else Result.success()
    }
}

class AheadWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        if (app.accounts.current()?.key != inputData.getString(ACCOUNT)) return Result.success()
        // The persisted constraints also identify jobs enqueued before an upgrade.
        val constraints = WorkManager.getInstance(applicationContext).getWorkInfoByIdFlow(id).first()?.constraints ?: return Result.success()
        if (!constraints.requiresCharging() && !constraints.requiresBatteryNotLow()) return Result.success()
        app.ahead.run(onCharger = constraints.requiresCharging())
        return Result.success()
    }
}
