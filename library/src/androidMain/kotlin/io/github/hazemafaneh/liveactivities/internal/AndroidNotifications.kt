package io.github.hazemafaneh.liveactivities.internal

import android.app.Notification
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.core.app.NotificationChannelCompat
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.graphics.drawable.IconCompat
import io.github.hazemafaneh.liveactivities.LiveActivityConfig
import io.github.hazemafaneh.liveactivities.LiveActivityDismissReceiver
import io.github.hazemafaneh.liveactivities.LiveActivityNotificationContent
import io.github.hazemafaneh.liveactivities.ProgressStyleData
import io.github.hazemafaneh.liveactivities.StatusChipConfig
import io.github.hazemafaneh.liveactivities.requestPromotion

/**
 * Builds [Notification]s for Live Updates using `NotificationCompat.ProgressStyle` and the
 * Android 16 promotion APIs.
 *
 * Promotion to the status bar + top-of-shade requires *all* of the following to be true at
 * post time; this builder is the single place that enforces them:
 *
 *  - Channel importance is at least `IMPORTANCE_DEFAULT` (we default to it).
 *  - The notification is ongoing.
 *  - A `ProgressStyle` (or `CallStyle` / `BigTextStyle`) is attached — never a `RemoteViews`.
 *  - `setRequestPromotedOngoing(true)` is called.
 *  - The app declares both `POST_NOTIFICATIONS` and `POST_PROMOTED_NOTIFICATIONS` in the
 *    merged manifest, and `POST_NOTIFICATIONS` has been granted at runtime on API 33+.
 *
 * The first four are this object's job; the last is the consumer's.
 */
internal object AndroidNotifications {

    private const val TAG: String = "LiveActivities"

    /** Creates (or updates) the notification channel the Live Update notifications post to. */
    fun ensureChannel(context: Context, config: LiveActivityConfig) {
        val channel = NotificationChannelCompat.Builder(
            config.androidChannelId,
            NotificationManagerCompat.IMPORTANCE_DEFAULT,
        )
            .setName(config.androidConfig.channelName)
            .apply { config.androidConfig.channelDescription?.let(::setDescription) }
            .build()
        NotificationManagerCompat.from(context).createNotificationChannel(channel)
    }

    /**
     * Builds a notification for [content] using `NotificationCompat.ProgressStyle` and asks
     * Android 16 to promote it via [NotificationCompat.Builder.requestPromotion].
     *
     * Returns `null` only when no usable title can be derived (renderer returned blank AND the
     * application label is also blank) — caller should treat that as a fatal misconfiguration.
     */
    fun build(
        context: Context,
        config: LiveActivityConfig,
        content: LiveActivityNotificationContent,
        activityId: String,
        notificationId: Int,
        timeoutAfterMillis: Long? = null,
    ): BuiltNotification? {
        val iconRes = resolveSmallIcon(context, config.androidSmallIconResName)
        val title = resolveTitle(context, content.title) ?: run {
            Log.e(
                TAG,
                "Live Activity $activityId has no title and the application label is blank — " +
                    "refusing to post.",
            )
            return null
        }

        val builder = NotificationCompat.Builder(context, config.androidChannelId)
            .setContentTitle(title)
            .setContentText(content.text)
            .setSmallIcon(iconRes)
            .setOnlyAlertOnce(true)
            .setDeleteIntent(buildDeleteIntent(context, activityId, notificationId))
            .requestPromotion()
        if (config.androidConfig.showAsGeminiAutomationOnSamsung) applySamsungLiveNotification(builder)

        // The system enforces this, so it works even if this process is gone by then.
        timeoutAfterMillis?.let(builder::setTimeoutAfter)

        val tapIntent = content.contentIntent ?: buildContentIntent(context, notificationId)
        tapIntent?.let(builder::setContentIntent)

        content.subText?.let(builder::setSubText)
        content.accentColor?.let(builder::setColor)

        val chip = content.statusChip ?: config.androidConfig.statusChip
        applyStatusChip(builder, chip)

        val progress = content.progressStyle
        val promotable: Boolean
        if (progress != null) {
            builder.setStyle(buildProgressStyle(context, progress))
            promotable = true
        } else {
            Log.w(
                TAG,
                "Live Activity $activityId has no progressStyle — Android 16 will NOT promote " +
                    "this notification. Falling back to a standard ongoing notification.",
            )
            promotable = false
        }

        val notification = builder.build()
        return BuiltNotification(notification = notification, promotionRequested = promotable)
    }

    /**
     * Asks Samsung's One UI to show this live without the app being on Samsung's list.
     *
     * One UI only shows live notifications from apps on Samsung's own list, unless the user turns
     * on "Live notifications for all apps" in Developer options. SystemUI skips that list for a
     * promotable notification carrying this extra, which means "Gemini is automating this app".
     * The same value also turns on Gemini's glow and branding, so the two cannot be separated and
     * this must stay opt-in. The key is undocumented, so Samsung may change it; other devices ignore it, and without it the notification still posts as a normal one.
     *
     * Do not add `android.ongoingActivityNoti.style`: it selects Samsung's private card format,
     * which bypasses the Live Update path this relies on.
     */
    private fun applySamsungLiveNotification(builder: NotificationCompat.Builder) {
        if (!Build.MANUFACTURER.equals("samsung", ignoreCase = true)) return
        builder.addExtras(Bundle().apply { putBoolean(SAMSUNG_AUTOMATION_EXTRA, true) })
    }

