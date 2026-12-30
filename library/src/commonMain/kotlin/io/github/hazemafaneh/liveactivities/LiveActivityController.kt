package io.github.hazemafaneh.liveactivities

import kotlinx.coroutines.flow.StateFlow
import kotlin.reflect.KClass

/**
 * Creates, updates, and ends Live Activities. Implemented by [LiveActivityManager].
 *
 * Depend on this interface instead of [LiveActivityManager] in code you want to unit test, and
 * pass a [io.github.hazemafaneh.liveactivities.testing.FakeLiveActivityController] in the test.
 */
public interface LiveActivityController {

    /** Every Live Activity currently tracked by this process, including stale and ended ones. */
    public val activities: StateFlow<List<LiveActivity<*, *>>>

    /**
     * Keys of every running activity started with one.
     *
     * Includes activities from an earlier launch and, on iOS, ones started by a push. Pass a key
     * to [find] to get the activity itself.
     */
    public val activeKeys: StateFlow<Set<String>>

    /**
     * The APNs token a server uses to start an activity while the app is not running, or `null`.
     *
     * Needs iOS 17.2 and arrives asynchronously. It belongs to the app, so one token covers all
     * your activity types. Always `null` on Android, where a push goes through
     * `LiveActivityPushHandler`.
     */
    public val pushToStartToken: StateFlow<String?>

    /** Whether the user currently permits Live Activities for this app. */
    public val areActivitiesEnabled: StateFlow<Boolean>

    /**
     * Starts a new Live Activity.
     *
     * @param attributes the immutable metadata for the activity.
     * @param initialState the first content state to display.
     * @param config optional per-activity configuration.
     * @return a [LiveActivity] handle on success, or a [LiveActivityException] on failure.
     */
    public suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> start(
        attributes: A,
        initialState: S,
        config: LiveActivityConfig = LiveActivityConfig(),
    ): Result<LiveActivity<A, S>>

    /**
     * Updates the running activity that has this [key], or starts one if there is none.
     *
     * Prefer this to [start] when an activity stands for something with its own identity, such as
     * an order. It finds activities started before the app was last closed or killed, so calling
     * it on every launch keeps one activity on screen instead of adding another.
     *
     * An activity that has ended does not count as running; its key can be used again.
     *
     * @param key identifies what the activity is about, for example an order id. Use a different
     *   key for each activity you want on screen at the same time.
     * @param attributes used only when starting. A running activity keeps its original attributes.
     * @param state the content state to display.
     * @param config replaces a running activity's configuration, except
     *   [LiveActivityConfig.pushType], which is fixed when the activity starts. `null` keeps the
     *   one it has, or uses the defaults when starting.
     * @return the [LiveActivity] handle on success. Fails if the running activity was started with
     *   a different attributes type.
     */
    public suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startOrUpdate(
        key: String,
        attributes: A,
        state: S,
        config: LiveActivityConfig? = null,
    ): Result<LiveActivity<A, S>>

    /**
     * Returns the running activity with this [key] without changing it, or `null` if there is
     * none or it was started with other types.
     *
     * [stateType] may be the sealed type that your states share.
     *
     * Use it to read back what an activity from an earlier launch, or one started by a push, is
     * showing. The reified [find] extension is easier to call.
     */
    public suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> find(
        key: String,
        attributesType: KClass<A>,
        stateType: KClass<S>,
    ): LiveActivity<A, S>?

    /**
     * Replaces the content state of a running activity.
     *
     * Fails with [LiveActivityException.ActivityNotFound] once the activity has ended.
     *
     * @param activityId the [LiveActivity.id] of the activity to update.
     * @param newState the new content state to display.
     * @return [Unit] on success, or a [LiveActivityException] on failure.
     */
    public suspend fun <S : LiveActivityContentState> update(
        activityId: String,
        newState: S,
    ): Result<Unit>

    /**
     * Ends a running activity.
     *
     * @param activityId the [LiveActivity.id] of the activity to end.
     * @param dismissalPolicy when the activity should be removed from the screen.
     * @return [Unit] on success, or a [LiveActivityException] on failure.
     */
    public suspend fun end(
        activityId: String,
        dismissalPolicy: DismissalPolicy = DismissalPolicy.Immediate,
    ): Result<Unit>

    /**
     * Shows [finalState] and ends a running activity, for example with "Delivered".
     *
     * There is no default [dismissalPolicy]: with [DismissalPolicy.Immediate] the user would not
     * see the final state.
     */
    public suspend fun <S : LiveActivityContentState> end(
        activityId: String,
        finalState: S,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit>

    /**
     * Ends every running activity.
     *
     * @param dismissalPolicy when the activities should be removed from the screen.
     * @return [Unit] on success, or a [LiveActivityException] on failure.
     */
    public suspend fun endAll(
        dismissalPolicy: DismissalPolicy = DismissalPolicy.Immediate,
    ): Result<Unit>
}

/** Reified convenience for [LiveActivityController.find]. */
public suspend inline fun <reified A : LiveActivityAttributes, reified S : LiveActivityContentState>
    LiveActivityController.find(key: String): LiveActivity<A, S>? = find(key, A::class, S::class)
