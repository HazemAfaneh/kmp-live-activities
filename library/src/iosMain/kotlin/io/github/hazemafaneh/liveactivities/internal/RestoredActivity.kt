package io.github.hazemafaneh.liveactivities.internal

import kotlinx.serialization.Serializable

/**
 * An activity the system still holds from an earlier launch, as reported by the Swift package.
 *
 * Its payloads stay as JSON because Kotlin/Native cannot look a type up by name; the types become
 * known when the app calls `startOrUpdate`.
 */
@Serializable
internal data class RestoredActivity(
    val activityId: String,
    val key: String? = null,
    val attributesTypeName: String,
    val attributesJson: String,
    val contentStateJson: String,
    val status: String,
    val pushToken: String? = null,
    val staleAfterSeconds: Double? = null,
)
