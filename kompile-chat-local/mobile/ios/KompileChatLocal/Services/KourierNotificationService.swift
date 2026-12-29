import Foundation
import UserNotifications
#if canImport(BackgroundTasks)
import BackgroundTasks
#endif
#if canImport(UIKit)
import UIKit
#endif

struct KourierNotificationCandidate: Equatable {
    let id: String
    let peer: String
    let kind: String
    let urgent: Bool
    let title: String
    let body: String
    let sessionId: String
    let source: String
    let scheduleId: String
}

struct KourierNotificationPlanResult: Equatable {
    let notifications: [KourierNotificationCandidate]
    let updatedSeenIds: [String]
    let nowSeeded: Bool
}

struct KourierNotificationDeepLink: Equatable, Identifiable {
    let id = UUID()
    let peer: String
    let sessionId: String
    let source: String
}

/// Pure testable diffing and deduplication planner matching Android's KourierNotificationPlanner.
enum KourierNotificationPlanner {
    static let defaultMaxSeenIds = 500

    static func plan(
        snapshot: HarnessKourierSnapshot,
        alreadySeenIds: [String],
        seeded: Bool,
        maxSeenIds: Int = defaultMaxSeenIds
    ) -> KourierNotificationPlanResult {
        var seenSet = Set<String>()
        var seenOrder: [String] = []
        for id in alreadySeenIds where !id.isEmpty && !seenSet.contains(id) {
            seenSet.insert(id)
            seenOrder.append(id)
        }

        var toNotify: [KourierNotificationCandidate] = []
        for item in snapshot.inbox {
            guard !item.id.isEmpty else { continue }
            let isUnread = item.triageState.caseInsensitiveCompare("UNREAD") == .orderedSame
            let isUrgent = item.priority.caseInsensitiveCompare("URGENT") == .orderedSame
                || item.kind.caseInsensitiveCompare("BLOCKED_AGENT") == .orderedSame

            if !seenSet.contains(item.id) {
                if isUnread && (seeded || isUrgent) {
                    toNotify.append(makeCandidate(item: item, urgent: isUrgent))
                }
                seenSet.insert(item.id)
                seenOrder.append(item.id)
            }
        }

        let trimmed: [String]
        if seenOrder.count > maxSeenIds {
            trimmed = Array(seenOrder.suffix(maxSeenIds))
        } else {
            trimmed = seenOrder
        }

        return KourierNotificationPlanResult(
            notifications: toNotify,
            updatedSeenIds: trimmed,
            nowSeeded: true
        )
    }

    private static func makeCandidate(item: HarnessKourierInboxItem, urgent: Bool) -> KourierNotificationCandidate {
        let prefix: String
        switch item.kind.uppercased() {
        case "BLOCKED_AGENT": prefix = "Needs input"
        case "REMINDER_FIRED": prefix = "Reminder"
        case "SCHEDULE_RUN": prefix = "Scheduled task"
        case "PEER_MESSAGE": prefix = "Peer message"
        case "CONCLUDED_AGENT": prefix = "Agent finished"
        default: prefix = "Kourier"
        }
        let peerLabel = item.peer.isEmpty ? "local" : item.peer
        let cleanTitle = item.title.isEmpty ? "\(prefix) on \(peerLabel)" : item.title
        let titleWithPeer: String
        if !item.peer.isEmpty && !cleanTitle.localizedCaseInsensitiveContains(item.peer) {
            titleWithPeer = "[\(item.peer)] \(cleanTitle)"
        } else {
            titleWithPeer = cleanTitle
        }
        let bodySource = !item.blockedReason.isEmpty ? item.blockedReason : item.body
        let cleanBody = bodySource.isEmpty ? "\(prefix) from \(peerLabel)" : bodySource
        return KourierNotificationCandidate(
            id: item.id,
            peer: item.peer,
            kind: item.kind,
            urgent: urgent,
            title: titleWithPeer,
            body: cleanBody,
            sessionId: item.sessionId,
            source: item.source.isEmpty ? "kompile" : item.source,
            scheduleId: item.scheduleId
        )
    }
}

/// Native iOS `UNUserNotificationCenter` + `BGAppRefreshTask` service for Kourier peer alerts.
@MainActor
final class KourierNotificationService: NSObject, ObservableObject {
    static let shared = KourierNotificationService()
    static let bgRefreshIdentifier = "ai.kompile.chat.local.kourier.refresh"

    private static let keyEnabled = "kompile.kourier.notifications.enabled"
    private static let keySeeded = "kompile.kourier.notifications.seeded"
    private static let keySeenIds = "kompile.kourier.notifications.seenIds"

    @Published var notificationsEnabled: Bool {
        didSet {
            UserDefaults.standard.set(notificationsEnabled, forKey: Self.keyEnabled)
        }
    }
    @Published var authorizationStatus: UNAuthorizationStatus = .notDetermined
    @Published var pendingDeepLink: KourierNotificationDeepLink? = nil

    private var delegateInstalled = false

