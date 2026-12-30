@file:OptIn(ExperimentalTime::class)

package io.github.hazemafaneh.liveactivities

import android.app.NotificationManager
import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.core.app.NotificationManagerCompat
import io.github.hazemafaneh.liveactivities.internal.ActivityCodec
import io.github.hazemafaneh.liveactivities.internal.ActivityPublisher
import io.github.hazemafaneh.liveactivities.internal.ActivitySnapshot
import io.github.hazemafaneh.liveactivities.internal.ActivityStore
import io.github.hazemafaneh.liveactivities.internal.AndroidNotifications
import io.github.hazemafaneh.liveactivities.internal.PersistedActivity
import io.github.hazemafaneh.liveactivities.internal.advanceTo
import io.github.hazemafaneh.liveactivities.internal.isRunning
import io.github.hazemafaneh.liveactivities.internal.keyTypeMismatch
import io.github.hazemafaneh.liveactivities.internal.logPostResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.reflect.KClass
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.ExperimentalTime

/**
 * Android implementation of [LiveActivityManager], backed by `Notification.ProgressStyle`
 * (API 36+) with an ongoing `NotificationCompat` fallback on older versions.
 *
 * Call [init] from `Application.onCreate()` before any other member. Register a
 * [LiveActivityRenderer] per content-state type with [registerRenderer] to control the UI;
 * without one, a generic fallback renderer is used. Tracked activities are persisted to a
 * DataStore cache and restored after process death, provided their types are `@Serializable`.
 */
