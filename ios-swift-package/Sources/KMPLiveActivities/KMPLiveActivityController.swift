import ActivityKit
import Foundation

/// Performs all `ActivityKit` work for KMP-LiveActivities.
///
/// This type is pure Swift and has no dependency on the Kotlin framework, so it lives in the
/// shipped Swift package. A small adapter in the consuming app target conforms it to the Kotlin
/// `LiveActivityBridge` protocol and forwards the callback closures to `LiveActivityManager`.
/// See "iOS bridge adapter" in the README for that adapter.
@available(iOS 16.2, *)
public final class KMPLiveActivityController {

    /// Shared instance used by the Kotlin bridge adapter.
    public static let shared = KMPLiveActivityController()

    private init() {}

    /// Guards the stored properties at the bottom: calls and observer tasks use different threads.
    private let lock = NSLock()

    /// Invoked with `(activityId, success, errorKind)` once a `start` request resolves.
    public var onStartResult: ((String, Bool, String?) -> Void)?
    /// Invoked with `(activityId, token)` when an APNs push token arrives or is cleared.
    public var onPushToken: ((String, String?) -> Void)?
    /// Invoked with `(activityId, statusName)` on every lifecycle change.
    public var onStatusChanged: ((String, String) -> Void)?
    /// Invoked with `(activityId, contentStateJson)` when the content changes, including by push.
    public var onStateChanged: ((String, String) -> Void)?
    /// Invoked when the user turns Live Activities on or off for the app.
    public var onActivitiesEnabledChanged: ((Bool) -> Void)?

    /// Invoked with the app's push-to-start token (iOS 17.2+).
    public var onPushToStartToken: ((String) -> Void)?
    /// Invoked when the system starts an activity this process did not request, from a push.
    public var onActivitiesChanged: (() -> Void)?

    private var systemObservers: [Task<Void, Never>] = []
    private var activities: [String: Activity<KMPLiveActivityAttributes>] = [:]
    private var lastChange: [String: Task<Void, Never>] = [:]
    private var observers: [String: [Task<Void, Never>]] = [:]

    /// Whether the user currently permits Live Activities.
    public var areActivitiesEnabled: Bool {
        ActivityAuthorizationInfo().areActivitiesEnabled
    }

    public func start(
        activityId: String,
        key: String?,
        attributesTypeName: String,
        attributesJson: String,
        contentStateJson: String,
        staleAfterSeconds: Double,
        requestPushToken: Bool
    ) {
        guard areActivitiesEnabled else {
            onStartResult?(activityId, false, "unauthorized")
            return
        }
        let attributes = KMPLiveActivityAttributes(
            attributesTypeName: attributesTypeName,
            payload: attributesJson,
            activityId: activityId,
            key: key,
            staleAfterSeconds: staleAfterSeconds
        )
        let content = ActivityContent(
            state: KMPLiveActivityAttributes.ContentState(payload: contentStateJson),
            staleDate: staleAfterSeconds > 0 ? Date().addingTimeInterval(staleAfterSeconds) : nil
        )
        do {
            let activity = try Activity.request(
                attributes: attributes,
                content: content,
                pushType: requestPushToken ? .token : nil
            )
            track(activityId: activityId, activity: activity)
            onStartResult?(activityId, true, nil)
        } catch {
            onStartResult?(activityId, false, Self.errorKind(of: error))
        }
    }

    public func update(activityId: String, contentStateJson: String, staleAfterSeconds: Double) {
        guard let activity = activity(withId: activityId) else { return }
        let content = ActivityContent(
            state: KMPLiveActivityAttributes.ContentState(payload: contentStateJson),
            staleDate: staleAfterSeconds > 0 ? Date().addingTimeInterval(staleAfterSeconds) : nil
        )
        enqueue(activityId: activityId) { await activity.update(content) }
    }

    public func end(activityId: String, finalContentStateJson: String?, dismissalSeconds: Double) {
        guard let activity = activity(withId: activityId) else { return }
        let dismissalPolicy: ActivityUIDismissalPolicy = dismissalSeconds > 0
            ? .after(Date().addingTimeInterval(dismissalSeconds))
            : .immediate
        let finalContent: ActivityContent<KMPLiveActivityAttributes.ContentState>?
        if let json = finalContentStateJson {
            finalContent = ActivityContent(
                state: KMPLiveActivityAttributes.ContentState(payload: json),
                staleDate: nil
            )
        } else {
            finalContent = nil
        }
        enqueue(activityId: activityId) { [self] in
            await activity.end(finalContent, dismissalPolicy: dismissalPolicy)
            // With a delay, the activity stays visible until the system reports it dismissed.
            if dismissalSeconds <= 0 { forget(activityId: activityId) }
        }
    }

