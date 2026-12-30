package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.internal.ActivityPublisher
import io.github.hazemafaneh.liveactivities.internal.ActivitySnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import kotlin.test.Test
import kotlin.test.assertEquals

class ActivityPublisherTest {

    @Test
    fun overlappingCallsEndOnTheLatestSnapshot() = runTest {
        val version = MutableStateFlow(0)
        val publisher = ActivityPublisher { ActivitySnapshot(emptyList(), setOf("${version.value}")) }
        repeat(300) {
            withContext(Dispatchers.Default) {
                repeat(8) {
                    launch {
                        version.update { it + 1 }
                        publisher.publish()
                    }
                }
            }
            assertEquals(setOf("${version.value}"), publisher.activeKeys.value)
        }
    }
}