    private fun buildProgressStyle(
        context: Context,
        data: ProgressStyleData,
    ): NotificationCompat.ProgressStyle {
        val style = NotificationCompat.ProgressStyle()
            .setProgress(data.progress.coerceIn(0, PROGRESS_MAX))
            .setProgressIndeterminate(data.isIndeterminate)

        if (data.segments.isNotEmpty()) {
            style.setProgressSegments(
                data.segments.map { seg ->
                    NotificationCompat.ProgressStyle.Segment(seg.length).apply {
                        seg.color?.let(::setColor)
                    }
                },
            )
        } else {
            // ProgressStyle requires at least one segment to render a track.
            style.setProgressSegments(
                listOf(NotificationCompat.ProgressStyle.Segment(PROGRESS_MAX)),
            )
        }

        if (data.points.isNotEmpty()) {
            // NotificationCompat.ProgressStyle.Point currently exposes color only; iconResId on
            // the data class is forward-compat for the day per-point icons land in androidx.core.
            style.setProgressPoints(
                data.points.map { point ->
                    NotificationCompat.ProgressStyle.Point(point.position).apply {
                        point.color?.let(::setColor)
                    }
                },
            )
        }

        data.startIconResId?.let {
            style.setProgressStartIcon(IconCompat.createWithResource(context, it))
        }
        data.endIconResId?.let {
            style.setProgressEndIcon(IconCompat.createWithResource(context, it))
        }
        data.trackerIconResId?.let {
            style.setProgressTrackerIcon(IconCompat.createWithResource(context, it))
        }

        return style
    }

    private fun applyStatusChip(builder: NotificationCompat.Builder, chip: StatusChipConfig?) {
        when (chip) {
            null -> Unit
            is StatusChipConfig.CriticalText -> builder.setShortCriticalText(chip.text)
            is StatusChipConfig.Chronometer -> {
                builder
                    .setWhen(chip.baseEpochMillis)
                    .setUsesChronometer(true)
                    .setChronometerCountDown(chip.countDown)
                    .setShowWhen(chip.showWhen)
            }
        }
    }

    /**
     * Builds the intent fired when the user taps the notification body. Defaults to the app's own
     * launcher activity, resolved from the package manager, so tapping a Live Update opens the app
     * (matching the iOS behaviour). Returns `null` if the app declares no launcher activity.
     */
    private fun buildContentIntent(
        context: Context,
        notificationId: Int,
    ): PendingIntent? {
        val launch = context.packageManager.getLaunchIntentForPackage(context.packageName)
            ?: run {
                Log.w(TAG, "No launcher activity found for ${context.packageName}; tap will be a no-op.")
                return null
            }
        launch.apply {
            // Bring an existing task to the front rather than spawning a duplicate activity.
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
        }
        return PendingIntent.getActivity(
            context,
            notificationId,
            launch,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun buildDeleteIntent(
        context: Context,
        activityId: String,
        notificationId: Int,
    ): PendingIntent {
        val intent = Intent(context, LiveActivityDismissReceiver::class.java).apply {
            // Explicit package binding so the broadcast can't be hijacked by another app.
            setPackage(context.packageName)
            putExtra(LiveActivityDismissReceiver.EXTRA_ACTIVITY_ID, activityId)
        }
        return PendingIntent.getBroadcast(
            context,
            notificationId,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun resolveTitle(context: Context, candidate: String): String? {
        if (candidate.isNotBlank()) return candidate
        val label = context.applicationInfo.loadLabel(context.packageManager)?.toString()
        return label?.takeIf { it.isNotBlank() }
    }

    private fun resolveSmallIcon(context: Context, resName: String): Int {
        val id = context.resources.getIdentifier(resName, "drawable", context.packageName)
        return if (id != 0) id else context.applicationInfo.icon
    }

    /** Result of [build]; carries the notification plus whether promotion was requested. */
    data class BuiltNotification(
        val notification: Notification,
        val promotionRequested: Boolean,
    )

    private const val PROGRESS_MAX: Int = 100
    internal const val SAMSUNG_AUTOMATION_EXTRA: String = "android.ongoingActivityNoti.automation"
}

/**
 * Logs whether the just-posted notification asked the system for Android 16 promotion.
 *
 * Drives the runtime-verification log line — pair this with
 * `adb shell dumpsys notification --noredact | grep mPromotedOngoing` to confirm the system
 * actually honoured the request.
 */
internal fun logPostResult(activityId: String, promotionRequested: Boolean) {
    val sdkSupportsPromotion = Build.VERSION.SDK_INT >= PROMOTION_SDK_INT
    Log.d(
        "LiveActivities",
        "Posted Live Activity $activityId — promotionRequested=$promotionRequested, " +
            "sdkSupportsPromotion=$sdkSupportsPromotion (SDK ${Build.VERSION.SDK_INT})",
    )
}

private const val PROMOTION_SDK_INT: Int = 36
