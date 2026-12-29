package codes.noli.sniffreader.work

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.lifecycle.Lifecycle
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import codes.noli.sniffreader.MainActivity
import codes.noli.sniffreader.data.RunningAnalysis
import codes.noli.sniffreader.domain.Analysis
import codes.noli.sniffreader.domain.AnalysisStage
import codes.noli.sniffreader.domain.AnalysisTarget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Shadows.shadowOf

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(AndroidJUnit4::class)
class AnalysisNoticeTest {
    private val app = ApplicationProvider.getApplicationContext<Application>()
    private val manager = app.getSystemService(NotificationManager::class.java)
    private val visibility = MutableStateFlow(Lifecycle.State.RESUMED)
    private val running = MutableStateFlow<RunningAnalysis?>(null)
    private fun active(percent: Int) = RunningAnalysis("Slack Water", Analysis(AnalysisTarget("key", 3, "audio", 2), AnalysisStage.RUNNING, percent))

    @Test fun `an unplug broadcast during registration wins over an older sticky intent`() = runTest {
        val context = object : ContextWrapper(app) {
            override fun registerReceiver(r: BroadcastReceiver?, filter: IntentFilter): Intent {
                r!!.onReceive(this, Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PLUGGED, 0))
                return Intent(Intent.ACTION_BATTERY_CHANGED).putExtra(BatteryManager.EXTRA_PLUGGED, BatteryManager.BATTERY_PLUGGED_AC)
            }
            override fun unregisterReceiver(r: BroadcastReceiver) = Unit
        }
        val plugged = mutableListOf<Boolean>()
        backgroundScope.launch { pluggedInFlow(context).toList(plugged) }
        runCurrent()
        assertEquals(listOf(false), plugged)
    }

    @Test fun `a full plugged-in reader can analyze even when charging has stopped`() = runTest {
        fun battery(plug: Int) = Intent(Intent.ACTION_BATTERY_CHANGED)
            .putExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_NOT_CHARGING)
            .putExtra(BatteryManager.EXTRA_LEVEL, 100)
            .putExtra(BatteryManager.EXTRA_PLUGGED, plug)
        var receiver: BroadcastReceiver? = null
        val context = object : ContextWrapper(app) {
            override fun registerReceiver(r: BroadcastReceiver?, filter: IntentFilter): Intent {
                assertTrue(filter.hasAction(Intent.ACTION_BATTERY_CHANGED))
                receiver = r
                return battery(BatteryManager.BATTERY_PLUGGED_AC)
            }
            override fun unregisterReceiver(r: BroadcastReceiver) { assertEquals(receiver, r); receiver = null }
        }
        val plugged = mutableListOf<Boolean>()
        backgroundScope.launch { pluggedInFlow(context).take(3).toList(plugged) }
        runCurrent()
        assertEquals(listOf(true), plugged)
        receiver!!.onReceive(context, battery(0))
        receiver!!.onReceive(context, battery(BatteryManager.BATTERY_PLUGGED_USB))
        runCurrent()
        assertEquals(listOf(true, false, true), plugged)
        assertEquals(null, receiver)
    }

    @Test fun `one quiet notification while minimized and tapping it opens the pair, never the player`() = runTest {
        shadowOf(app).grantPermissions(Manifest.permission.POST_NOTIFICATIONS)
        backgroundScope.launch { AnalysisNotice(app).watch(running, visibility) }
        running.value = active(10)
        runCurrent()
        assertTrue(manager.activeNotifications.isEmpty())
        visibility.value = Lifecycle.State.CREATED
        runCurrent()
        val note = manager.activeNotifications.single().notification
        assertEquals("Slack Water", note.extras.getString(Notification.EXTRA_TITLE))
        assertEquals(10, note.extras.getInt(Notification.EXTRA_PROGRESS))
        assertEquals(100, note.extras.getInt(Notification.EXTRA_PROGRESS_MAX))
        assertFalse(note.extras.getBoolean(Notification.EXTRA_PROGRESS_INDETERMINATE))
        assertEquals(NotificationManager.IMPORTANCE_LOW, manager.getNotificationChannel(note.channelId).importance)
        val intent = shadowOf(note.contentIntent).savedIntent
        assertEquals(MainActivity::class.java.name, intent.component!!.className)
        assertEquals("audio", intent.getStringExtra("analysis"))
        assertFalse(intent.hasExtra("listen"))
        running.value = active(34)
        runCurrent()
        assertEquals(34, manager.activeNotifications.single().notification.extras.getInt(Notification.EXTRA_PROGRESS))
        visibility.value = Lifecycle.State.STARTED
        runCurrent()
        assertTrue(manager.activeNotifications.isEmpty())
        visibility.value = Lifecycle.State.CREATED
        runCurrent()
        assertEquals(1, manager.activeNotifications.size)
        running.value = null
        runCurrent()
        assertTrue(manager.activeNotifications.isEmpty())
    }

    @Test fun `declining permission leaves progress in the app`() = runTest {
        shadowOf(app).denyPermissions(Manifest.permission.POST_NOTIFICATIONS)
        visibility.value = Lifecycle.State.CREATED
        running.value = active(10)
        backgroundScope.launch { AnalysisNotice(app).watch(running, visibility) }
        runCurrent()
        assertTrue(manager.activeNotifications.isEmpty())
        assertEquals(10, running.value!!.analysis.percent)
    }
}
