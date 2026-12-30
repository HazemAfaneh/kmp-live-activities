package io.github.hazemafaneh.liveactivities

import kotlinx.serialization.Serializable

@Serializable
data class OrderAttributes(val orderId: String) : LiveActivityAttributes

@Serializable
data class OrderState(val status: String) : LiveActivityContentState

@Serializable
data class OtherState(val value: Int) : LiveActivityContentState

@Serializable
sealed interface TripState : LiveActivityContentState {
    @Serializable
    data class Waiting(val place: String) : TripState

    @Serializable
    data class Driving(val minutes: Int) : TripState
}

@Serializable
data class OtherAttributes(val value: Int) : LiveActivityAttributes
