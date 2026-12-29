package codes.noli.sniffreader.work

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.work.Constraints
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.await
import androidx.work.testing.WorkManagerTestInitHelper
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class WorkQueueTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    class HoldingWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
        override suspend fun doWork(): Result = awaitCancellation()
    }

    @Test fun `multiple requests during charging leave one immediate successor without stopping the running job`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = WorkManager.getInstance(context)
        val queue = WorkManagerQueue(context)
        val head = OneTimeWorkRequestBuilder<HoldingWorker>().setConstraints(Constraints.Builder().setRequiresCharging(true).build()).build()
        manager.enqueueUniqueWork("ahead-charging", ExistingWorkPolicy.KEEP, head).await()
        try {
            WorkManagerTestInitHelper.getTestDriver(context)!!.setAllConstraintsMet(head.id)
            withTimeout(5_000) { manager.getWorkInfoByIdFlow(head.id).first { it?.state == WorkInfo.State.RUNNING } }
            repeat(3) { queue.ahead("a", true, 0) }
            val chain = manager.getWorkInfosForUniqueWorkFlow("ahead-charging").first()
            assertEquals(2, chain.size)
            assertEquals(WorkInfo.State.RUNNING, chain.single { it.id == head.id }.state)
            val next = chain.single { it.state == WorkInfo.State.BLOCKED }
            assertTrue(next.constraints.requiresCharging())
            assertEquals(0L, next.initialDelayMillis)
        } finally { manager.cancelAllWork().await() }
    }

    @Test fun `an old blocked charging successor loses its timer without replacing its predecessor`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = WorkManager.getInstance(context)
        val constraints = Constraints.Builder().setRequiresCharging(true).build()
        val head = OneTimeWorkRequestBuilder<AheadWorker>().setConstraints(constraints).build()
        val tail = OneTimeWorkRequestBuilder<AheadWorker>().setConstraints(constraints).setInitialDelay(1, TimeUnit.MINUTES).build()
        manager.beginUniqueWork("ahead-charging", ExistingWorkPolicy.KEEP, head).then(tail).enqueue().await()
        WorkManagerQueue(context).ahead("a", true, 0)
        val queued = manager.getWorkInfosForUniqueWorkFlow("ahead-charging").first()
        assertEquals(2, queued.size)
        assertEquals(WorkInfo.State.ENQUEUED, queued.single { it.id == head.id }.state)
        val next = queued.single { it.id == tail.id }
        assertEquals(WorkInfo.State.BLOCKED, next.state)
        assertTrue(next.constraints.requiresCharging())
        assertEquals(0L, next.initialDelayMillis)
        manager.cancelAllWork().await()
        Unit
    }

    @Test fun `charger work replaces an old timer once and stays eligible while the battery job waits`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = WorkManager.getInstance(context)
        val queue = WorkManagerQueue(context)
        suspend fun next(name: String) = manager.getWorkInfosForUniqueWorkFlow(name).first().single { !it.state.isFinished }
        queue.ahead("a", true, 60_000)
        val old = next("ahead-charging")
        queue.ahead("a", true, 0)
        val plugged = next("ahead-charging")
        assertNotEquals(old.id, plugged.id)
        assertTrue(plugged.constraints.requiresCharging())
        assertEquals(0L, plugged.initialDelayMillis)
        queue.ahead("a", true, 0)
        assertEquals(plugged.id, next("ahead-charging").id)
        queue.ahead("a", false, 7_200_000)
        val gentle = next("ahead")
        assertTrue(gentle.constraints.requiresBatteryNotLow())
        assertEquals(7_200_000L, gentle.initialDelayMillis)
        queue.cancelWaitingGentle()
        assertTrue(manager.getWorkInfosForUniqueWorkFlow("ahead").first().all { it.state.isFinished })
        assertEquals(plugged.id, next("ahead-charging").id)
        queue.cancelAll()
    }

    @Test fun `queueing a waiting download again starts it over, and signing out cancels everything`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val manager = WorkManager.getInstance(context)
        val queue = WorkManagerQueue(context)
        suspend fun live(name: String) = manager.getWorkInfosForUniqueWorkFlow(name).first().filter { !it.state.isFinished }
        queue.download("a", 1)
        val first = live("download-a-1").single()
        assertEquals(WorkInfo.State.ENQUEUED, first.state)
        queue.download("a", 1)
        assertNotEquals(first.id, live("download-a-1").single().id)
        queue.push("a", 1); queue.hourlySync(); queue.cancelAll()
        assertTrue(listOf("download-a-1", "push-a-1", "sync").all { live(it).isEmpty() })
    }

    @Test fun `quick changes go out together`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context); val queue = WorkManagerQueue(context) { "bound-reader" }; repeat(5) { queue.sendChanges("a") }
        assertEquals(1, WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("pagehound-changes-bound-reader").first().filter { !it.state.isFinished }.size)
    }

    @Test fun `a download queued right after a cancel stays queued`() = runBlocking {
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        val queue = WorkManagerQueue(context)
        repeat(20) { queue.download("a", 1); queue.cancelDownload("a", 1); queue.download("a", 1) }
        val live = WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("download-a-1").first().filter { !it.state.isFinished }
        assertEquals(1, live.size)
    }
}
