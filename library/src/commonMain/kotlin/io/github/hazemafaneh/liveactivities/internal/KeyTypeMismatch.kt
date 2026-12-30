package io.github.hazemafaneh.liveactivities.internal

internal fun keyTypeMismatch(key: String): Throwable = IllegalArgumentException(
    "The running Live Activity with key '$key' was started with different attribute or state " +
        "types. Use a separate key for each kind of activity.",
)
