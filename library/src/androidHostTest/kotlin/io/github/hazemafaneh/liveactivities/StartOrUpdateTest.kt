package io.github.hazemafaneh.liveactivities

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlin.time.Duration

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class StartOrUpdateTest {

    private val context: Context get() = RuntimeEnvironment.getApplication()
    private val manager: NotificationManager
        get() = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
    private val order = OrderAttributes("1")

    @BeforeTest
    fun setUp() {
        LiveActivityManager.init(context)
        LiveActivityManager.registerRenderer(
            OrderState::class,
            DefaultProgressRenderer(title = { "Order" }, text = { it.status }),
        )
    }

    @AfterTest
    fun tearDown() = runBlocking {
        LiveActivityManager.endAll().getOrThrow()
        LiveActivityManager.simulateProcessDeath()
    }

    private fun relaunch() {
        LiveActivityManager.simulateProcessDeath()
        LiveActivityManager.init(context)
    }

    private suspend fun show(key: String, status: String, config: LiveActivityConfig = LiveActivityConfig()) =
        LiveActivityManager.startOrUpdate(key, order, OrderState(status), config)

    private fun texts() = manager.activeNotifications
        .map { it.notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString() }

    @Test
    fun sameKeyUpdatesTheSameNotification() = runBlocking {
        val first = show("a", "preparing").getOrThrow()
        val second = show("a", "arriving").getOrThrow()
        assertEquals(first.id, second.id)
        assertEquals("arriving", first.state.value.status)
        assertEquals(listOf("arriving"), texts())
    }

    @Test
    fun differentKeysGetSeparateNotifications() = runBlocking {
        show("a", "one").getOrThrow()
        show("b", "two").getOrThrow()
        assertEquals(setOf("one", "two"), texts().toSet())
    }

    @Test
    fun concurrentCallsStartOnlyOne() = runBlocking {
        val ids = (1..20).map { async(kotlinx.coroutines.Dispatchers.Default) { show("a", "$it").getOrThrow().id } }
            .awaitAll()
        assertEquals(1, ids.toSet().size)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun sameKeyIsFoundAfterProcessDeath() = runBlocking {
        val before = show("a", "preparing").getOrThrow()
        relaunch()
        val after = show("a", "arriving").getOrThrow()
        assertEquals(before.id, after.id)
        assertEquals(listOf("arriving"), texts())
    }

    @Test
    fun updateRightAfterRelaunchFindsTheActivity() = runBlocking {
        val before = show("a", "preparing").getOrThrow()
        relaunch()
        LiveActivityManager.update(before.id, OrderState("arriving")).getOrThrow()
        assertEquals(listOf("arriving"), texts())
    }

    @Test
    fun startRightAfterRelaunchKeepsTheOldNotification() = runBlocking {
        show("a", "old").getOrThrow()
        relaunch()
        LiveActivityManager.start(order, OrderState("new")).getOrThrow()
        assertEquals(setOf("old", "new"), texts().toSet())
    }

    @Test
    fun androidConfigSurvivesProcessDeath() = runBlocking {
        val config = LiveActivityConfig(
            androidConfig = LiveActivityAndroidConfig(
                statusChip = StatusChipConfig.CriticalText("8m"),
                showAsGeminiAutomationOnSamsung = true,
            ),
        )
        org.robolectric.shadows.ShadowBuild.setManufacturer("samsung")
        val before = show("a", "preparing", config).getOrThrow()
        relaunch()
        LiveActivityManager.update(before.id, OrderState("arriving")).getOrThrow()
        val extras = manager.activeNotifications.single().notification.extras
        assertEquals("8m", extras.getString("android.shortCriticalText"))
        assertTrue(extras.getBoolean("android.ongoingActivityNoti.automation"))
    }

    @Test
    fun activityWhoseNotificationIsGoneIsNotRestored() = runBlocking {
        val before = show("a", "preparing").getOrThrow()
        manager.cancelAll()
        relaunch()
        assertNotEquals(before.id, show("a", "arriving").getOrThrow().id)
        assertEquals(1, manager.activeNotifications.size)
    }

    @Test
    fun swipeThatStartsTheProcessIsNotForgotten() = runBlocking {
        val before = show("a", "preparing").getOrThrow()
        relaunch()
        LiveActivityManager.handleSystemDismissal(before.id)
        withTimeout(5_000) { LiveActivityManager.activities.first { it.isEmpty() } }
        assertIs<LiveActivityException.ActivityNotFound>(
            LiveActivityManager.update(before.id, OrderState("x")).exceptionOrNull(),
        )
        Unit
    }

    @Test
    fun endedActivityIsNotUpdatedAndItsKeyCanBeReused() = runBlocking {
        val first = show("a", "preparing").getOrThrow()
        LiveActivityManager.end(first.id, DismissalPolicy.After(1.hours)).getOrThrow()
        assertEquals(LiveActivityStatus.Ended, first.status.value)
        assertTrue(manager.activeNotifications.single().notification.timeoutAfter > 0)
        assertIs<LiveActivityException.ActivityNotFound>(
            LiveActivityManager.update(first.id, OrderState("x")).exceptionOrNull(),
        )
        assertNotEquals(first.id, show("a", "again").getOrThrow().id)
    }

    @Test
    fun endedActivityIsRemovedAfterProcessDeath() = runBlocking {
        val first = show("a", "preparing").getOrThrow()
        LiveActivityManager.end(first.id, DismissalPolicy.After(300.milliseconds)).getOrThrow()
        relaunch()
        withTimeout(5_000) { while (manager.activeNotifications.isNotEmpty()) kotlinx.coroutines.delay(20) }
    }

    @Test
    fun differentAttributesTypeForTheSameKeyFails() = runBlocking {
        show("a", "preparing").getOrThrow()
        assertIs<IllegalArgumentException>(
            LiveActivityManager.startOrUpdate("a", OtherAttributes(1), OrderState("x")).exceptionOrNull(),
        )
        Unit
    }

    @Test
    fun findReadsBackAnActivityAfterProcessDeath() = runBlocking {
        val before = show("a", "arriving").getOrThrow()
        relaunch()
        val found = LiveActivityManager.find<OrderAttributes, OrderState>("a")
        assertEquals(before.id, found?.id)
        assertEquals("arriving", found?.state?.value?.status)
        assertEquals(setOf("a"), LiveActivityManager.activeKeys.value)
        assertEquals(null, LiveActivityManager.find<OrderAttributes, OtherState>("a"))
        assertEquals(null, LiveActivityManager.find<OrderAttributes, OrderState>("b"))
    }

    @Test
    fun finalStateIsShownWhenEnding() = runBlocking {
        val activity = show("a", "arriving").getOrThrow()
        activity.end(OrderState("delivered"), DismissalPolicy.After(1.hours)).getOrThrow()
        assertEquals(listOf("delivered"), texts())
        assertEquals(LiveActivityStatus.Ended, activity.status.value)
    }

    @Test
    fun activityGoesStaleUntilTheNextUpdate() = runBlocking {
        val activity = show("a", "preparing", LiveActivityConfig(staleAfter = 200.milliseconds)).getOrThrow()
        withTimeout(5_000) { activity.status.first { it == LiveActivityStatus.Stale } }
        activity.update(OrderState("arriving")).getOrThrow()
        assertEquals(LiveActivityStatus.Active, activity.status.value)
    }

    @Test
    fun endedActivityDoesNotGoStale() = runBlocking {
        val activity = show("a", "preparing", LiveActivityConfig(staleAfter = 200.milliseconds)).getOrThrow()
        activity.end(DismissalPolicy.After(1.hours)).getOrThrow()
        kotlinx.coroutines.delay(500)
        assertEquals(LiveActivityStatus.Ended, activity.status.value)
    }

    @Test
    fun pushStartsThenUpdatesOneActivity() = runBlocking {
        suspend fun push(status: String) =
            LiveActivityPushHandler.handleStartOrUpdate<OrderAttributes, OrderState>(
                key = "a",
                attributesJson = """{"orderId":"1"}""",
                stateJson = """{"status":"$status"}""",
            )
        val started = push("preparing").getOrThrow()
        relaunch()
        assertEquals(started.id, push("arriving").getOrThrow().id)
        assertEquals(listOf("arriving"), texts())
        val bad = LiveActivityPushHandler.handleStartOrUpdate<OrderAttributes, OrderState>("a", "{}", "{}")
        assertIs<LiveActivityException.SerializationFailed>(bad.exceptionOrNull())
        Unit
    }

    private fun timeout() = manager.activeNotifications.single().notification.timeoutAfter

    @Test
    fun timeoutIsSetOnEveryPostAndSurvivesProcessDeath() = runBlocking {
        val config = LiveActivityConfig(androidConfig = LiveActivityAndroidConfig(timeoutAfter = 2.hours))
        val before = show("a", "preparing", config).getOrThrow()
        assertEquals(2.hours.inWholeMilliseconds, timeout())
        relaunch()
        LiveActivityManager.update(before.id, OrderState("arriving")).getOrThrow()
        assertEquals(2.hours.inWholeMilliseconds, timeout())
    }

    @Test
    fun endingReplacesTheTimeout() = runBlocking {
        val config = LiveActivityConfig(androidConfig = LiveActivityAndroidConfig(timeoutAfter = 2.hours))
        val activity = show("a", "preparing", config).getOrThrow()
        activity.end(DismissalPolicy.After(3.hours)).getOrThrow()
        assertTrue(timeout() > 2.hours.inWholeMilliseconds)
    }

    @Test
    fun thereIsNoTimeoutByDefault() = runBlocking {
        show("a", "preparing").getOrThrow()
        assertEquals(0, timeout())
    }

    @Test
    fun cancellingTheCallerStillSavesTheActivity() = runBlocking {
        LiveActivityManager.find<OrderAttributes, OrderState>("a")
        val job = launch(Dispatchers.Unconfined) { show("a", "preparing") }
        assertEquals(1, manager.activeNotifications.size)
        job.cancel()
        job.join()
        relaunch()
        show("a", "arriving").getOrThrow()
        assertEquals(listOf("arriving"), texts())
    }

    @Test
    fun pushWithoutConfigKeepsTheRunningOne() = runBlocking {
        val config = LiveActivityConfig(
            androidChannelId = "orders",
            androidConfig = LiveActivityAndroidConfig(statusChip = StatusChipConfig.CriticalText("8m")),
        )
        show("a", "preparing", config).getOrThrow()
        LiveActivityPushHandler.handleStartOrUpdate<OrderAttributes, OrderState>(
            "a", """{"orderId":"1"}""", """{"status":"arriving"}""",
        ).getOrThrow()
        val notification = manager.activeNotifications.single().notification
        assertEquals(listOf("arriving"), texts())
        assertEquals("orders", notification.channelId)
        assertEquals("8m", notification.extras.getString("android.shortCriticalText"))
    }

    @Test
    fun sealedStatesCanChangeSubclass() = runBlocking {
        LiveActivityManager.registerRenderer(
            TripState::class,
            DefaultProgressRenderer(title = { "Trip" }, text = { "$it" }),
        )
        val id = LiveActivityManager.startOrUpdate("t", order, TripState.Waiting("gate")).getOrThrow().id
        LiveActivityManager.startOrUpdate("t", order, TripState.Driving(8)).getOrThrow()
        assertEquals(listOf("Driving(minutes=8)"), texts())
        assertEquals("Trip", manager.activeNotifications.single().notification.extras
            .getCharSequence(Notification.EXTRA_TITLE).toString())
        LiveActivityPushHandler.handleStateUpdate(
            id, """{"type":"io.github.hazemafaneh.liveactivities.TripState.Waiting","place":"home"}""",
        ).getOrThrow()
        assertEquals(TripState.Waiting("home"), LiveActivityManager.find<OrderAttributes, TripState>("t")?.state?.value)
    }

    @Test
    fun infiniteDurationsNeverExpire() = runBlocking {
        val config = LiveActivityConfig(
            staleAfter = Duration.INFINITE,
            androidConfig = LiveActivityAndroidConfig(timeoutAfter = Duration.INFINITE),
        )
        val activity = show("a", "preparing", config).getOrThrow()
        kotlinx.coroutines.delay(200)
        assertEquals(LiveActivityStatus.Active, activity.status.value)
        assertEquals(0, timeout())
        activity.end(OrderState("delivered"), DismissalPolicy.After(Duration.INFINITE)).getOrThrow()
        kotlinx.coroutines.delay(200)
        assertEquals(listOf("delivered"), texts())
        assertEquals(0, timeout())
        relaunch()
        LiveActivityManager.find<OrderAttributes, OrderState>("a")
        assertEquals(listOf("delivered"), texts())
    }

    @Test
    fun cancellingTheCallerStillEndsEverything() = runBlocking {
        show("a", "one").getOrThrow()
        show("b", "two").getOrThrow()
        val job = launch(Dispatchers.Unconfined) { LiveActivityManager.endAll() }
        job.cancel()
        job.join()
        assertEquals(emptyList(), texts())
    }

    @Test
    fun overlappingCallsLeaveTheKeysUpToDate() = runBlocking {
        val running = show("a", "x").getOrThrow()
        repeat(150) { round ->
            val ending = show("b", "x").getOrThrow()
            listOf(
                launch(Dispatchers.Default) { running.update(OrderState("$round")).getOrThrow() },
                launch(Dispatchers.Default) { ending.end().getOrThrow() },
            ).forEach { it.join() }
            assertEquals(setOf("a"), LiveActivityManager.activeKeys.value)
        }
    }
}