    override init() {
        let defaults = UserDefaults.standard
        if defaults.object(forKey: Self.keyEnabled) == nil {
            self.notificationsEnabled = true
        } else {
            self.notificationsEnabled = defaults.bool(forKey: Self.keyEnabled)
        }
        super.init()
    }

    func installDelegateIfNeeded() {
        guard !delegateInstalled else { return }
        delegateInstalled = true
        let center = UNUserNotificationCenter.current()
        center.delegate = self
        Task { await refreshAuthorizationStatus() }
    }

    func refreshAuthorizationStatus() async {
        let settings = await UNUserNotificationCenter.current().notificationSettings()
        authorizationStatus = settings.authorizationStatus
    }

    @discardableResult
    func requestAuthorization() async -> Bool {
        installDelegateIfNeeded()
        do {
            let granted = try await UNUserNotificationCenter.current()
                .requestAuthorization(options: [.alert, .badge, .sound])
            await refreshAuthorizationStatus()
            if granted {
                notificationsEnabled = true
            }
            return granted
        } catch {
            return false
        }
    }

    func processSnapshot(_ snapshot: HarnessKourierSnapshot) {
        let defaults = UserDefaults.standard
        let existingSeen = (defaults.array(forKey: Self.keySeenIds) as? [String]) ?? []
        let seeded = defaults.bool(forKey: Self.keySeeded)

        let plan = KourierNotificationPlanner.plan(
            snapshot: snapshot,
            alreadySeenIds: existingSeen,
            seeded: seeded
        )
        defaults.set(plan.updatedSeenIds, forKey: Self.keySeenIds)
        defaults.set(plan.nowSeeded, forKey: Self.keySeeded)

        updateAppBadge(unreadCount: snapshot.unreadCount)

        guard notificationsEnabled, !plan.notifications.isEmpty else { return }
        let center = UNUserNotificationCenter.current()

        for candidate in plan.notifications {
            let content = UNMutableNotificationContent()
            content.title = candidate.title
            if !candidate.peer.isEmpty {
                content.subtitle = "Peer: \(candidate.peer)"
            }
            content.body = candidate.body
            content.sound = .default
            content.threadIdentifier = candidate.peer.isEmpty ? "kourier" : "kourier-\(candidate.peer)"
            content.userInfo = [
                "route": "kourier",
                "peer": candidate.peer,
                "sessionId": candidate.sessionId,
                "source": candidate.source,
                "scheduleId": candidate.scheduleId
            ]
            if #available(iOS 15.0, *) {
                content.interruptionLevel = candidate.urgent ? .timeSensitive : .active
            }
            let requestId = "kourier-\(abs(candidate.id.hashValue))"
            let request = UNNotificationRequest(identifier: requestId, content: content, trigger: nil)
            center.add(request)
        }
    }

    func consumeDeepLink() -> KourierNotificationDeepLink? {
        let current = pendingDeepLink
        pendingDeepLink = nil
        return current
    }

    private func updateAppBadge(unreadCount: Int) {
        let count = max(0, unreadCount)
        if #available(iOS 16.0, *) {
            UNUserNotificationCenter.current().setBadgeCount(count)
        } else {
            #if canImport(UIKit)
            UIApplication.shared.applicationIconBadgeNumber = count
            #endif
        }
    }

    func registerBackgroundRefresh(handler: @escaping @Sendable () async -> Void) {
        #if canImport(BackgroundTasks)
        BGTaskScheduler.shared.register(forTaskWithIdentifier: Self.bgRefreshIdentifier, using: nil) { task in
            guard let refreshTask = task as? BGAppRefreshTask else {
                task.setTaskCompleted(success: false)
                return
            }
            Self.scheduleBackgroundRefresh()
            let work = Task {
                await handler()
                refreshTask.setTaskCompleted(success: true)
            }
            refreshTask.expirationHandler = {
                work.cancel()
            }
        }
        Self.scheduleBackgroundRefresh()
        #endif
    }

    nonisolated static func scheduleBackgroundRefresh() {
        #if canImport(BackgroundTasks)
        let req = BGAppRefreshTaskRequest(identifier: bgRefreshIdentifier)
        req.earliestBeginDate = Date(timeIntervalSinceNow: 15 * 60)
        try? BGTaskScheduler.shared.submit(req)
        #endif
    }
}

extension KourierNotificationService: UNUserNotificationCenterDelegate {
    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        willPresent notification: UNNotification
    ) async -> UNNotificationPresentationOptions {
        return [.banner, .list, .sound, .badge]
    }

    nonisolated func userNotificationCenter(
        _ center: UNUserNotificationCenter,
        didReceive response: UNNotificationResponse
    ) async {
        let info = response.notification.request.content.userInfo
        let route = (info["route"] as? String) ?? ""
        guard route == "kourier" else { return }
        let peer = (info["peer"] as? String) ?? ""
        let sessionId = (info["sessionId"] as? String) ?? ""
        let source = (info["source"] as? String) ?? "kompile"
        await MainActor.run {
            self.pendingDeepLink = KourierNotificationDeepLink(
                peer: peer,
                sessionId: sessionId,
                source: source
            )
        }
    }
}
