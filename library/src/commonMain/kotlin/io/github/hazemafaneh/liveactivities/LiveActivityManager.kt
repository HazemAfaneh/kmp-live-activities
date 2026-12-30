package io.github.hazemafaneh.liveactivities

import kotlinx.coroutines.flow.StateFlow
import kotlin.reflect.KClass

/**
 * The single entry point for creating, updating, and ending Live Activities.
 *
 * The same API backs iOS Live Activities (Dynamic Island + Lock Screen) and Android 16+
 * Live Updates (`Notification.ProgressStyle`). Every operation returns a [Result]; failures are
 * reported as [LiveActivityException] inside [Result.failure] and are never thrown.
 *
 * On Android, call `LiveActivityManager.init(context)` from `Application.onCreate()` before use.
 * On iOS, initialization is lazy; wire up the companion Swift package once in your app entry point.
 */
public expect object LiveActivityManager : LiveActivityController {

    override val activities: StateFlow<List<LiveActivity<*, *>>>

    override val activeKeys: StateFlow<Set<String>>

    override val pushToStartToken: StateFlow<String?>

    override val areActivitiesEnabled: StateFlow<Boolean>

    override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> start(
        attributes: A,
        initialState: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>>

    override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startOrUpdate(
        key: String,
        attributes: A,
        state: S,
        config: LiveActivityConfig?,
    ): Result<LiveActivity<A, S>>

    override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> find(
        key: String,
        attributesType: KClass<A>,
        stateType: KClass<S>,
    ): LiveActivity<A, S>?

    override suspend fun <S : LiveActivityContentState> update(
        activityId: String,
        newState: S,
    ): Result<Unit>

    override suspend fun end(
        activityId: String,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit>

    override suspend fun <S : LiveActivityContentState> end(
        activityId: String,
        finalState: S,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit>

    override suspend fun endAll(
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit>
}
