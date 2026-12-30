package io.github.hazemafaneh.liveactivities.testing

import io.github.hazemafaneh.liveactivities.DismissalPolicy
import io.github.hazemafaneh.liveactivities.LiveActivity
import io.github.hazemafaneh.liveactivities.LiveActivityAttributes
import io.github.hazemafaneh.liveactivities.LiveActivityConfig
import io.github.hazemafaneh.liveactivities.LiveActivityContentState
import io.github.hazemafaneh.liveactivities.LiveActivityController
import io.github.hazemafaneh.liveactivities.LiveActivityException
import io.github.hazemafaneh.liveactivities.LiveActivityStatus
import io.github.hazemafaneh.liveactivities.internal.keyTypeMismatch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlin.reflect.KClass

/**
 * An in-memory [LiveActivityController] for unit tests. It shows nothing and needs no device.
 *
 * An activity ended with a delay stays [LiveActivityStatus.Ended] until you call [dismiss]; no
 * timers run. Not thread-safe: use it from one test coroutine at a time.
 */
public class FakeLiveActivityController : LiveActivityController {

    private class Entry(
        val handle: LiveActivity<*, *>,
        val state: MutableStateFlow<LiveActivityContentState>,
        val status: MutableStateFlow<LiveActivityStatus>,
        val pushToken: MutableStateFlow<String?>,
    ) {
        val isRunning: Boolean
            get() = status.value == LiveActivityStatus.Active ||
                status.value == LiveActivityStatus.Stale
    }

    private val entries = linkedMapOf<String, Entry>()
    private var nextId = 1

    private val _activities = MutableStateFlow<List<LiveActivity<*, *>>>(emptyList())
    override val activities: StateFlow<List<LiveActivity<*, *>>> = _activities.asStateFlow()

    private val _activeKeys = MutableStateFlow<Set<String>>(emptySet())
    override val activeKeys: StateFlow<Set<String>> = _activeKeys.asStateFlow()

    /** Set to `false` to make starting fail with [LiveActivityException.NotAuthorized]. */
    override val areActivitiesEnabled: MutableStateFlow<Boolean> = MutableStateFlow(true)

    override val pushToStartToken: MutableStateFlow<String?> = MutableStateFlow(null)

    /** When set, every operation that returns a [Result] fails with this. */
    public var failure: Throwable? = null

    override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> start(
        attributes: A,
        initialState: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> = startWithKey(null, attributes, initialState)

    @Suppress("UNCHECKED_CAST")
    override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startOrUpdate(
        key: String,
        attributes: A,
        state: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> {
        val entry = running(key) ?: return startWithKey(key, attributes, state)
        if (!entry.hasTypes(attributes::class, state::class)) {
            return Result.failure(keyTypeMismatch(key))
        }
        return update(entry.handle.id, state).map { entry.handle as LiveActivity<A, S> }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> find(
        key: String,
        attributesType: KClass<A>,
        stateType: KClass<S>,
    ): LiveActivity<A, S>? = running(key)
        ?.takeIf { it.hasTypes(attributesType, stateType) }
        ?.let { it.handle as LiveActivity<A, S> }

    override suspend fun <S : LiveActivityContentState> update(
        activityId: String,
        newState: S,
    ): Result<Unit> {
        failure?.let { return Result.failure(it) }
        val entry = entries[activityId]?.takeIf { it.isRunning } ?: return notFound(activityId)
        entry.state.value = newState
        entry.status.value = LiveActivityStatus.Active
        return Result.success(Unit)
    }

    override suspend fun end(activityId: String, dismissalPolicy: DismissalPolicy): Result<Unit> {
        failure?.let { return Result.failure(it) }
        val entry = entries[activityId] ?: return notFound(activityId)
        if (dismissalPolicy == DismissalPolicy.Immediate) {
            dismiss(activityId)
        } else {
            entry.status.value = LiveActivityStatus.Ended
            publish()
        }
        return Result.success(Unit)
    }

    override suspend fun <S : LiveActivityContentState> end(
        activityId: String,
        finalState: S,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit> {
        failure?.let { return Result.failure(it) }
        val entry = entries[activityId] ?: return notFound(activityId)
        entry.state.value = finalState
        return end(activityId, dismissalPolicy)
    }

    override suspend fun endAll(dismissalPolicy: DismissalPolicy): Result<Unit> {
        failure?.let { return Result.failure(it) }
        entries.keys.toList().forEach { end(it, dismissalPolicy) }
        return Result.success(Unit)
    }

    /** Removes an activity, as when the user swipes it away. */
    public fun dismiss(activityId: String) {
        val entry = entries.remove(activityId) ?: return
        entry.status.value = LiveActivityStatus.Dismissed
        publish()
    }

    /** Marks an activity [LiveActivityStatus.Stale], as when no update arrives in time. */
    public fun markStale(activityId: String) {
        entries[activityId]?.takeIf { it.isRunning }?.status?.value = LiveActivityStatus.Stale
    }

    /** Delivers an APNs push token to an activity. */
    public fun setPushToken(activityId: String, token: String?) {
        entries[activityId]?.pushToken?.value = token
    }

    @Suppress("UNCHECKED_CAST")
    private fun <A : LiveActivityAttributes, S : LiveActivityContentState> startWithKey(
        key: String?,
        attributes: A,
        state: S,
    ): Result<LiveActivity<A, S>> {
        failure?.let { return Result.failure(it) }
        if (!areActivitiesEnabled.value) return Result.failure(LiveActivityException.NotAuthorized())
        val stateFlow = MutableStateFlow(state)
        val status = MutableStateFlow(LiveActivityStatus.Active)
        val pushToken = MutableStateFlow<String?>(null)
        val handle = LiveActivity(
            id = "fake_${nextId++}",
            key = key,
            attributes = attributes,
            state = stateFlow.asStateFlow(),
            pushToken = pushToken.asStateFlow(),
            status = status.asStateFlow(),
            controller = this,
        )
        entries[handle.id] =
            Entry(handle, stateFlow as MutableStateFlow<LiveActivityContentState>, status, pushToken)
        publish()
        return Result.success(handle)
    }

    private fun running(key: String): Entry? =
        entries.values.firstOrNull { it.handle.key == key && it.isRunning }

    private fun Entry.hasTypes(attributes: KClass<*>, state: KClass<*>): Boolean =
        handle.attributes::class == attributes && this.state.value::class == state

    private fun notFound(id: String): Result<Unit> =
        Result.failure(LiveActivityException.ActivityNotFound(id))

    private fun publish() {
        _activities.value = entries.values.map { it.handle }
        _activeKeys.value = entries.values.filter { it.isRunning }.mapNotNull { it.handle.key }.toSet()
    }
}
