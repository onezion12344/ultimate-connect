import AppKit
import Foundation
import UserNotifications

/// User-facing alerts through the macOS system notification channel, so the
/// system owns them (Do Not Disturb, per-app settings, Notification Center
/// history). When the system channel is denied or unavailable there is no
/// app-level fallback: showing one would bypass the user's notification
/// preferences, which is exactly what macOS is supposed to control.
final class Notifier: NSObject, UNUserNotificationCenterDelegate {
    private static let shared = Notifier()
    private static var started = false
    /// Set once at launch for an isolated protocol run. Every entry point
    /// returns before touching UNUserNotificationCenter or the Toast fallback,
    /// so a test instance can share the app's bundle identifier without ever
    /// posting a banner, requesting authorization, or drawing UI.
    private static var isolated = false

    /// Serializes the in-flight accounting below; notification callbacks may
    /// arrive on arbitrary queues.
    private static let state = DispatchQueue(label: "ai.onezion.phoneclip.notifier")
    /// Upper bound on concurrent settings/add work so a burst of callers cannot
    /// pile up unbounded closures. Posts beyond it are dropped: a notification
    /// is advisory, and dropping is preferable to growing a backlog.
    private static let maxInFlight = 4
    private static var inFlight = 0

    /// The notification center, or nil when this process is not running from
    /// an app bundle (`UNUserNotificationCenter.current()` traps without one,
    /// e.g. a bare command-line invocation of the binary).
    private static var center: UNUserNotificationCenter? {
        guard Bundle.main.bundleIdentifier != nil else { return nil }
        return UNUserNotificationCenter.current()
    }

    /// Call once at launch. Installs the delegate so banners also appear while
    /// the app is frontmost. It deliberately does not ask for permission: the
    /// app can launch in the background, and an authorization prompt must only
    /// follow an explicit user action — see `requestAuthorization`.
    static func start(isolated: Bool = false) {
        Self.isolated = isolated
        guard !started else { return }
        started = true
        guard !isolated else { return }
        guard let center else { return }
        center.delegate = shared
    }

    /// Ask for permission from the explicit 「启用系统通知…」 menu item. While
    /// the choice is still open macOS shows its prompt; once the user has
    /// answered this never prompts again. An authorized channel gets one
    /// confirmation notification; a denied one stays denied — no app-drawn
    /// substitute and no automatic jump to System Settings. `completion` runs
    /// on the main queue with `true` when notifications are authorized.
    static func requestAuthorization(completion: ((Bool) -> Void)? = nil) {
        guard !isolated else {
            DispatchQueue.main.async { completion?(false) }
            return
        }
        guard let center else {
            DispatchQueue.main.async { completion?(false) }
            return
        }
        center.getNotificationSettings { settings in
            switch settings.authorizationStatus {
            case .notDetermined:
                center.requestAuthorization(options: [.alert, .sound]) { granted, _ in
                    if granted {
                        show("OneZion Connect", "系统通知已启用", category: "settings")
                    }
                    DispatchQueue.main.async { completion?(granted) }
                }
            case .authorized, .provisional, .ephemeral:
                show("OneZion Connect", "系统通知已启用", category: "settings")
                DispatchQueue.main.async { completion?(true) }
            case .denied:
                DispatchQueue.main.async { completion?(false) }
            @unknown default:
                DispatchQueue.main.async { completion?(false) }
            }
        }
    }

    /// Post a notification grouped under `category` (stable thread identifier,
    /// e.g. "clip", "update", "device"). Nothing is shown when macOS has not
    /// authorized notifications; the decision belongs to the system.
    static func show(_ title: String, _ body: String, category: String = "device") {
        // Isolated runs must not post a banner or fall back to the in-app card.
        guard !isolated else { return }
        guard let center else {
            // Only a bare (non-bundled) binary reaches this: it has no system
            // notification identity, so the in-app card is the only channel.
            Toast.show(title, body)
            return
        }
        state.async {
            guard inFlight < maxInFlight else { return }
            inFlight += 1
            center.getNotificationSettings { settings in
                defer { state.async { inFlight -= 1 } }
                let status = settings.authorizationStatus
                guard status == .authorized || status == .provisional else { return }
                let content = UNMutableNotificationContent()
                content.title = title
                content.body = body
                content.threadIdentifier = category
                if settings.soundSetting == .enabled { content.sound = .default }
                let request = UNNotificationRequest(identifier: UUID().uuidString,
                                                    content: content, trigger: nil)
                center.add(request) { _ in
                    // Errors are ignored on purpose: the system channel is
                    // advisory and no fallback may bypass the user's settings.
                }
            }
        }
    }

    // Show banners even when PhoneClip is the active app (menu bar apps rarely
    // are, but the preferences and share windows can bring it forward). The
    // system still applies Focus and the per-app banner/sound switches; this
    // only decides which presentation styles are allowed while frontmost.
    func userNotificationCenter(_ center: UNUserNotificationCenter,
                                willPresent notification: UNNotification,
                                withCompletionHandler completionHandler:
                                    @escaping (UNNotificationPresentationOptions) -> Void) {
        guard !Self.isolated else {
            completionHandler([])
            return
        }
        center.getNotificationSettings { settings in
            let status = settings.authorizationStatus
            guard status == .authorized || status == .provisional else {
                completionHandler([])
                return
            }
            // .list keeps the item in Notification Center without bringing the
            // app forward; banner and sound follow the system's own switches.
            var options: UNNotificationPresentationOptions = [.list]
            if settings.alertSetting == .enabled { options.insert(.banner) }
            if settings.soundSetting == .enabled { options.insert(.sound) }
            completionHandler(options)
        }
    }
}
