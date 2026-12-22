import Foundation
#if canImport(UIKit)
import UIKit
#endif

/// MarketingBase app analytics (SPEC.md).
///
///     import MarketingBase
///     MarketingBase.start(pixelKey: "<your pixel key>")
///     MarketingBase.screen("Product", path: "/products/[id]")
///     MarketingBase.track("purchase", value: 19.99, currency: "USD")
///
/// No advertising id, no App Tracking Transparency prompt. Every call returns at once; the
/// work happens on the SDK's own queue and never throws into the app.
public enum MarketingBase {
    public struct Options {
        public var endpoint: URL
        public var flushIntervalSeconds: TimeInterval
        public var maxBatchSize: Int
        public var trackAppOpens: Bool
        public var debug: Bool

        public init(endpoint: URL = URL(string: "https://pixel.marketingbase.app/c/")!,
                    flushIntervalSeconds: TimeInterval = 10,
                    maxBatchSize: Int = 20,
                    trackAppOpens: Bool = true,
                    debug: Bool = false) {
            self.endpoint = endpoint
            self.flushIntervalSeconds = flushIntervalSeconds
            self.maxBatchSize = maxBatchSize
            self.trackAppOpens = trackAppOpens
            self.debug = debug
        }
    }

    public static let sdkVersion = Client.sdkVersion

    private static let client: Client = {
        let info = appInfo()
        let env = Client.Env(
            storage: DefaultsStore(),
            post: { url, body, headers, done in
                var request = URLRequest(url: url, timeoutInterval: 30)
                request.httpMethod = "POST"
                request.httpBody = body
                for (k, v) in headers { request.setValue(v, forHTTPHeaderField: k) }
                URLSession.shared.dataTask(with: request) { _, response, error in
                    if error != nil { done(nil); return }
                    done((response as? HTTPURLResponse)?.statusCode)
                }.resume()
            },
            now: { Date() },
            randomHex: { bytes in
                var data = [UInt8](repeating: 0, count: bytes)
                if SecRandomCopyBytes(kSecRandomDefault, bytes, &data) != errSecSuccess {
                    data = (0..<bytes).map { _ in UInt8.random(in: 0...255) }
                }
                return data.map { String(format: "%02x", $0) }.joined()
            },
            log: { print($0) },
            userAgent: "MarketingBase-SDK/\(Client.sdkVersion) (ios \(info.osVersion ?? ""); \(info.id)/\(info.version ?? ""))"
        )
        return Client(env: env)
    }()

    private static var timer: DispatchSourceTimer?

    /// Once, as the app launches: in your App's init or application(_:didFinishLaunchingWithOptions:).
    public static func start(pixelKey: String, options: Options = Options()) {
        let info = appInfo()
        client.queue.async {
            client.start(pixelKey: pixelKey, app: info, options: options)
            guard timer == nil else { return }
            let t = DispatchSource.makeTimerSource(queue: client.queue)
            let every = max(1, options.flushIntervalSeconds)
            t.schedule(deadline: .now() + every, repeating: every)
            t.setEventHandler { client.flush() }
            t.resume()
            timer = t
        }
        observeLifecycle()
    }

    /// One screen view. `path` is the route pattern (`/products/[id]`), never ids or personal data.
    public static func screen(_ name: String, path: String? = nil) {
        client.queue.async { client.screen(name, path: path) }
    }

    /// A conversion or custom event, with the website's event names (`purchase`, `lead`, …).
    public static func track(_ event: String, value: Double? = nil, currency: String? = nil,
                             params: [String: Any] = [:]) {
        let converted = params.mapValues(JSONValue.from)
        client.queue.async { client.track(event, value: value, currency: currency, params: converted) }
    }

    /// Call with each URL that opens the app: `.onOpenURL { MarketingBase.handleDeepLink($0) }`.
    public static func handleDeepLink(_ url: URL) {
        client.queue.async { client.handleDeepLink(url) }
    }

    /// `true` when the person signs in, `false` when they sign out, `nil` when unknown.
    /// Remembered across launches; splits Analytics into signed-in people and everyone else.
    public static func setSignedIn(_ signedIn: Bool?) {
        client.queue.async { client.setSignedIn(signedIn) }
    }

    /// `false` stops collection and deletes queued events (consent). Remembered across launches.
    public static func setEnabled(_ enabled: Bool) {
        client.queue.async { client.setEnabled(enabled) }
    }

    /// Sends what is queued now. The SDK also does this on its own.
    public static func flush() {
        client.queue.async { client.flush() }
    }

    static func appInfo() -> Client.AppInfo {
        let bundle = Bundle.main
        var systemInfo = utsname()
        uname(&systemInfo)
        let model = withUnsafePointer(to: &systemInfo.machine) {
            $0.withMemoryRebound(to: CChar.self, capacity: 1) { String(cString: $0) }
        }
        #if canImport(UIKit) && !os(watchOS)
        let os = UIDevice.current.systemVersion
        #else
        let v = ProcessInfo.processInfo.operatingSystemVersion
        let os = "\(v.majorVersion).\(v.minorVersion).\(v.patchVersion)"
        #endif
        return Client.AppInfo(
            platform: "ios",
            id: bundle.bundleIdentifier ?? "unknown.app",
            version: bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
            build: bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String,
            osVersion: os,
            model: model.isEmpty ? nil : model
        )
    }

    private static var observing = false

    private static func observeLifecycle() {
        #if canImport(UIKit) && !os(watchOS)
        DispatchQueue.main.async {
            guard !observing else { return }
            observing = true
            let center = NotificationCenter.default
            center.addObserver(forName: UIApplication.didEnterBackgroundNotification, object: nil, queue: .main) { _ in
                // Ask for a little time so the last events leave before the app is suspended.
                var task: UIBackgroundTaskIdentifier = .invalid
                task = UIApplication.shared.beginBackgroundTask(withName: "MarketingBase flush") {
                    UIApplication.shared.endBackgroundTask(task)
                    task = .invalid
                }
                client.queue.async {
                    client.didEnterBackground {
                        DispatchQueue.main.async {
                            if task != .invalid { UIApplication.shared.endBackgroundTask(task) }
                            task = .invalid
                        }
                    }
                }
            }
            center.addObserver(forName: UIApplication.willEnterForegroundNotification, object: nil, queue: .main) { _ in
                client.queue.async { client.willEnterForeground() }
            }
        }
        #endif
    }
}

#if canImport(SwiftUI)
import SwiftUI

@available(iOS 14.0, macOS 11.0, *)
public extension View {
    /// Reports this view as a screen each time it appears.
    func marketingBaseScreen(_ name: String, path: String? = nil) -> some View {
        onAppear { MarketingBase.screen(name, path: path) }
    }
}
#endif
