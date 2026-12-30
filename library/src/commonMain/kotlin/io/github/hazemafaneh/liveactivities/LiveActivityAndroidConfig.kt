package io.github.hazemafaneh.liveactivities

import kotlin.time.Duration

/**
 * Android-specific extension to [LiveActivityConfig].
 *
 * Covers fields that have no iOS analogue: the notification channel's user-visible
 * metadata and the status-bar chip configuration introduced by Android 16 Live Updates.
 *
 * The Android channel ID itself is still read from [LiveActivityConfig.androidChannelId];
 * the duplicate [channelId] field here is reserved for a future migration where the flat
 * field will be removed.
 *
 * @property timeoutAfter if set, Android removes the notification when no update arrives within
 *   this duration, even if the app is no longer running. Every update restarts the countdown, and
 *   [LiveActivityController.end] replaces it. The activity then becomes
 *   [LiveActivityStatus.Dismissed]. `null`, the default, means no limit. Needs Android 8.0; iOS
 *   has no equivalent and applies its own limit.
 * @property showAsGeminiAutomationOnSamsung if `true`, Samsung phones show the live card and status
 *   chip even though Samsung has not approved the app, but **always with Gemini's glow and branding**,
 *   whether or not the app uses Gemini. It sets an undocumented One UI flag that marks the
 *   notification as Gemini automating the app, so it can mislead users and may stop working. Off
 *   by default: the activity is then a normal ongoing notification on those phones. No effect on
 *   other brands.
 */
public data class LiveActivityAndroidConfig(
    public val channelId: String = "live_activities",
    public val channelName: String = "Live Activities",
    public val channelDescription: String? = null,
    public val statusChip: StatusChipConfig? = null,
    public val timeoutAfter: Duration? = null,
    public val showAsGeminiAutomationOnSamsung: Boolean = false,
)

/** Configures the Android 16 status-bar chip that accompanies a promoted Live Update. */
public sealed interface StatusChipConfig {

    /**
     * Short critical text shown in the status-bar chip.
     *
     * Up to 7 characters render in full; the chip is hard-capped at 96dp width so longer
     * strings are truncated.
     */
    public data class CriticalText(public val text: String) : StatusChipConfig

    /** Chronometer / countdown chip driven by `setUsesChronometer` + `setWhen`. */
    public data class Chronometer(
        public val baseEpochMillis: Long,
        public val countDown: Boolean = false,
        public val showWhen: Boolean = true,
    ) : StatusChipConfig
}