public actual object LiveActivityManager : LiveActivityController {

    private val scope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val notificationIds: AtomicInteger = AtomicInteger(STARTING_NOTIFICATION_ID)
    private val renderers: MutableMap<KClass<*>, LiveActivityRenderer<*>> = ConcurrentHashMap()
    private val attributedRenderers: MutableMap<KClass<*>, AttributedLiveActivityRenderer<*, *>> =
        ConcurrentHashMap()
    private val tracked: MutableMap<String, TrackedActivity> = ConcurrentHashMap()
    private val startOrUpdateMutex: Mutex = Mutex()
    private val persistMutex: Mutex = Mutex()

    @Volatile
    private var restoreSignal: CompletableDeferred<Unit> = CompletableDeferred()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var store: ActivityStore? = null

    private val publisher = ActivityPublisher {
        val entries = tracked.values.toList()
        ActivitySnapshot(
            activities = entries.map { it.handle },
            keys = entries.filter { it.isRunning }.mapNotNull { it.handle.key }.toSet(),
        )
    }
    actual override val activities: StateFlow<List<LiveActivity<*, *>>> = publisher.activities
    actual override val activeKeys: StateFlow<Set<String>> = publisher.activeKeys

    /** Always `null` on Android. */
    actual override val pushToStartToken: StateFlow<String?> =
        MutableStateFlow<String?>(null).asStateFlow()

    private val _areActivitiesEnabled: MutableStateFlow<Boolean> = MutableStateFlow(false)
    actual override val areActivitiesEnabled: StateFlow<Boolean> =
        _areActivitiesEnabled.asStateFlow()

    /**
     * Initializes the manager with an application [Context].
     *
     * Call this once from `Application.onCreate()`. Android-only — there is no iOS equivalent.
     */
    public fun init(context: Context) {
        if (appContext != null) {
            refreshAuthorization()
            return
        }
        val app = context.applicationContext
        appContext = app
        store = ActivityStore(app)
        refreshAuthorization()
        scope.launch { restore(app) }
    }

    /**
     * Registers the [renderer] used to draw notifications for content states of type [stateType].
     *
     * Call this before [start]ing an activity whose state is of that type.
     */
    public fun <S : LiveActivityContentState> registerRenderer(
        stateType: KClass<S>,
        renderer: LiveActivityRenderer<S>,
    ) {
        renderers[stateType] = renderer
    }

    /** Reified convenience for [registerRenderer]. */
    public inline fun <reified S : LiveActivityContentState> registerRenderer(
        renderer: LiveActivityRenderer<S>,
    ) {
        registerRenderer(S::class, renderer)
    }

    /**
     * Registers the attributed [renderer] used to draw notifications for content states of type
     * [stateType]. Takes precedence over any plain [LiveActivityRenderer] registered for the same
     * type.
     *
     * Use this overload when the rendered content depends on attribute fields that aren't part
     * of the per-update state (e.g. vendor name captured at start time).
     */
    public fun <A : LiveActivityAttributes, S : LiveActivityContentState> registerAttributedRenderer(
        stateType: KClass<S>,
        renderer: AttributedLiveActivityRenderer<A, S>,
    ) {
        attributedRenderers[stateType] = renderer
    }


    /**
     * Starts or stops the bundled [LiveActivityForegroundService], which keeps the process alive
     * for long-running activities. Must be called while the app is in the foreground.
     */
    public fun setForegroundServiceEnabled(enabled: Boolean) {
        val context = appContext ?: return
        if (enabled) {
            LiveActivityForegroundService.start(context)
        } else {
            LiveActivityForegroundService.stop(context)
        }
    }

    actual override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> start(
        attributes: A,
        initialState: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> = startInternal(key = null, attributes, initialState, config)

    @Suppress("UNCHECKED_CAST")
    actual override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startOrUpdate(
        key: String,
        attributes: A,
        state: S,
        config: LiveActivityConfig?,
    ): Result<LiveActivity<A, S>> = startOrUpdateMutex.withLock {
        val context = appContext ?: return@withLock Result.failure(notInitialized())
        restoreSignal.await()
        val entry = tracked.values.firstOrNull { it.handle.key == key && it.isRunning }
            ?: return@withLock startInternal(key, attributes, state, config ?: LiveActivityConfig())

        refreshAuthorization()
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return@withLock Result.failure(LiveActivityException.NotAuthorized())
        }
        if (entry.handle.attributes::class != attributes::class) {
            return@withLock Result.failure(keyTypeMismatch(key))
        }
        if (config != null) entry.config = config
        catching { AndroidNotifications.ensureChannel(context, entry.config) }
            .mapCatching { update(entry.handle.id, state).getOrThrow() }
            .map { entry.handle as LiveActivity<A, S> }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startInternal(
        key: String?,
        attributes: A,
        initialState: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> {
        val context = appContext ?: return Result.failure(notInitialized())
        // Restoring decides which notification ids are taken, so it has to finish first.
        restoreSignal.await()
        refreshAuthorization()
        if (!NotificationManagerCompat.from(context).areNotificationsEnabled()) {
            return Result.failure(LiveActivityException.NotAuthorized())
        }

        val id = "la_" + UUID.randomUUID()
        val stateFlow = MutableStateFlow(initialState)
        val statusFlow = MutableStateFlow(LiveActivityStatus.Active)
        val handle = LiveActivity(
            id = id,
            key = key,
            attributes = attributes,
            state = stateFlow.asStateFlow(),
            pushToken = MutableStateFlow<String?>(null).asStateFlow(),
            status = statusFlow.asStateFlow(),
            controller = this,
        )
        val entry = TrackedActivity(
            handle = handle,
            notificationId = notificationIds.getAndIncrement(),
            state = stateFlow as MutableStateFlow<LiveActivityContentState>,
            status = statusFlow,
            config = config,
        )

        return catchingUncancelled {
            AndroidNotifications.ensureChannel(context, config)
            postNotification(context, entry)
            tracked[id] = entry
            watchStaleness(entry)
            publisher.publish()
            persistSnapshot()
            handle
        }
    }

    actual override suspend fun <S : LiveActivityContentState> update(
        activityId: String,
        newState: S,
    ): Result<Unit> {
        val context = appContext ?: return Result.failure(notInitialized())
        restoreSignal.await()
        val entry = tracked[activityId]?.takeIf { it.isRunning }
            ?: return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        return catchingUncancelled { applyState(context, entry, newState) }
    }

    actual override suspend fun end(
        activityId: String,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit> {
        val context = appContext ?: return Result.failure(notInitialized())
        restoreSignal.await()
        val entry = tracked[activityId]
            ?: return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        return catchingUncancelled { applyDismissal(context, entry, dismissalPolicy) }
    }

    actual override suspend fun <S : LiveActivityContentState> end(
        activityId: String,
        finalState: S,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit> {
        val context = appContext ?: return Result.failure(notInitialized())
        restoreSignal.await()
        val entry = tracked[activityId]
            ?: return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        return catchingUncancelled {
            entry.state.value = finalState
            applyDismissal(context, entry, dismissalPolicy)
        }
    }

    @Suppress("UNCHECKED_CAST")
    actual override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> find(
        key: String,
        attributesType: KClass<A>,
        stateType: KClass<S>,
    ): LiveActivity<A, S>? {
        if (appContext == null) return null
        restoreSignal.await()
        return tracked.values.firstOrNull { it.handle.key == key && it.isRunning }
            ?.takeIf { attributesType.isInstance(it.handle.attributes) }
            ?.takeIf { stateType.isInstance(it.state.value) }
            ?.let { it.handle as LiveActivity<A, S> }
    }

    actual override suspend fun endAll(dismissalPolicy: DismissalPolicy): Result<Unit> {
        val context = appContext ?: return Result.failure(notInitialized())
        restoreSignal.await()
        return catchingUncancelled {
            tracked.values.toList().forEach { applyDismissal(context, it, dismissalPolicy) }
        }
    }

    /** Applies a server-pushed content-state update. Invoked by [LiveActivityPushHandler]. */
    internal suspend fun applyRemoteUpdate(activityId: String, stateJson: String): Result<Unit> {
        val context = appContext ?: return Result.failure(notInitialized())
        restoreSignal.await()
        val entry = tracked[activityId]?.takeIf { it.isRunning }
            ?: return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        val newState = catching {
            ActivityCodec.decodeNextState(entry.state.value, stateJson)
        }.getOrElse {
            return Result.failure(
                LiveActivityException.SerializationFailed("Failed to decode remote update.", it),
            )
        }
        return catchingUncancelled { applyState(context, entry, newState) }
    }

    private suspend fun applyState(
        context: Context,
        entry: TrackedActivity,
        newState: LiveActivityContentState,
    ) {
        entry.state.value = newState
        entry.status.advanceTo(LiveActivityStatus.Active)
        postNotification(context, entry)
        watchStaleness(entry)
        publisher.publish()
        persistSnapshot()
    }

    /** Marks [entry] stale if nothing updates it within its `staleAfter`. */
    private fun watchStaleness(entry: TrackedActivity) {
        val now = Clock.System.now().toEpochMilliseconds()
        entry.staleAtMillis = entry.config.staleAfter
            ?.let { saturatingAdd(now, it) }
            ?.takeIf { it != NEVER }
        scheduleStaleness(entry)
    }

    private fun scheduleStaleness(entry: TrackedActivity) {
        val staleAt = entry.staleAtMillis ?: return
        scope.launch {
            delay(staleAt - Clock.System.now().toEpochMilliseconds())
            // A later update replaces this deadline, and an ended activity must stay ended.
            if (entry.staleAtMillis == staleAt) {
                entry.status.compareAndSet(LiveActivityStatus.Active, LiveActivityStatus.Stale)
            }
        }
    }

    private fun postNotification(
        context: Context,
        entry: TrackedActivity,
        timeoutAfterMillis: Long? = entry.config.androidConfig.timeoutAfter
            ?.takeIf { it.isPositive() && it.isFinite() }?.inWholeMilliseconds,
    ) {
        val content = renderContent(entry.handle.attributes, entry.state.value)
        val built = AndroidNotifications.build(
            context = context,
            config = entry.config,
            content = content,
            activityId = entry.handle.id,
            notificationId = entry.notificationId,
            timeoutAfterMillis = timeoutAfterMillis,
        ) ?: return
        NotificationManagerCompat.from(context).notify(entry.notificationId, built.notification)
        logPostResult(entry.handle.id, built.promotionRequested)
    }

    /**
     * Called by [LiveActivityDismissReceiver] when the user swipes the notification away.
     *
     * Flips the activity to [LiveActivityStatus.Dismissed], emits on [activities], and removes
     * it from the tracking map. Deliberately does not re-post — that decision is the consumer's.
     * [onDone] runs once the change is saved.
     */
    internal fun handleSystemDismissal(activityId: String, onDone: () -> Unit = {}) {
        if (appContext == null) {
            onDone()
            return
        }
        scope.launch {
            try {
                // The swipe may be what started this process, so the activity can still be loading.
                restoreSignal.await()
                tracked[activityId]?.let { forget(it) }
            } finally {
                onDone()
            }
        }
    }

    private suspend fun applyDismissal(
        context: Context,
        entry: TrackedActivity,
        policy: DismissalPolicy,
    ) {
        val now = Clock.System.now().toEpochMilliseconds()
        val dismissAt = when (policy) {
            DismissalPolicy.Immediate -> now
            is DismissalPolicy.After -> saturatingAdd(now, policy.duration)
            is DismissalPolicy.At -> policy.instant.toEpochMilliseconds()
        }
        if (dismissAt <= now) {
            dismiss(context, entry)
            return
        }
        entry.status.advanceTo(LiveActivityStatus.Ended)
        entry.dismissAtMillis = dismissAt
        postNotification(context, entry, timeoutAfterMillis = (dismissAt - now).takeIf { dismissAt != NEVER })
        publisher.publish()
        persistSnapshot()
        scheduleDismissal(context, entry, dismissAt)
    }

    /** `now + duration`, or [NEVER] if that is infinite or does not fit. */
    private fun saturatingAdd(now: Long, duration: Duration): Long {
        val millis = duration.inWholeMilliseconds
        return if (duration.isInfinite() && duration.isPositive() || millis > NEVER - now) NEVER else now + millis
    }

    private fun scheduleDismissal(context: Context, entry: TrackedActivity, dismissAt: Long) {
        if (dismissAt == NEVER) return
        scope.launch {
            delay(dismissAt - Clock.System.now().toEpochMilliseconds())
            // A later end() call may have replaced this deadline.
            if (entry.dismissAtMillis == dismissAt) dismiss(context, entry)
        }
    }

    private suspend fun dismiss(context: Context, entry: TrackedActivity) {
        NotificationManagerCompat.from(context).cancel(entry.notificationId)
        forget(entry)
    }

    private suspend fun forget(entry: TrackedActivity) {
        tracked.remove(entry.handle.id)
        entry.status.advanceTo(LiveActivityStatus.Dismissed)
        publisher.publish()
        persistSnapshot()
    }

    @Suppress("UNCHECKED_CAST")
    private fun renderContent(
        attributes: LiveActivityAttributes,
        state: LiveActivityContentState,
    ): LiveActivityNotificationContent {
        val attributed = attributedRenderers.forState(state)
            as? AttributedLiveActivityRenderer<LiveActivityAttributes, LiveActivityContentState>
        if (attributed != null) return attributed.render(attributes, state)
        val plain = renderers.forState(state)
            as? LiveActivityRenderer<LiveActivityContentState>
            ?: FALLBACK_RENDERER
        return plain.render(state)
    }

    /** The renderer for exactly this state's class, or for a type it extends. */
    private fun <R> Map<KClass<*>, R>.forState(state: LiveActivityContentState): R? =
        this[state::class] ?: entries.firstOrNull { it.key.isInstance(state) }?.value

    private fun refreshAuthorization() {
        val context = appContext ?: return
        _areActivitiesEnabled.value =
            NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    /** Saves the current activities. The lock keeps an older snapshot from landing last. */
    private suspend fun persistSnapshot() {
        val activeStore = store ?: return
        persistMutex.withLock {
            // One activity with a non-serializable type must not stop the others being saved.
            val records = tracked.values.mapNotNull { catching { it.toPersisted() }.getOrNull() }
            catching { activeStore.save(records) }
        }
    }

    private suspend fun restore(context: Context) {
        try {
            val records = store?.load().orEmpty()
            val onScreen = notificationIdsOnScreen(context)
            val now = Clock.System.now().toEpochMilliseconds()
            for (record in records) {
                notificationIds.updateAndGet { maxOf(it, record.notificationId + 1) }
                // A reboot or force-stop clears notifications without telling the app.
                if (onScreen != null && record.notificationId !in onScreen) continue
                val dismissAt = record.dismissAtMillis
                val finished = record.status == LiveActivityStatus.Ended.name &&
                    (dismissAt == null || dismissAt <= now)
                if (finished) {
                    NotificationManagerCompat.from(context).cancel(record.notificationId)
                    continue
                }
                val entry = catching { rebuild(record) }.getOrNull() ?: continue
                tracked[record.id] = entry
                scheduleStaleness(entry)
                if (dismissAt != null) scheduleDismissal(context, entry, dismissAt)
            }
            publisher.publish()
            if (tracked.size != records.size) persistSnapshot()
        } catch (_: Throwable) {
            // Best-effort restore: a corrupt cache must not break the manager.
        } finally {
            restoreSignal.complete(Unit)
        }
    }

    /** Ids of this app's visible notifications, or `null` if the system would not say. */
    private fun notificationIdsOnScreen(context: Context): Set<Int>? = runCatching {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.activeNotifications.map { it.id }.toSet()
    }.getOrNull()

    /** Forgets everything held in memory, as if the process had been killed. */
    @VisibleForTesting
    internal fun simulateProcessDeath() {
        tracked.clear()
        notificationIds.set(STARTING_NOTIFICATION_ID)
        restoreSignal = CompletableDeferred()
        appContext = null
        store = null
        publisher.publish()
    }

    private fun rebuild(record: PersistedActivity): TrackedActivity {
        val attributes = ActivityCodec.decodeAttributes(record.attributesClass, record.attributesJson)
        val state = ActivityCodec.decodeState(record.stateClass, record.stateJson)
        val stateFlow = MutableStateFlow(state)
        val statusFlow = MutableStateFlow(LiveActivityStatus.valueOf(record.status))
        val pushTokenFlow = MutableStateFlow<String?>(null)
        val handle = LiveActivity(
            id = record.id,
            key = record.key,
            attributes = attributes,
            state = stateFlow.asStateFlow(),
            pushToken = pushTokenFlow.asStateFlow(),
            status = statusFlow.asStateFlow(),
            controller = this,
        )
        val config = LiveActivityConfig(
            pushType = if (record.pushType == PUSH_TYPE_TOKEN) PushType.Token else PushType.None,
            staleAfter = record.staleAfterMillis?.milliseconds,
            androidChannelId = record.channelId,
            androidSmallIconResName = record.smallIconResName,
            androidConfig = LiveActivityAndroidConfig(
                channelId = record.channelId,
                channelName = record.channelName ?: LiveActivityAndroidConfig().channelName,
                channelDescription = record.channelDescription,
                statusChip = record.statusChip(),
                timeoutAfter = record.timeoutAfterMillis?.milliseconds,
                showAsGeminiAutomationOnSamsung = record.showAsGeminiAutomationOnSamsung,
            ),
        )
        return TrackedActivity(handle, record.notificationId, stateFlow, statusFlow, config)
            .apply {
                dismissAtMillis = record.dismissAtMillis
                staleAtMillis = record.staleAtMillis
            }
    }

    private fun TrackedActivity.toPersisted(): PersistedActivity = PersistedActivity(
        id = handle.id,
        notificationId = notificationId,
        attributesClass = handle.attributes::class.java.name,
        attributesJson = ActivityCodec.encode(handle.attributes),
        stateClass = state.value::class.java.name,
        stateJson = ActivityCodec.encode(state.value),
        status = status.value.name,
        channelId = config.androidChannelId,
        smallIconResName = config.androidSmallIconResName,
        pushType = if (config.pushType is PushType.Token) PUSH_TYPE_TOKEN else PUSH_TYPE_NONE,
        staleAfterMillis = config.staleAfter?.inWholeMilliseconds,
        key = handle.key,
        dismissAtMillis = dismissAtMillis,
        staleAtMillis = staleAtMillis,
        timeoutAfterMillis = config.androidConfig.timeoutAfter?.inWholeMilliseconds,
        showAsGeminiAutomationOnSamsung = config.androidConfig.showAsGeminiAutomationOnSamsung,
        channelName = config.androidConfig.channelName,
        channelDescription = config.androidConfig.channelDescription,
        chipText = (config.androidConfig.statusChip as? StatusChipConfig.CriticalText)?.text,
        chipChronometerBaseMillis = chronometer?.baseEpochMillis,
        chipChronometerCountDown = chronometer?.countDown ?: false,
        chipChronometerShowWhen = chronometer?.showWhen ?: true,
    )

    private val TrackedActivity.chronometer: StatusChipConfig.Chronometer?
        get() = config.androidConfig.statusChip as? StatusChipConfig.Chronometer

    private fun PersistedActivity.statusChip(): StatusChipConfig? = when {
        chipText != null -> StatusChipConfig.CriticalText(chipText)
        chipChronometerBaseMillis != null -> StatusChipConfig.Chronometer(
            baseEpochMillis = chipChronometerBaseMillis,
            countDown = chipChronometerCountDown,
            showWhen = chipChronometerShowWhen,
        )
        else -> null
    }

    /** Like [runCatching], but lets coroutine cancellation through. */
    private inline fun <T> catching(block: () -> T): Result<T> = try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (t: Throwable) {
        Result.failure(t)
    }

    /**
     * [catching] for work that changes the screen and the saved record together. It finishes even
     * if the caller is cancelled, for example because the user left the screen.
     */
    private suspend fun <T> catchingUncancelled(block: suspend () -> T): Result<T> =
        withContext(NonCancellable) { catching { block() } }

    private fun notInitialized(): Throwable = IllegalStateException(
        "LiveActivityManager.init(context) must be called from Application.onCreate().",
    )

    private class TrackedActivity(
        val handle: LiveActivity<*, *>,
        val notificationId: Int,
        val state: MutableStateFlow<LiveActivityContentState>,
        val status: MutableStateFlow<LiveActivityStatus>,
        @Volatile var config: LiveActivityConfig,
    ) {
        /** When an ended activity leaves the screen, in epoch milliseconds. */
        @Volatile
        var dismissAtMillis: Long? = null

        /** When the activity goes stale unless updated first, in epoch milliseconds. */
        @Volatile
        var staleAtMillis: Long? = null

        val isRunning: Boolean
            get() = status.value.isRunning
    }

    private val FALLBACK_RENDERER: LiveActivityRenderer<LiveActivityContentState> =
        LiveActivityRenderer { state ->
            LiveActivityNotificationContent(title = "Live Activity", text = state.toString())
        }
}

private const val STARTING_NOTIFICATION_ID: Int = 7000
/** A deadline that is never reached. */
private const val NEVER: Long = Long.MAX_VALUE
private const val PUSH_TYPE_TOKEN: String = "Token"
private const val PUSH_TYPE_NONE: String = "None"
