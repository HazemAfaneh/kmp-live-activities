package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.internal.RestoredActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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
    var lastStaleAfterSeconds = 0.0
    var onStart: () -> Unit = {}
    var afterReport: () -> Unit = {}

    /** Set to hold back ending, which ActivityKit does asynchronously. */
    var heldEnds: MutableList<() -> Unit>? = null

    fun state(): String = Json.parseToJsonElement(activities.values.single().contentStateJson)
        .jsonObject.getValue("status").jsonPrimitive.content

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
            staleAfterSeconds = staleAfterSeconds,
        )
        onStart()
        if (requestPushToken) LiveActivityManager.notifyPushToken(activityId, "early")
        LiveActivityManager.notifyStartResult(activityId, true, null)
    }

    override fun update(activityId: String, contentStateJson: String, staleAfterSeconds: Double) {
        lastStaleAfterSeconds = staleAfterSeconds
        activities[activityId] = activities.getValue(activityId).copy(contentStateJson = contentStateJson)
    }

    override fun end(activityId: String, finalContentStateJson: String?, dismissalSeconds: Double) {
        val held = heldEnds
        if (held == null) endNow(activityId, finalContentStateJson, dismissalSeconds)
        else held += { endNow(activityId, finalContentStateJson, dismissalSeconds) }
    }

    private fun endNow(activityId: String, finalContentStateJson: String?, dismissalSeconds: Double) {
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
            .also { afterReport() }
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
        assertEquals("arriving", system.state())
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
    fun differentAttributesTypeForTheSameKeyFails() = runTest {
        show("preparing").getOrThrow()
        assertIs<IllegalArgumentException>(
            LiveActivityManager.startOrUpdate("a", OtherAttributes(1), OrderState("x")).exceptionOrNull(),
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
        assertEquals("delivered", system.state())
        assertEquals("delivered", activity.state.value.status)
        assertTrue(LiveActivityManager.activeKeys.value.isEmpty())
    }

    @Test
    fun collectorCanCallBackIntoTheManager() = runTest {
        show("preparing").getOrThrow()
        val other = LiveActivityManager.startOrUpdate("b", order, OrderState("x")).getOrThrow()
        val seen = mutableListOf<Set<String>>()
        val collector = launch(Dispatchers.Unconfined) {
            LiveActivityManager.activeKeys.collect { keys ->
                keys.forEach { LiveActivityManager.find<OrderAttributes, OrderState>(it) }
                seen += keys
            }
        }
        other.end().getOrThrow()
        collector.cancel()
        assertEquals(setOf("a"), seen.last())
    }

    @Test
    fun activityBeingEndedIsNotReused() = runTest {
        val before = show("old").getOrThrow()
        relaunch()
        val held = mutableListOf<() -> Unit>()
        system.heldEnds = held
        LiveActivityManager.endAll().getOrThrow()
        val after = show("new").getOrThrow()
        held.forEach { it() }
        assertNotEquals(before.id, after.id)
        assertEquals("new", system.state())
    }

    @Test
    fun staleAfterSurvivesRelaunch() = runTest {
        val config = LiveActivityConfig(staleAfter = 10.minutes)
        val id = LiveActivityManager.startOrUpdate("a", order, OrderState("x"), config).getOrThrow().id
        relaunch()
        LiveActivityManager.update(id, OrderState("y")).getOrThrow()
        assertEquals(600.0, system.lastStaleAfterSeconds)
        LiveActivityManager.find<OrderAttributes, OrderState>("a")!!.update(OrderState("z")).getOrThrow()
        assertEquals(600.0, system.lastStaleAfterSeconds)
    }

    @Test
    fun lateReportsOfOwnUpdatesAreIgnored() = runTest {
        val activity = show("0").getOrThrow()
        val sent = mutableListOf(system.activities.values.single().contentStateJson)
        for (status in listOf("1", "2")) {
            activity.update(OrderState(status)).getOrThrow()
            sent += system.activities.values.single().contentStateJson
        }
        sent.forEach {
            LiveActivityManager.notifyStateChanged(activity.id, it)
            assertEquals("2", activity.state.value.status)
        }
        LiveActivityManager.notifyStateChanged(activity.id, """{"status":"pushed"}""")
        assertEquals("pushed", activity.state.value.status)
    }

    @Test
    fun activityDismissedWhileReconnectingIsReplaced() = runTest {
        val before = show("old").getOrThrow()
        relaunch()
        system.afterReport = {
            system.afterReport = {}
            system.activities.remove(before.id)
            LiveActivityManager.notifyStatusChanged(before.id, "Dismissed")
        }
        val after = show("new").getOrThrow()
        assertNotEquals(before.id, after.id)
        assertEquals("new", system.state())
    }

    @Test
    fun cancellingTheCallerStillPublishesTheActivity() = runTest {
        var job: Job? = null
        system.onStart = { job?.cancel() }
        job = launch { show("preparing") }
        job.join()
        assertEquals(1, system.activities.size)
        assertEquals(setOf("a"), LiveActivityManager.activeKeys.value)
    }

    @Test
    fun rejectedStateDoesNotReachTheHandle() = runTest {
        show("preparing").getOrThrow()
        relaunch()
        assertIs<LiveActivityException.PayloadTooLarge>(show("x".repeat(5000)).exceptionOrNull())
        val found = LiveActivityManager.find<OrderAttributes, OrderState>("a")
        assertEquals("preparing", found?.state?.value?.status)
    }

    @Test
    fun sealedStatesCanChangeSubclass() = runTest {
        LiveActivityManager.startOrUpdate("t", order, TripState.Waiting("gate")).getOrThrow()
        LiveActivityManager.startOrUpdate("t", order, TripState.Driving(8)).getOrThrow()
        relaunch()
        val trip = LiveActivityManager.find<OrderAttributes, TripState>("t")!!
        assertEquals(TripState.Driving(8), trip.state.value)
        LiveActivityManager.notifyStateChanged(
            trip.id, """{"type":"io.github.hazemafaneh.liveactivities.TripState.Waiting","place":"home"}""",
        )
        assertEquals(TripState.Waiting("home"), trip.state.value)
    }
}
