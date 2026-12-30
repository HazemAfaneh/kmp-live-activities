package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.internal.ActivityCodec
import kotlin.reflect.KClass

/**
 * Vendor-neutral entry point for applying server-pushed Live Update content on Android.
 *
 * KMP-LiveActivities deliberately does not depend on Firebase or any messaging SDK. Call this
 * from your own `FirebaseMessagingService.onMessageReceived` — or any other push pipeline —
 * with the activity id and the JSON-encoded new content state carried in the message payload.
 *
 * ```kotlin
 * class MyMessagingService : FirebaseMessagingService() {
 *     override fun onMessageReceived(message: RemoteMessage) {
 *         val id = message.data["activityId"] ?: return
 *         val stateJson = message.data["state"] ?: return
 *         runBlocking { LiveActivityPushHandler.handleStateUpdate(id, stateJson) }
 *     }
 * }
 * ```
 */
public object LiveActivityPushHandler {

    /**
     * Applies a server-pushed content-state update to a running Live Update.
     *
     * @param activityId the [LiveActivity.id] carried in the push payload.
     * @param stateJson the new content state, JSON-encoded with the schema kotlinx serialization
     *   produces for the activity's state type.
     * @return [Unit] on success, or a [LiveActivityException] on failure.
     */
    public suspend fun handleStateUpdate(activityId: String, stateJson: String): Result<Unit> =
        LiveActivityManager.applyRemoteUpdate(activityId, stateJson)

    /**
     * Shows an activity from a push: updates the running one with this [key], or starts it.
     *
     * Works while the app is in the background or not running, provided `Application.onCreate`
     * calls `LiveActivityManager.init` and registers a renderer for [stateType].
     *
     * @param attributesJson the attributes, JSON-encoded as kotlinx serialization does.
     * @param stateJson the content state, JSON-encoded as kotlinx serialization does.
     * @param config `null` keeps a running activity's configuration, or starts with the defaults.
     *   Pass one if your activities need their own icon or channel when a push starts them.
     */
    public suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> handleStartOrUpdate(
        key: String,
        attributesJson: String,
        stateJson: String,
        attributesType: KClass<A>,
        stateType: KClass<S>,
        config: LiveActivityConfig? = null,
    ): Result<LiveActivity<A, S>> {
        val (attributes, state) = runCatching {
            ActivityCodec.decode(attributesType, attributesJson) to
                ActivityCodec.decode(stateType, stateJson)
        }.getOrElse {
            return Result.failure(
                LiveActivityException.SerializationFailed("Failed to decode the push payload.", it),
            )
        }
        return LiveActivityManager.startOrUpdate(key, attributes, state, config)
    }

    /** Reified convenience for [handleStartOrUpdate]. */
    public suspend inline fun <reified A : LiveActivityAttributes, reified S : LiveActivityContentState>
        handleStartOrUpdate(
        key: String,
        attributesJson: String,
        stateJson: String,
        config: LiveActivityConfig? = null,
    ): Result<LiveActivity<A, S>> =
        handleStartOrUpdate(key, attributesJson, stateJson, A::class, S::class, config)
}
