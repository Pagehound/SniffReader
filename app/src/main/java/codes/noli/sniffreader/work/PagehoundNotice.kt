package codes.noli.sniffreader.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.workDataOf
import codes.noli.sniffreader.MainActivity
import codes.noli.sniffreader.R
import codes.noli.sniffreader.data.local.SniffDb
import codes.noli.sniffreader.data.pagehound.*
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.*

/** A remote job takes no local wake lock. A notification is for jobs requested here, not
 * every other person's analysis in a shared library. */
internal data class TrackedJob(val audio: String, val title: String, val status: String, val percent: Int?)

internal fun trackedJobs(entries: List<PagehoundEntry>, choices: List<LocalPreferences>): List<TrackedJob> {
    val byItem = entries.associateBy { it.item }
    return choices.mapNotNull { choice ->
        if (!choice.item.startsWith("watch:")) return@mapNotNull null
        val text = byItem[choice.item.removePrefix("watch:")] ?: return@mapNotNull null
        val mate = byItem[text.json.str("pair")] ?: return@mapNotNull null
        if (text.binding != choice.library || mate.binding != text.binding ||
            choice.json.str("audio") != mate.item || choice.json.long("pairRevision") != text.json.long("pairRevision")) return@mapNotNull null
        val job = text.confirmed.obj("analysis") ?: return@mapNotNull null
        if (job.str("id").isBlank() || job.str("id") != choice.json.str("job")) return@mapNotNull null
        val percent = job.long("progress").toInt().coerceIn(0, 100)
        val running = job.str("state") == "running"
        val status = when (job.str("state")) {
            "running" -> "Matching narration · $percent%"
            "queued" -> "Queued on Pagehound"
            "requested" -> "Waiting for approval"
            else -> return@mapNotNull null
        }
        TrackedJob(mate.audioId, text.json.str("title"), status, percent.takeIf { running })
    }.sortedBy { it.audio }
}

internal class PagehoundNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    @OptIn(ExperimentalCoroutinesApi::class)
    fun jobs(db: SniffDb, client: PagehoundClient): Flow<List<TrackedJob>> =
        client.session.flatMapLatest { s ->
            if (s == null || s.expired) flowOf(emptyList())
            else combine(db.pagehound().observeEntries(s.binding), db.pagehound().observeLocal(s.binding), ::trackedJobs)
        }.flowOn(Dispatchers.IO).distinctUntilChanged()

    suspend fun watch(jobs: Flow<List<TrackedJob>>, client: PagehoundClient) {
        val work = WorkManager.getInstance(context)
        val visible = ProcessLifecycleOwner.get().lifecycle.currentStateFlow
        var scheduled: String? = null
        var first = true
        combine(jobs, visible) { list, state -> list to state.isAtLeast(Lifecycle.State.STARTED) }
            .distinctUntilChanged().collect { (list, foreground) ->
                val binding = if (list.isEmpty()) null else client.current()?.binding
                if (first || scheduled != binding) {
                    if (binding == null) work.cancelUniqueWork(WORK)
                    else work.enqueueUniquePeriodicWork(WORK, ExistingPeriodicWorkPolicy.UPDATE,
                        PeriodicWorkRequestBuilder<PagehoundWorker>(15, TimeUnit.MINUTES)
                            .setInputData(workDataOf("accountKey" to binding))
                            .setInitialDelay(15, TimeUnit.MINUTES)
                            .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()).build())
                    scheduled = binding
                    first = false
                }
                show(if (foreground || binding == null) null else list.firstOrNull())
            }
    }

    private fun show(job: TrackedJob?) {
        if (job == null) { manager.cancel(ID); return }
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        manager.createNotificationChannel(NotificationChannel("analysis", "Read Along analysis", NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
            setShowBadge(false)
        })
        val open = PendingIntent.getActivity(context, ID, MainActivity.audiobook(context, job.audio),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(context, "analysis").setSmallIcon(R.mipmap.ic_launcher_monochrome)
            .setContentTitle(job.title).setContentText(job.status).setContentIntent(open)
            .setCategory(Notification.CATEGORY_PROGRESS).setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true).setShowWhen(false).setTimeoutAfter(35 * 60_000L)
        job.percent?.let { note.setProgress(100, it, false) }
        try { manager.notify(ID, note.build()) } catch (_: SecurityException) { /* Permission just changed. */ }
    }

    private companion object {
        const val ID = 733
        const val WORK = "pagehound-analysis"
    }
}
