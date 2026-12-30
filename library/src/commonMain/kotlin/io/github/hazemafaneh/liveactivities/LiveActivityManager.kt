package io.github.hazemafaneh.liveactivities

import kotlinx.coroutines.flow.StateFlow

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
public expect object LiveActivityManager {

    /** Every Live Activity currently tracked by this process, including stale and ended ones. */
    public val activities: StateFlow<List<LiveActivity<*, *>>>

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
     * @param config applied in both cases, except [LiveActivityConfig.pushType], which is fixed
     *   when the activity starts.
     * @return the [LiveActivity] handle on success. Fails if the running activity was started with
     *   different attribute or state types.
     */
    public suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startOrUpdate(
        key: String,
        attributes: A,
        state: S,
        config: LiveActivityConfig = LiveActivityConfig(),
    ): Result<LiveActivity<A, S>>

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
     * Ends every running activity.
     *
     * @param dismissalPolicy when the activities should be removed from the screen.
     * @return [Unit] on success, or a [LiveActivityException] on failure.
     */
    public suspend fun endAll(
        dismissalPolicy: DismissalPolicy = DismissalPolicy.Immediate,
    ): Result<Unit>
}
