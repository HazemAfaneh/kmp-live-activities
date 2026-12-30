@file:OptIn(ExperimentalTime::class)

package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.internal.PayloadCodec
import io.github.hazemafaneh.liveactivities.internal.RestoredActivity
import io.github.hazemafaneh.liveactivities.internal.keyTypeMismatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.serializer
import platform.Foundation.NSLock
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * iOS implementation of [LiveActivityManager], backed by `ActivityKit` through the companion
 * `KMPLiveActivities` Swift package.
 *
 * The consuming app must call [register] once at launch, from Swift:
 * `LiveActivityManager.shared.register(bridge: LiveActivityKitBridge())`. Until it does, every
 * operation fails fast. Attributes and content states are serialized to JSON and
 * handed to the Swift bridge, which renders the UI in a SwiftUI Widget Extension.
 */
public actual object LiveActivityManager : LiveActivityController {

    /** Guards the maps below: callers and ActivityKit callbacks arrive on different threads. */
    private val lock: NSLock = NSLock()
    private val startOrUpdateMutex: Mutex = Mutex()

    /** Activities from an earlier launch whose Kotlin types are not known yet. */
    private val restored: MutableMap<String, RestoredActivity> = mutableMapOf()
    private val tracked: MutableMap<String, TrackedActivity> = mutableMapOf()
    private val pendingStarts: MutableMap<String, CompletableDeferred<Result<Unit>>> =
        mutableMapOf()
    @Volatile
    private var bridge: LiveActivityBridge? = null

    private val _activities: MutableStateFlow<List<LiveActivity<*, *>>> =
        MutableStateFlow(emptyList())
    actual override val activities: StateFlow<List<LiveActivity<*, *>>> = _activities.asStateFlow()

    private val _activeKeys: MutableStateFlow<Set<String>> = MutableStateFlow(emptySet())
    actual override val activeKeys: StateFlow<Set<String>> = _activeKeys.asStateFlow()

    private val _pushToStartToken: MutableStateFlow<String?> = MutableStateFlow(null)
    actual override val pushToStartToken: StateFlow<String?> = _pushToStartToken.asStateFlow()

    private val _areActivitiesEnabled: MutableStateFlow<Boolean> = MutableStateFlow(false)
    actual override val areActivitiesEnabled: StateFlow<Boolean> =
        _areActivitiesEnabled.asStateFlow()

    /**
     * Installs the `ActivityKit` [bridge]. Called once from the consuming app's Swift entry
     * point, as `LiveActivityManager.shared.register(bridge: LiveActivityKitBridge())`.
     */
    public fun register(bridge: LiveActivityBridge) {
        this.bridge = bridge
        _areActivitiesEnabled.value = bridge.areActivitiesEnabled()
        syncWithSystem(bridge)
    }

    actual override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> start(
        attributes: A,
        initialState: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> = startInternal(key = null, attributes, initialState, config)

    /**
     * On iOS an activity from an earlier launch joins [activities] once this is called with its
     * key, because that is when its Kotlin types become known.
     */
    @Suppress("UNCHECKED_CAST")
    actual override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startOrUpdate(
        key: String,
        attributes: A,
        state: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> = startOrUpdateMutex.withLock {
        val activeBridge = bridge ?: return@withLock Result.failure(notRegistered())
        syncWithSystem(activeBridge)

        val entry = locked { tracked.values.firstOrNull { it.handle.key == key && it.isRunning } }
            ?: locked { restored.values.firstOrNull { it.key == key && it.isRunning } }?.let {
                if (it.attributesTypeName != typeNameOf(attributes::class)) {
                    return@withLock Result.failure(keyTypeMismatch(key))
                }
                // An app update may have changed the attributes; use the caller's copy then.
                val original = decode(PayloadCodec.serializerOf(attributes), it.attributesJson)
                    as? LiveActivityAttributes ?: attributes
                adopt(it, original, state, config)
            }
            ?: return@withLock startInternal(key, attributes, state, config)

        if (entry.handle.attributes::class != attributes::class ||
            entry.state.value::class != state::class
        ) {
            return@withLock Result.failure(keyTypeMismatch(key))
        }
        entry.config = config
        update(entry.handle.id, state).map { entry.handle as LiveActivity<A, S> }
    }

    @OptIn(InternalSerializationApi::class)
    @Suppress("UNCHECKED_CAST")
    actual override suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> find(
        key: String,
        attributesType: KClass<A>,
        stateType: KClass<S>,
    ): LiveActivity<A, S>? = startOrUpdateMutex.withLock {
        val activeBridge = bridge ?: return@withLock null
        syncWithSystem(activeBridge)

        val entry = locked { tracked.values.firstOrNull { it.handle.key == key && it.isRunning } }
            ?: locked { restored.values.firstOrNull { it.key == key && it.isRunning } }?.let {
                if (it.attributesTypeName != typeNameOf(attributesType)) return@withLock null
                val attributes = decode(attributesType.serializer() as KSerializer<Any>, it.attributesJson)
                val state = decode(stateType.serializer() as KSerializer<Any>, it.contentStateJson)
                adopt(
                    record = it,
                    attributes = attributes as? LiveActivityAttributes ?: return@withLock null,
                    state = state as? LiveActivityContentState ?: return@withLock null,
                    config = LiveActivityConfig(),
                )
            }
            ?: return@withLock null

        entry.takeIf {
            it.handle.attributes::class == attributesType && it.state.value::class == stateType
        }?.let { it.handle as LiveActivity<A, S> }
    }

    @Suppress("UNCHECKED_CAST")
    private suspend fun <A : LiveActivityAttributes, S : LiveActivityContentState> startInternal(
        key: String?,
        attributes: A,
        initialState: S,
        config: LiveActivityConfig,
    ): Result<LiveActivity<A, S>> {
        val activeBridge = bridge ?: return Result.failure(notRegistered())
        if (!activeBridge.areActivitiesEnabled()) {
            return Result.failure(LiveActivityException.NotAuthorized())
        }

        val attributesJson = runCatching { PayloadCodec.encode(attributes) }.getOrElse {
            return Result.failure(
                LiveActivityException.SerializationFailed("Failed to serialize attributes.", it),
            )
        }
        val stateJson = encodeState(initialState).getOrElse { return Result.failure(it) }

        val id = "la_" + randomId()
        val stateFlow = MutableStateFlow(initialState)
        val statusFlow = MutableStateFlow(LiveActivityStatus.Active)
        val pushTokenFlow = MutableStateFlow<String?>(null)
        val handle = LiveActivity(
            id = id,
            key = key,
            attributes = attributes,
            state = stateFlow.asStateFlow(),
            pushToken = pushTokenFlow.asStateFlow(),
            status = statusFlow.asStateFlow(),
            controller = this,
        )
        val entry = TrackedActivity(
            handle = handle,
            state = stateFlow as MutableStateFlow<LiveActivityContentState>,
            status = statusFlow,
            pushToken = pushTokenFlow,
            config = config,
            stateSerializer = PayloadCodec.serializerOf(initialState),
        )

        val pending = CompletableDeferred<Result<Unit>>()
        locked {
            pendingStarts[id] = pending
            // Tracked before the request, so a push token that arrives early is not dropped.
            tracked[id] = entry
        }
        activeBridge.start(
            activityId = id,
            key = key,
            attributesTypeName = typeNameOf(attributes::class),
            attributesJson = attributesJson,
            contentStateJson = stateJson,
            staleAfterSeconds = config.staleAfter?.inWholeSeconds?.toDouble() ?: 0.0,
            requestPushToken = config.pushType is PushType.Token,
        )

        val outcome = withTimeoutOrNull(START_TIMEOUT_MS) { pending.await() }
            ?: Result.failure(IllegalStateException("Timed out starting the Live Activity."))
        locked {
            pendingStarts.remove(id)
            if (outcome.isFailure) tracked.remove(id)
        }
        publishActivities()
        return outcome.map { handle }
    }

    actual override suspend fun <S : LiveActivityContentState> update(
        activityId: String,
        newState: S,
    ): Result<Unit> {
        val activeBridge = bridge ?: return Result.failure(notRegistered())
        val entry = locked { tracked[activityId] }
        val isRunning = entry?.isRunning ?: locked { restored[activityId] }?.isRunning
        if (isRunning != true) {
            return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        }
        val stateJson = encodeState(newState).getOrElse { return Result.failure(it) }
        if (entry != null) {
            entry.state.value = newState
            entry.status.value = LiveActivityStatus.Active
        }
        activeBridge.update(
            activityId = activityId,
            contentStateJson = stateJson,
            staleAfterSeconds = entry?.config?.staleAfter?.inWholeSeconds?.toDouble() ?: 0.0,
        )
        return Result.success(Unit)
    }

    actual override suspend fun end(
        activityId: String,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit> = endInternal(activityId, finalState = null, dismissalPolicy)

    actual override suspend fun <S : LiveActivityContentState> end(
        activityId: String,
        finalState: S,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit> = endInternal(activityId, finalState, dismissalPolicy)

    private fun endInternal(
        activityId: String,
        finalState: LiveActivityContentState?,
        dismissalPolicy: DismissalPolicy,
    ): Result<Unit> {
        val stateJson = finalState?.let { state ->
            encodeState(state).getOrElse { return Result.failure(it) }
        }
        val activeBridge = bridge ?: return Result.failure(notRegistered())
        val isKnown = locked {
            tracked[activityId]?.let {
                if (finalState != null) it.state.value = finalState
                it.status.value = LiveActivityStatus.Ended
            }
            restored[activityId]?.let {
                restored[activityId] = it.copy(status = LiveActivityStatus.Ended.name)
            }
            activityId in tracked || activityId in restored
        }
        if (!isKnown) return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        publishActivities()
        activeBridge.end(activityId, finalContentStateJson = stateJson, dismissalSeconds(dismissalPolicy))
        return Result.success(Unit)
    }

    actual override suspend fun endAll(dismissalPolicy: DismissalPolicy): Result<Unit> {
        val activeBridge = bridge ?: return Result.failure(notRegistered())
        syncWithSystem(activeBridge)
        locked { tracked.keys + restored.keys }.forEach { end(it, dismissalPolicy) }
        return Result.success(Unit)
    }

    // --- Callbacks invoked by the Swift bridge ---------------------------------------------

    /** Reports the outcome of a [start] request. Echoes the `activityId` passed to the bridge. */
    public fun notifyStartResult(activityId: String, success: Boolean, errorKind: String?) {
        val pending = locked { pendingStarts[activityId] } ?: return
        if (success) {
            pending.complete(Result.success(Unit))
        } else {
            pending.complete(Result.failure(mapError(errorKind)))
        }
    }

    /** Reports a new (or cleared) APNs push token for a running activity. */
    public fun notifyPushToken(activityId: String, token: String?) {
        locked {
            tracked[activityId]?.let { it.pushToken.value = token }
            restored[activityId]?.let { restored[activityId] = it.copy(pushToken = token) }
        }
    }

    /** Reports the app's push-to-start token (iOS 17.2+). */
    public fun notifyPushToStartToken(token: String?) {
        _pushToStartToken.value = token
    }

    /** Reports that the system started an activity this process did not request, from a push. */
    public fun notifyActivitiesChanged() {
        bridge?.let(::syncWithSystem)
    }

    /** Reports a lifecycle change for a running activity (an [LiveActivityStatus] name). */
    public fun notifyStatusChanged(activityId: String, status: String) {
        val parsed = runCatching { LiveActivityStatus.valueOf(status) }.getOrNull() ?: return
        locked {
            tracked[activityId]?.let { it.status.value = parsed }
            restored[activityId]?.let { restored[activityId] = it.copy(status = status) }
            if (parsed == LiveActivityStatus.Dismissed) {
                tracked.remove(activityId)
                restored.remove(activityId)
            }
        }
        publishActivities()
    }

    /** Reports the activity's current content state, including one delivered by a push. */
    public fun notifyStateChanged(activityId: String, contentStateJson: String) {
        val entry = locked {
            restored[activityId]?.let {
                restored[activityId] = it.copy(contentStateJson = contentStateJson)
            }
            tracked[activityId]
        } ?: return
        decode(entry.stateSerializer, contentStateJson)
            ?.let { it as? LiveActivityContentState }
            ?.let { entry.state.value = it }
    }

    /** Reports a change in whether the user permits Live Activities. */
    public fun notifyActivitiesEnabledChanged(enabled: Boolean) {
        _areActivitiesEnabled.value = enabled
    }

    // --- Internals -------------------------------------------------------------------------

    private fun dismissalSeconds(policy: DismissalPolicy): Double = when (policy) {
        DismissalPolicy.Immediate -> 0.0
        is DismissalPolicy.After -> policy.duration.inWholeSeconds.toDouble()
        is DismissalPolicy.At ->
            (policy.instant - Clock.System.now()).inWholeSeconds.toDouble().coerceAtLeast(0.0)
    }

    private fun mapError(kind: String?): Throwable = when (kind) {
        "unauthorized" -> LiveActivityException.NotAuthorized()
        "budget" -> LiveActivityException.BudgetExceeded()
        "unsupported" -> LiveActivityException.NotSupportedOnPlatform()
        "payloadTooLarge" -> LiveActivityException.PayloadTooLarge(MAX_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES)
        else -> IllegalStateException("ActivityKit could not start the activity: ${kind ?: "unknown"}")
    }

    private fun encodeState(state: LiveActivityContentState): Result<String> {
        val json = runCatching { PayloadCodec.encode(state) }.getOrElse {
            return Result.failure(
                LiveActivityException.SerializationFailed("Failed to serialize content state.", it),
            )
        }
        val size = PayloadCodec.byteSize(json)
        if (size > MAX_PAYLOAD_BYTES) {
            return Result.failure(LiveActivityException.PayloadTooLarge(size, MAX_PAYLOAD_BYTES))
        }
        return Result.success(json)
    }

    private fun publishActivities() {
        locked {
            val started = tracked.filterKeys { it !in pendingStarts }.values
            _activities.value = started.map { it.handle }
            _activeKeys.value = (
                started.filter { it.isRunning }.map { it.handle.key } +
                    restored.values.filter { it.isRunning }.map { it.key }
                ).filterNotNull().toSet()
        }
    }

    /** Learns about activities the system holds that this process did not start. */
    private fun syncWithSystem(bridge: LiveActivityBridge) {
        val reported = runCatching {
            PayloadCodec.json.decodeFromString(RESTORED_SERIALIZER, bridge.restoreActivities())
        }.getOrNull() ?: return
        locked {
            val known = restored.toMap()
            restored.clear()
            reported.filter { it.activityId !in tracked }.forEach {
                // A token already delivered must not be lost if this report was read before it.
                val token = it.pushToken ?: known[it.activityId]?.pushToken
                restored[it.activityId] = it.copy(pushToken = token)
            }
        }
        publishActivities()
    }

    /** Turns a [record] from an earlier launch into a typed, tracked activity. */
    private fun adopt(
        record: RestoredActivity,
        attributes: LiveActivityAttributes,
        state: LiveActivityContentState,
        config: LiveActivityConfig,
    ): TrackedActivity {
        val stateFlow = MutableStateFlow(state)
        val statusFlow = MutableStateFlow(LiveActivityStatus.valueOf(record.status))
        val pushTokenFlow = MutableStateFlow(record.pushToken)
        val entry = TrackedActivity(
            handle = LiveActivity(
                id = record.activityId,
                key = record.key,
                attributes = attributes,
                state = stateFlow.asStateFlow(),
                pushToken = pushTokenFlow.asStateFlow(),
                status = statusFlow.asStateFlow(),
                controller = this,
            ),
            state = stateFlow,
            status = statusFlow,
            pushToken = pushTokenFlow,
            config = config,
            stateSerializer = PayloadCodec.serializerOf(state),
        )
        locked {
            // Take the latest token: one may have arrived since the record was read.
            restored.remove(record.activityId)?.let { pushTokenFlow.value = it.pushToken }
            tracked[record.activityId] = entry
        }
        publishActivities()
        return entry
    }

    private fun decode(serializer: KSerializer<Any>, payload: String): Any? =
        runCatching { PayloadCodec.json.decodeFromString(serializer, payload) }.getOrNull()

    private fun typeNameOf(type: KClass<*>): String =
        type.qualifiedName ?: type.simpleName ?: "LiveActivityAttributes"

    private inline fun <T> locked(block: () -> T): T {
        lock.lock()
        try {
            return block()
        } finally {
            lock.unlock()
        }
    }

    private val RestoredActivity.isRunning: Boolean
        get() = status == LiveActivityStatus.Active.name || status == LiveActivityStatus.Stale.name

    /** Forgets everything held in memory, as if the app had been killed. For tests. */
    internal fun simulateProcessDeath() {
        locked {
            tracked.clear()
            restored.clear()
            pendingStarts.clear()
        }
        bridge = null
        publishActivities()
    }

    private fun randomId(): String = Random.nextLong().toULong().toString(16)

    private fun notRegistered(): Throwable = IllegalStateException(
        "The KMPLiveActivities Swift package is not registered. Call " +
            "LiveActivityManager.shared.register(bridge:) once at app launch, from Swift.",
    )

    private class TrackedActivity(
        val handle: LiveActivity<*, *>,
        val state: MutableStateFlow<LiveActivityContentState>,
        val status: MutableStateFlow<LiveActivityStatus>,
        val pushToken: MutableStateFlow<String?>,
        @Volatile var config: LiveActivityConfig,
        val stateSerializer: KSerializer<Any>,
    ) {
        val isRunning: Boolean
            get() = status.value == LiveActivityStatus.Active ||
                status.value == LiveActivityStatus.Stale
    }
}

private const val MAX_PAYLOAD_BYTES: Int = 4096
private const val START_TIMEOUT_MS: Long = 10_000
private val RESTORED_SERIALIZER = ListSerializer(RestoredActivity.serializer())
