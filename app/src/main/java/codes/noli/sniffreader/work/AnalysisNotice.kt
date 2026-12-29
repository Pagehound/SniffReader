package codes.noli.sniffreader.work

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.BatteryManager
import android.os.Build
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import codes.noli.sniffreader.MainActivity
import codes.noli.sniffreader.R
import codes.noli.sniffreader.data.RunningAnalysis
import codes.noli.sniffreader.domain.AnalysisStage
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** A full battery can report NOT_CHARGING even though the cable is still connected. */
fun pluggedInFlow(context: Context): Flow<Boolean> = callbackFlow {
    val changes = object : BroadcastReceiver() {
        private var delivered = false
        override fun onReceive(context: Context, intent: Intent) = publish(intent)

        // Registration can return an older sticky intent after a live broadcast has already arrived.
        @Synchronized fun publish(intent: Intent?, initial: Boolean = false) {
            if (initial && delivered) return
            delivered = true
            trySend(intent != null && intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0)
        }
    }
    val initial = context.registerReceiver(changes, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
    changes.publish(initial, initial = true)
    awaitClose { context.unregisterReceiver(changes) }
}.distinctUntilChanged()

/** One quiet notification for the one decoder. A worker may also start in a cold process after reboot. */
class AnalysisNotice(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    suspend fun watch(active: Flow<RunningAnalysis?>, visibility: Flow<Lifecycle.State> = ProcessLifecycleOwner.get().lifecycle.currentStateFlow) {
        combine(active, visibility) { run, state -> run?.takeUnless { state.isAtLeast(Lifecycle.State.STARTED) } }
            .distinctUntilChanged().collect { show(it) }
    }

    private fun show(run: RunningAnalysis?) {
        if (run == null || !run.analysis.active || run.analysis.percent == 100) {
            manager.cancel(ID)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        if (!manager.areNotificationsEnabled()) return
        val a = run.analysis
        val checking = a.stage == AnalysisStage.CHECKING
        val channel = NotificationChannel(CHANNEL, "Read-along analysis", NotificationManager.IMPORTANCE_LOW).apply {
            setSound(null, null)
            setShowBadge(false)
        }
        manager.createNotificationChannel(channel)
        val open = PendingIntent.getActivity(context, ID, MainActivity.analysis(context, a.target),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val note = Notification.Builder(context, CHANNEL)
            .setSmallIcon(R.mipmap.ic_launcher_monochrome)
            .setContentTitle(run.title)
            .setContentText(if (checking) "Checking the ebook and audiobook" else "Analyzing for read-along  ${a.percent}%")
            .setContentIntent(open)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOngoing(true)
            .setShowWhen(false)
            .setOnlyAlertOnce(true)
            .setTimeoutAfter(10 * 60_000L) // A killed process cannot clear the last update.
        if (!checking) note.setProgress(100, a.percent, false)
        try { manager.notify(ID, note.build()) } catch (_: SecurityException) { /* Permission was withdrawn. */ }
    }

    private companion object {
        const val CHANNEL = "analysis"
        const val ID = 732
    }
}
