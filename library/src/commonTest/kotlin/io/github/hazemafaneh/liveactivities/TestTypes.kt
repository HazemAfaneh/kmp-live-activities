package io.github.hazemafaneh.liveactivities

import kotlinx.serialization.Serializable

@Serializable
data class OrderAttributes(val orderId: String) : LiveActivityAttributes

@Serializable
data class OrderState(val status: String) : LiveActivityContentState

@Serializable
data class OtherState(val value: Int) : LiveActivityContentState
