@file:OptIn(ExperimentalTime::class)

package io.github.hazemafaneh.liveactivities

import io.github.hazemafaneh.liveactivities.internal.ActivityPublisher
import io.github.hazemafaneh.liveactivities.internal.ActivitySnapshot
import io.github.hazemafaneh.liveactivities.internal.PayloadCodec
import io.github.hazemafaneh.liveactivities.internal.RestoredActivity
import io.github.hazemafaneh.liveactivities.internal.advanceTo
import io.github.hazemafaneh.liveactivities.internal.isRunning
import io.github.hazemafaneh.liveactivities.internal.keyTypeMismatch
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.InternalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.PolymorphicKind
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.serializer
import platform.Foundation.NSLock
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.reflect.KClass
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.DurationUnit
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

    /**
     * Guards the maps below: callers and ActivityKit callbacks arrive on different threads.
     *
     * Never set a flow while holding it. A collector may run inside the assignment and call back
     * into this object, and the lock is not reentrant.
     */
    private val lock: NSLock = NSLock()
    private val startOrUpdateMutex: Mutex = Mutex()

    /** Activities from an earlier launch whose Kotlin types are not known yet. */
    private val restored: MutableMap<String, RestoredActivity> = mutableMapOf()
    private val tracked: MutableMap<String, TrackedActivity> = mutableMapOf()

    /** Ids already reported dismissed, so a report read just before that cannot bring one back. */
    private val dismissed: MutableSet<String> = mutableSetOf()
    private val pendingStarts: MutableMap<String, CompletableDeferred<Result<Unit>>> =
        mutableMapOf()
    @Volatile
    private var bridge: LiveActivityBridge? = null

    private val publisher = ActivityPublisher {
        locked {
            val started = tracked.filterKeys { it !in pendingStarts }.values
            val keys = started.filter { it.isRunning }.map { it.handle.key } +
                restored.values.filter { it.isRunning }.map { it.key }
            ActivitySnapshot(started.map { it.handle }, keys.filterNotNull().toSet())
        }
    }
    actual override val activities: StateFlow<List<LiveActivity<*, *>>> = publisher.activities
    actual override val activeKeys: StateFlow<Set<String>> = publisher.activeKeys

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
        config: LiveActivityConfig?,
    ): Result<LiveActivity<A, S>> = startOrUpdateMutex.withLock {
        val activeBridge = bridge ?: return@withLock Result.failure(notRegistered())
        syncWithSystem(activeBridge)

        // Checked first, so a state that cannot be shown never reaches the handle.
        encodeState(state).onFailure { return@withLock Result.failure(it) }

        val entry = locked { tracked.values.firstOrNull { it.handle.key == key && it.isRunning } }
            ?: locked { restored.values.firstOrNull { it.key == key && it.isRunning } }?.let {
                if (it.attributesTypeName != typeNameOf(attributes::class)) {
                    return@withLock Result.failure(keyTypeMismatch(key))
                }
                // An app update may have changed the attributes; use the caller's copy then.
                val original = decode(PayloadCodec.serializerOf(attributes), it.attributesJson)
                    as? LiveActivityAttributes ?: attributes
                adopt(it, original, state, PayloadCodec.serializerOf(state))
            }
            ?: return@withLock startInternal(key, attributes, state, config ?: LiveActivityConfig())

        if (entry.handle.attributes::class != attributes::class) {
            return@withLock Result.failure(keyTypeMismatch(key))
        }
        if (config != null) entry.config = config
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
                val stateSerializer = stateType.serializer() as KSerializer<Any>
                val state = decode(stateSerializer, it.contentStateJson)
                adopt(
                    record = it,
                    attributes = attributes as? LiveActivityAttributes ?: return@withLock null,
                    state = state as? LiveActivityContentState ?: return@withLock null,
                    stateSerializer = stateSerializer,
                )
            }
            ?: return@withLock null

        if (!attributesType.isInstance(entry.handle.attributes)) return@withLock null
        if (!stateType.isInstance(entry.state.value)) return@withLock null
        // Now that the declared type is known, a push can switch between sealed subclasses.
        entry.stateSerializer = stateType.serializer() as KSerializer<Any>
        entry.handle as LiveActivity<A, S>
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
            entry.sentPayloads += stateJson
        }
        activeBridge.start(
            activityId = id,
            key = key,
            attributesTypeName = typeNameOf(attributes::class),
            attributesJson = attributesJson,
            contentStateJson = stateJson,
            staleAfterSeconds = staleSeconds(config.staleAfter),
            requestPushToken = config.pushType is PushType.Token,
        )

        // The activity may already be on screen, so finish recording it even if the caller is
        // cancelled. The answer normally arrives before the bridge call returns.
        val outcome = withContext(NonCancellable) {
            withTimeoutOrNull(START_TIMEOUT_MS) { pending.await() }
        } ?: Result.failure(IllegalStateException("Timed out starting the Live Activity."))
        locked {
            pendingStarts.remove(id)
            if (outcome.isFailure) tracked.remove(id)
        }
        publisher.publish()
        return outcome.map { handle }
    }

    actual override suspend fun <S : LiveActivityContentState> update(
        activityId: String,
        newState: S,
    ): Result<Unit> {
        val activeBridge = bridge ?: return Result.failure(notRegistered())
        val (entry, record) = locked { tracked[activityId] to restored[activityId] }
        if ((entry?.isRunning ?: record?.isRunning) != true) {
            return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        }
        val stateJson = encodeState(newState).getOrElse { return Result.failure(it) }
        if (entry != null) {
            locked {
                entry.recordSent(stateJson)
                entry.useSerializerOf(newState)
            }
            entry.state.value = newState
            entry.status.advanceTo(LiveActivityStatus.Active)
        }
        activeBridge.update(
            activityId = activityId,
            contentStateJson = stateJson,
            staleAfterSeconds = entry?.let { staleSeconds(it.config.staleAfter) }
                ?: record?.staleAfterSeconds ?: 0.0,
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
        val (entry, record) = locked {
            val record = restored[activityId]
            if (record != null) restored[activityId] = record.copy(status = LiveActivityStatus.Ended.name)
            val entry = tracked[activityId]
            if (stateJson != null) entry?.recordSent(stateJson)
            entry to record
        }
        if (entry == null && record == null) {
            return Result.failure(LiveActivityException.ActivityNotFound(activityId))
        }
        if (finalState != null) entry?.state?.value = finalState
        entry?.status?.advanceTo(LiveActivityStatus.Ended)
        publisher.publish()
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
        val entry = locked {
            restored[activityId]?.let { restored[activityId] = it.copy(pushToken = token) }
            tracked[activityId]
        }
        entry?.pushToken?.value = token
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
        val entry = locked {
            // An activity this process has ended stays ended, whatever an older report says.
            restored[activityId]?.takeIf { it.status != LiveActivityStatus.Ended.name }
                ?.let { restored[activityId] = it.copy(status = status) }
            if (parsed == LiveActivityStatus.Dismissed) {
                dismissed += activityId
                restored.remove(activityId)
                tracked.remove(activityId)
            } else {
                tracked[activityId]
            }
        }
        entry?.status?.advanceTo(parsed)
        publisher.publish()
    }

    /** Reports the activity's current content state, including one delivered by a push. */
    public fun notifyStateChanged(activityId: String, contentStateJson: String) {
        val entry = locked {
            restored[activityId]?.let {
                restored[activityId] = it.copy(contentStateJson = contentStateJson)
            }
            // ActivityKit also reports our own updates, late. Those are already in `state`.
            tracked[activityId]?.takeUnless { it.isEcho(contentStateJson) }
        } ?: return
        decode(entry.serializerFor(contentStateJson) ?: return, contentStateJson)
            ?.let { it as? LiveActivityContentState }
            ?.let { entry.state.value = it }
    }

    /** Reports a change in whether the user permits Live Activities. */
    public fun notifyActivitiesEnabledChanged(enabled: Boolean) {
        _areActivitiesEnabled.value = enabled
    }

    // --- Internals -------------------------------------------------------------------------

    /** Seconds until dismissal. ActivityKit removes an ended activity after four hours anyway. */
    private fun dismissalSeconds(policy: DismissalPolicy): Double = when (policy) {
        DismissalPolicy.Immediate -> Duration.ZERO
        is DismissalPolicy.After -> policy.duration
        is DismissalPolicy.At -> policy.instant - Clock.System.now()
    }.coerceIn(Duration.ZERO, 4.hours).toDouble(DurationUnit.SECONDS)

    /** What the bridge expects: `0.0` when the activity never goes stale. */
    private fun staleSeconds(staleAfter: Duration?): Double =
        staleAfter?.takeIf { it.isFinite() }?.toDouble(DurationUnit.SECONDS) ?: 0.0

    private fun mapError(kind: String?): Throwable = when (kind) {
        "unauthorized" -> LiveActivityException.NotAuthorized()
        "budget" -> LiveActivityException.BudgetExceeded()
        "unsupported" -> LiveActivityException.NotSupportedOnPlatform()
        "payloadTooLarge" -> LiveActivityException.PayloadTooLarge(MAX_PAYLOAD_BYTES, MAX_PAYLOAD_BYTES)
        else -> IllegalStateException("ActivityKit could not start the activity: ${kind ?: "unknown"}")
    }

    private fun encodeState(state: LiveActivityContentState): Result<String> {
        val json = runCatching { PayloadCodec.encodeState(state) }.getOrElse {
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

    /** Learns about activities the system holds that this process did not start. */
    private fun syncWithSystem(bridge: LiveActivityBridge) {
        val reported = runCatching {
            PayloadCodec.json.decodeFromString(RESTORED_SERIALIZER, bridge.restoreActivities())
        }.getOrNull() ?: return
        locked {
            val known = restored.toMap()
            restored.clear()
            reported.filter { it.activityId !in tracked && it.activityId !in dismissed }.forEach {
                // A token already delivered must not be lost if this report was read before it.
                val token = it.pushToken ?: known[it.activityId]?.pushToken
                // Ending is asynchronous, so ActivityKit may still call it active.
                val isEnding = known[it.activityId]?.status == LiveActivityStatus.Ended.name
                restored[it.activityId] = it.copy(
                    pushToken = token,
                    status = if (isEnding) LiveActivityStatus.Ended.name else it.status,
                )
            }
        }
        publisher.publish()
    }

    /**
     * Turns a [record] from an earlier launch into a typed, tracked activity. Returns `null` if it
     * was ended or dismissed since the record was read.
     */
    private fun adopt(
        record: RestoredActivity,
        attributes: LiveActivityAttributes,
        state: LiveActivityContentState,
        stateSerializer: KSerializer<Any>,
    ): TrackedActivity? {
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
            config = LiveActivityConfig(
                staleAfter = record.staleAfterSeconds?.takeIf { it > 0 }?.seconds,
            ),
            stateSerializer = stateSerializer,
        )
        val latest = locked {
            val current = restored[record.activityId]?.takeIf { it.isRunning } ?: return null
            restored.remove(record.activityId)
            tracked[record.activityId] = entry
            current
        }
        // One may have arrived since the record was read. If another arrives now, keep that.
        pushTokenFlow.compareAndSet(record.pushToken, latest.pushToken)
        publisher.publish()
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
            dismissed.clear()
        }
        bridge = null
        publisher.publish()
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
        @Volatile var stateSerializer: KSerializer<Any>,
    ) {
        val isRunning: Boolean
            get() = status.value.isRunning

        /** States sent to ActivityKit that it has not reported back yet, oldest first. */
        val sentPayloads: MutableList<String> = mutableListOf()

        fun recordSent(payload: String) {
            sentPayloads += payload
            if (sentPayloads.size > MAX_SENT_PAYLOADS) sentPayloads.removeAt(0)
        }

        /** Whether [payload] is one of ours coming back, rather than one from a push. */
        fun isEcho(payload: String): Boolean {
            val index = sentPayloads.indexOf(payload)
            // ActivityKit may skip states, so everything older has been overtaken too. After a
            // push, its reports are the truth again.
            if (index < 0) sentPayloads.clear() else repeat(index + 1) { sentPayloads.removeAt(0) }
            return index >= 0
        }

        /** Follows the state to another subclass, unless the sealed type itself is known. */
        @OptIn(ExperimentalSerializationApi::class)
        fun useSerializerOf(state: LiveActivityContentState) {
            if (stateSerializer.descriptor.kind !is PolymorphicKind) {
                stateSerializer = PayloadCodec.serializerOf(state)
            }
        }

        /** The serializer for [payload], or `null` if it names a sealed subclass not known yet. */
        @OptIn(ExperimentalSerializationApi::class)
        fun serializerFor(payload: String): KSerializer<Any>? {
            val descriptor = stateSerializer.descriptor
            if (descriptor.kind is PolymorphicKind) return stateSerializer
            val type = PayloadCodec.typeOf(payload)
            val isSameType = type == null || type == descriptor.serialName ||
                PayloadCodec.TYPE_FIELD in descriptor.elementNames
            return if (isSameType) stateSerializer else null
        }
    }
}

private const val MAX_PAYLOAD_BYTES: Int = 4096
private const val MAX_SENT_PAYLOADS: Int = 50
private const val START_TIMEOUT_MS: Long = 10_000
private val RESTORED_SERIALIZER = ListSerializer(RestoredActivity.serializer())
