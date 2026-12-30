package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.testing.FakeLiveActivityController
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

class FakeLiveActivityControllerTest {

    private val fake = FakeLiveActivityController()

    private suspend fun show(status: String) =
        fake.startOrUpdate("a", OrderAttributes("1"), OrderState(status))

    @Test
    fun keyedActivityIsUpdatedAndFound() = runTest {
        val first = show("preparing").getOrThrow()
        assertSame(first, show("arriving").getOrThrow())
        assertSame(first, fake.find<OrderAttributes, OrderState>("a"))
        assertNull(fake.find<OrderAttributes, OtherState>("a"))
        assertEquals("arriving", first.state.value.status)
        assertEquals(setOf("a"), fake.activeKeys.value)
    }

    @Test
    fun handleUpdatesAndEndsThroughTheFake() = runTest {
        val activity = show("preparing").getOrThrow()
        activity.update(OrderState("arriving")).getOrThrow()
        assertEquals("arriving", activity.state.value.status)
        activity.end(OrderState("delivered"), DismissalPolicy.After(1.minutes)).getOrThrow()
        assertEquals("delivered", activity.state.value.status)
        assertEquals(LiveActivityStatus.Ended, activity.status.value)
        assertTrue(fake.activeKeys.value.isEmpty())
        assertIs<LiveActivityException.ActivityNotFound>(activity.update(OrderState("x")).exceptionOrNull())
        fake.dismiss(activity.id)
        assertEquals(LiveActivityStatus.Dismissed, activity.status.value)
        assertTrue(fake.activities.value.isEmpty())
    }

    @Test
    fun failuresCanBeSimulated() = runTest {
        fake.areActivitiesEnabled.value = false
        assertIs<LiveActivityException.NotAuthorized>(show("x").exceptionOrNull())
        fake.areActivitiesEnabled.value = true
        fake.failure = LiveActivityException.BudgetExceeded()
        assertIs<LiveActivityException.BudgetExceeded>(show("x").exceptionOrNull())
    }

    @Test
    fun sealedStatesCanChangeSubclass() = runTest {
        fake.startOrUpdate("t", OrderAttributes("1"), TripState.Waiting("gate")).getOrThrow()
        fake.startOrUpdate("t", OrderAttributes("1"), TripState.Driving(8)).getOrThrow()
        assertEquals(TripState.Driving(8), fake.find<OrderAttributes, TripState>("t")?.state?.value)
    }
}
