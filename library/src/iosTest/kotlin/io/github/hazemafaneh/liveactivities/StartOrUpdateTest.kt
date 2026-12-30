package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.internal.RestoredActivity
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Stands in for ActivityKit: like the real one, it outlives the Kotlin side's memory. */
private class FakeSystem : LiveActivityBridge {
    val activities = linkedMapOf<String, RestoredActivity>()

    override fun areActivitiesEnabled() = true

    override fun start(
        activityId: String,
        key: String?,
        attributesTypeName: String,
        attributesJson: String,
        contentStateJson: String,
        staleAfterSeconds: Double,
        requestPushToken: Boolean,
    ) {
        activities[activityId] = RestoredActivity(
            activityId, key, attributesTypeName, attributesJson, contentStateJson, "Active",
        )
        if (requestPushToken) LiveActivityManager.notifyPushToken(activityId, "early")
        LiveActivityManager.notifyStartResult(activityId, true, null)
    }

    override fun update(activityId: String, contentStateJson: String, staleAfterSeconds: Double) {
        activities[activityId] = activities.getValue(activityId).copy(contentStateJson = contentStateJson)
    }

    override fun end(activityId: String, finalContentStateJson: String?, dismissalSeconds: Double) {
        if (dismissalSeconds > 0) {
            activities[activityId] = activities.getValue(activityId).let {
                it.copy(status = "Ended", contentStateJson = finalContentStateJson ?: it.contentStateJson)
            }
        } else {
            activities.remove(activityId)
            LiveActivityManager.notifyStatusChanged(activityId, "Dismissed")
        }
    }

    override fun restoreActivities(): String =
        Json.encodeToString(ListSerializer(RestoredActivity.serializer()), activities.values.toList())
}

class StartOrUpdateTest {

    private val system = FakeSystem()
    private val order = OrderAttributes("1")

    @BeforeTest
    fun setUp() = LiveActivityManager.register(system)

    @AfterTest
    fun tearDown() = LiveActivityManager.simulateProcessDeath()

    private fun relaunch() {
        LiveActivityManager.simulateProcessDeath()
        LiveActivityManager.register(system)
    }

    private suspend fun show(status: String) =
        LiveActivityManager.startOrUpdate("a", order, OrderState(status))

    @Test
    fun sameKeyUpdatesTheSameActivity() = runTest {
        val first = show("preparing").getOrThrow()
        val second = show("arriving").getOrThrow()
        assertEquals(first.id, second.id)
        assertEquals("arriving", first.state.value.status)
        assertEquals(1, system.activities.size)
    }

    @Test
    fun sameKeyIsFoundAfterRelaunch() = runTest {
        val before = show("preparing").getOrThrow()
        relaunch()
        val after = LiveActivityManager.startOrUpdate("a", OrderAttributes("changed"), OrderState("arriving"))
            .getOrThrow()
        assertEquals(before.id, after.id)
        assertEquals("1", after.attributes.orderId)
        assertEquals("""{"status":"arriving"}""", system.activities.values.single().contentStateJson)
        assertEquals(listOf(after.id), LiveActivityManager.activities.value.map { it.id })
    }

    @Test
    fun activitiesFromAnEarlierLaunchCanBeUpdatedAndEndedById() = runTest {
        val before = show("preparing").getOrThrow()
        relaunch()
        LiveActivityManager.update(before.id, OrderState("arriving")).getOrThrow()
        LiveActivityManager.endAll().getOrThrow()
        assertTrue(system.activities.isEmpty())
    }

    @Test
    fun endedActivityIsNotUpdatedAndItsKeyCanBeReused() = runTest {
        val first = show("preparing").getOrThrow()
        LiveActivityManager.end(first.id, DismissalPolicy.After(1.minutes)).getOrThrow()
        assertEquals(LiveActivityStatus.Ended, first.status.value)
        assertIs<LiveActivityException.ActivityNotFound>(
            LiveActivityManager.update(first.id, OrderState("x")).exceptionOrNull(),
        )
        assertNotEquals(first.id, show("again").getOrThrow().id)
    }

    @Test
    fun differentStateTypeForTheSameKeyFails() = runTest {
        show("preparing").getOrThrow()
        assertIs<IllegalArgumentException>(
            LiveActivityManager.startOrUpdate("a", order, OtherState(1)).exceptionOrNull(),
        )
    }

    @Test
    fun pushTokenArrivingBeforeStartReturnsIsKept() = runTest {
        val activity = LiveActivityManager.start(
            order, OrderState("x"), LiveActivityConfig(pushType = PushType.Token),
        ).getOrThrow()
        assertEquals("early", activity.pushToken.value)
    }

    @Test
    fun pushedStateReachesTheHandle() = runTest {
        val activity = show("preparing").getOrThrow()
        LiveActivityManager.notifyStateChanged(activity.id, """{"status":"pushed"}""")
        assertEquals("pushed", activity.state.value.status)
    }

    @Test
    fun findReadsBackAnActivityAfterRelaunch() = runTest {
        val before = show("arriving").getOrThrow()
        relaunch()
        assertEquals(setOf("a"), LiveActivityManager.activeKeys.value)
        assertEquals(null, LiveActivityManager.find<OrderAttributes, OtherState>("a"))
        val found = LiveActivityManager.find<OrderAttributes, OrderState>("a")
        assertEquals(before.id, found?.id)
        assertEquals("arriving", found?.state?.value?.status)
    }

    @Test
    fun activityStartedByPushCanBeFound() = runTest {
        system.activities["pushed"] = RestoredActivity(
            activityId = "pushed",
            key = "b",
            attributesTypeName = "io.github.hazemafaneh.liveactivities.OrderAttributes",
            attributesJson = """{"orderId":"2"}""",
            contentStateJson = """{"status":"preparing"}""",
            status = "Active",
        )
        LiveActivityManager.notifyActivitiesChanged()
        assertEquals(setOf("b"), LiveActivityManager.activeKeys.value)
        LiveActivityManager.notifyPushToken("pushed", "token")
        val found = LiveActivityManager.find<OrderAttributes, OrderState>("b")
        assertEquals("2", found?.attributes?.orderId)
        assertEquals("token", found?.pushToken?.value)
    }

    @Test
    fun finalStateIsSentWhenEnding() = runTest {
        val activity = show("arriving").getOrThrow()
        activity.end(OrderState("delivered"), DismissalPolicy.After(1.minutes)).getOrThrow()
        assertEquals("""{"status":"delivered"}""", system.activities.values.single().contentStateJson)
        assertEquals("delivered", activity.state.value.status)
        assertTrue(LiveActivityManager.activeKeys.value.isEmpty())
    }
}