    /// Runs changes to one activity in the order they were made. Separate tasks could overtake
    /// each other and leave an older state on screen.
    private func enqueue(activityId: String, _ work: @escaping () async -> Void) {
        lock.withLock {
            let previous = lastChange[activityId]
            lastChange[activityId] = Task {
                await previous?.value
                await work()
            }
        }
    }

    /// Reconnects to every activity the system still holds, including those started before the app
    /// was relaunched, and returns them as a JSON array for the Kotlin side.
    public func restoreActivities() -> String {
        observeSystem()
        let restored = Activity<KMPLiveActivityAttributes>.activities.compactMap { activity -> RestoredActivity? in
            guard activity.activityState != .dismissed else { return nil }
            let activityId = activity.attributes.activityId ?? activity.id
            track(activityId: activityId, activity: activity)
            return RestoredActivity(
                activityId: activityId,
                key: activity.attributes.key,
                attributesTypeName: activity.attributes.attributesTypeName,
                attributesJson: activity.attributes.payload,
                contentStateJson: activity.content.state.payload,
                status: Self.statusName(of: activity.activityState),
                pushToken: activity.pushToken.map(Self.hex),
                staleAfterSeconds: activity.attributes.staleAfterSeconds
            )
        }
        guard let data = try? JSONEncoder().encode(restored) else { return "[]" }
        return String(decoding: data, as: UTF8.self)
    }

    /// Mirrors the Kotlin `RestoredActivity`.
    private struct RestoredActivity: Encodable {
        let activityId: String
        let key: String?
        let attributesTypeName: String
        let attributesJson: String
        let contentStateJson: String
        let status: String
        let pushToken: String?
        let staleAfterSeconds: Double?
    }

    private func activity(withId activityId: String) -> Activity<KMPLiveActivityAttributes>? {
        lock.withLock { activities[activityId] }
    }

    /// Stores and observes an activity. Does nothing if it is already tracked.
    private func track(activityId: String, activity: Activity<KMPLiveActivityAttributes>) {
        lock.withLock {
            guard activities[activityId] == nil else { return }
            activities[activityId] = activity
            observers[activityId] = [
                Task {
                    for await state in activity.activityStateUpdates {
                        if state == .dismissed {
                            forget(activityId: activityId)
                        } else {
                            onStatusChanged?(activityId, Self.statusName(of: state))
                        }
                    }
                },
                Task {
                    for await content in activity.contentUpdates {
                        onStateChanged?(activityId, content.state.payload)
                    }
                },
                // Emits nothing unless the activity was requested with a push token.
                Task {
                    for await token in activity.pushTokenUpdates {
                        onPushToken?(activityId, Self.hex(token))
                    }
                },
            ]
        }
    }

    /// Stops tracking a dismissed activity and reports it, once.
    private func forget(activityId: String) {
        let tasks: [Task<Void, Never>]? = lock.withLock {
            guard activities.removeValue(forKey: activityId) != nil else { return nil }
            lastChange[activityId] = nil
            return observers.removeValue(forKey: activityId) ?? []
        }
        guard let tasks else { return }
        onStatusChanged?(activityId, "Dismissed")
        tasks.forEach { $0.cancel() }
    }

    /// Observes app-wide events. Does nothing after the first call.
    private func observeSystem() {
        lock.withLock {
            guard systemObservers.isEmpty else { return }
            systemObservers.append(Task {
                for await enabled in ActivityAuthorizationInfo().activityEnablementUpdates {
                    onActivitiesEnabledChanged?(enabled)
                }
            })
            systemObservers.append(Task {
                for await activity in Activity<KMPLiveActivityAttributes>.activityUpdates {
                    let activityId = activity.attributes.activityId ?? activity.id
                    if self.activity(withId: activityId) == nil { onActivitiesChanged?() }
                }
            })
            if #available(iOS 17.2, *) {
                systemObservers.append(Task {
                    if let token = Activity<KMPLiveActivityAttributes>.pushToStartToken {
                        onPushToStartToken?(Self.hex(token))
                    }
                    for await token in Activity<KMPLiveActivityAttributes>.pushToStartTokenUpdates {
                        onPushToStartToken?(Self.hex(token))
                    }
                })
            }
        }
    }

    private static func hex(_ token: Data) -> String {
        token.map { String(format: "%02x", $0) }.joined()
    }

    private static func statusName(of state: ActivityState) -> String {
        switch state {
        case .active: return "Active"
        case .stale: return "Stale"
        case .ended: return "Ended"
        case .dismissed: return "Dismissed"
        @unknown default: return "Active"
        }
    }

    private static func errorKind(of error: Error) -> String {
        let text = String(describing: error).lowercased()
        if text.contains("denied") || text.contains("unentitled") { return "unauthorized" }
        if text.contains("maximum") || text.contains("budget") { return "budget" }
        if text.contains("toolarge") { return "payloadTooLarge" }
        if text.contains("unsupported") { return "unsupported" }
        return "unknown"
    }
}
