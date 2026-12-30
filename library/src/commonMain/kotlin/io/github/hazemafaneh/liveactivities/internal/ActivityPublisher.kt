package io.github.hazemafaneh.liveactivities.internal

import io.github.hazemafaneh.liveactivities.LiveActivity
import io.github.hazemafaneh.liveactivities.LiveActivityStatus
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/** The running activities at one moment. */
internal class ActivitySnapshot(val activities: List<LiveActivity<*, *>>, val keys: Set<String>)

/**
 * Publishes [snapshot] to the public flows, always ending on the latest one.
 *
 * Only one caller publishes at a time and others just ask it to go round again, so an older
 * snapshot cannot land last. No lock is held while the flows are set: a collector may run inside
 * the assignment and call back into the manager.
 */
internal class ActivityPublisher(private val snapshot: () -> ActivitySnapshot) {

    private val requests = MutableStateFlow(0)

    private val _activities = MutableStateFlow<List<LiveActivity<*, *>>>(emptyList())
    val activities: StateFlow<List<LiveActivity<*, *>>> = _activities.asStateFlow()

    private val _activeKeys = MutableStateFlow<Set<String>>(emptySet())
    val activeKeys: StateFlow<Set<String>> = _activeKeys.asStateFlow()

    fun publish() {
        val isPublishing = requests.incrementAndCheckBusy()
        if (isPublishing) return
        do {
            val handled = requests.value
            val current = snapshot()
            _activities.value = current.activities
            _activeKeys.value = current.keys
        } while (!requests.compareAndSet(handled, 0))
    }

    private fun MutableStateFlow<Int>.incrementAndCheckBusy(): Boolean {
        while (true) {
            val before = value
            if (compareAndSet(before, before + 1)) return before != 0
        }
    }
}

/** Moves to [next], except that an ended activity can only become dismissed. */
internal fun MutableStateFlow<LiveActivityStatus>.advanceTo(next: LiveActivityStatus) {
    update { current ->
        when (current) {
            LiveActivityStatus.Dismissed -> current
            LiveActivityStatus.Ended -> if (next == LiveActivityStatus.Dismissed) next else current
            else -> next
        }
    }
}

internal val LiveActivityStatus.isRunning: Boolean
    get() = this == LiveActivityStatus.Active || this == LiveActivityStatus.Stale
