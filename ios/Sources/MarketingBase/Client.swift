import Foundation

/// The SDK's behaviour, with storage, the network, the clock and randomness passed in
/// (SPEC.md). All state is touched only on `queue`, a private serial queue.
final class Client: @unchecked Sendable {
    struct AppInfo: Equatable {
        var platform = "ios"
        var id: String
        var version: String?
        var build: String?
        var osVersion: String?
        var model: String?
    }

    struct Env {
        var storage: KeyValueStore
        /// Calls back with the HTTP status, or nil when there was no network.
        var post: (_ url: URL, _ body: Data, _ headers: [String: String], _ done: @escaping (Int?) -> Void) -> Void
        var now: () -> Date
        var randomHex: (_ bytes: Int) -> String
        var log: (String) -> Void
        var userAgent: String?
    }

    struct Event: Codable, Equatable {
        var name: String
        var ts: Int64
        var url: String
        var referrer: String?
        var dedupe_id: String
        var value: Double?
        var currency: String?
        var params: [String: JSONValue]
        var install: String
    }

    private struct Session: Codable { var id: String; var created: Date }
    private struct StoredClick: Codable {
        var fields: [String: String]
        var landingURL: String
        var ts: Date
    }

    static let sessionLength: TimeInterval = 24 * 3600
    static let queueCap = 1000
    static let reopenAfter: TimeInterval = 30
    static let maxBackoff: TimeInterval = 300
    static let sdkVersion = "0.2.0"

    private enum Keys {
        static let install = "mb_install_v1"
        static let session = "mb_session_v1"
        static let click = "mb_click_v1"
        static let queue = "mb_queue_v1"
        static let disabled = "mb_disabled_v1"
        static let signedIn = "mb_signed_in_v1"
    }

    /// The param the website's loader uses for lk('visitor', {signed_in}); the server reads it.
    static let signedInParam = "lc_signed_in"

    let queue = DispatchQueue(label: "app.marketingbase.sdk")
    private var env: Env
    private var app: AppInfo?
    private var pixelKey = ""
    private var endpoint = URL(string: "https://pixel.marketingbase.app/c/")!
    private var maxBatch = 20
    private var trackAppOpens = true
    private var debug = false
    private var started = false
    private var disabled = false
    /// true / false once the app has said; nil while it has not (SPEC.md, setSignedIn).
    private var signedIn: Bool?
    private var signedInSet = false
    private var installId = ""
    private var session: Session?
    private var click: StoredClick?
    private var events: [Event] = []
    private var currentPath = ""
    private var lastPath = ""
    private var sending = false
    private var backoff: TimeInterval = 0
    private var retryAt = Date.distantPast
    private var backgroundedAt: Date?
    private var pendingFirstOpen = false

    init(env: Env) { self.env = env }

    // MARK: - Public behaviour (call through `queue` from outside)

    func start(pixelKey: String, app: AppInfo, options: MarketingBase.Options) {
        guard !started else { return }
        guard UUID(uuidString: pixelKey) != nil else {
            log("start: pixelKey must be the pixel key from MarketingBase (a UUID).")
            return
        }
        started = true
        self.pixelKey = pixelKey
        self.app = app
        endpoint = options.endpoint
        maxBatch = max(1, min(100, options.maxBatchSize))
        trackAppOpens = options.trackAppOpens
        debug = options.debug

        let store = env.storage
        disabled = store.string(Keys.disabled) == "1"
        if let id = store.string(Keys.install), id.range(of: "^i_[0-9a-f]{32}$", options: .regularExpression) != nil {
            installId = id
        } else {
            installId = "i_" + env.randomHex(16)
            store.set(installId, Keys.install)
            pendingFirstOpen = true
        }
        session = decode(Session.self, store.string(Keys.session))
        click = decode(StoredClick.self, store.string(Keys.click))
        if !signedInSet {
            switch store.string(Keys.signedIn) {
            case "1": signedIn = true
            case "0": signedIn = false
            default: signedIn = nil
            }
        }
        events = decode([Event].self, store.string(Keys.queue)) ?? []
        guard !disabled else { return }
        if pendingFirstOpen {
            enqueue("first_open", params: [:])
            pendingFirstOpen = false
        }
        if trackAppOpens { enqueue("app_open", params: [:]) }
    }

    func screen(_ name: String, path: String?) {
        guard started, !disabled else { return }
        let clean = String(name.trimmingCharacters(in: .whitespacesAndNewlines).prefix(120))
        guard !clean.isEmpty else { return }
        let p = Client.normalise(path ?? "/" + clean)
        if !currentPath.isEmpty { lastPath = currentPath }
        currentPath = p
        enqueue("page_view", params: ["screen": .string(clean)])
    }

    func track(_ event: String, value: Double?, currency: String?, params: [String: JSONValue]) {
        guard started, !disabled else { return }
        let name = String(event.trimmingCharacters(in: .whitespacesAndNewlines).prefix(120))
        guard !name.isEmpty else { return }
        var e = makeEvent(name, params: params)
        if let value = value, value.isFinite { e.value = value }
        if let currency = currency, !currency.isEmpty { e.currency = String(currency.prefix(10)).uppercased() }
        push(e)
    }

    func handleDeepLink(_ url: URL) {
        guard started, !disabled, let app = app, let parsed = Attribution.parse(url) else { return }
        let landing = "app://\(app.id)\(Client.normalise(parsed.path))" + (parsed.query.isEmpty ? "" : "?" + parsed.query)
        click = StoredClick(fields: parsed.click, landingURL: landing, ts: env.now())
        env.storage.set(encode(click), Keys.click)
        var e = makeEvent("app_open", params: [:])
        e.url = landing
        push(e)
    }

    func setEnabled(_ enabled: Bool) {
        disabled = !enabled
        if disabled {
            events = []
            env.storage.set("1", Keys.disabled)
            env.storage.remove(Keys.queue)
        } else {
            env.storage.remove(Keys.disabled)
        }
    }

    func setSignedIn(_ value: Bool?) {
        signedIn = value
        signedInSet = true
        if let value = value { env.storage.set(value ? "1" : "0", Keys.signedIn) } else { env.storage.remove(Keys.signedIn) }
    }

    func didEnterBackground(completion: @escaping () -> Void = {}) {
        backgroundedAt = env.now()
        flush(completion: completion)
    }

    func willEnterForeground() {
        guard started, !disabled else { return }
        if let away = backgroundedAt, env.now().timeIntervalSince(away) >= Client.reopenAfter, trackAppOpens {
            enqueue("app_open", params: [:])
        }
        backgroundedAt = nil
    }

    /// Sends what is queued, one request at a time. `completion` runs on `queue` once the
    /// queue is empty, a send failed, or there was nothing to do.
    func flush(completion: @escaping () -> Void = {}) {
        guard started, !disabled, !sending, let app = app, !events.isEmpty, env.now() >= retryAt else {
            completion()
            return
        }
        let install = events[0].install
        var batch: [Event] = []
        for e in events {
            if e.install != install { break }
            batch.append(e)
            if batch.count >= maxBatch { break }
        }
        sending = true
        var appBody: [String: JSONValue] = ["platform": .string(app.platform), "id": .string(app.id),
                                            "sdk": .string("ios/\(Client.sdkVersion)"),
                                            "install_id": .string(install)]
        if let v = app.version { appBody["version"] = .string(v) }
        if let v = app.build { appBody["build"] = .string(v) }
        if let v = app.osVersion { appBody["os_version"] = .string(v) }
        if let v = app.model { appBody["model"] = .string(v) }
        if batch.contains(where: { $0.name == "first_open" }) { appBody["first_open"] = .bool(true) }
        let body: JSONValue = .object([
            "pixel_key": .string(pixelKey),
            "app": .object(appBody),
            "events": .array(batch.map { $0.wire }),
        ])
        var headers = ["Content-Type": "application/json"]
        if let ua = env.userAgent { headers["User-Agent"] = ua }
        let data = (try? JSONEncoder().encode(body)) ?? Data()
        let ids = Set(batch.map { $0.dedupe_id })
        env.post(endpoint, data, headers) { [weak self] status in
            guard let self = self else { return }
            self.queue.async {
                self.sending = false
                if self.debug { self.log("sent \(batch.count) event(s): HTTP \(status.map(String.init) ?? "no network")") }
                let done = status.map { (200..<300).contains($0) || $0 == 400 || $0 == 413 } ?? false
                if done {
                    if let s = status, s == 400 || s == 413 { self.log("dropped \(batch.count) event(s) the server refused (HTTP \(s))") }
                    self.backoff = 0
                    self.retryAt = .distantPast
                    self.events.removeAll { ids.contains($0.dedupe_id) }
                    self.persist()
                    self.flush(completion: completion)
                } else {
                    self.backoff = self.backoff == 0 ? 2 : min(self.backoff * 2, Client.maxBackoff)
                    self.retryAt = self.env.now().addingTimeInterval(self.backoff)
                    completion()
                }
            }
        }
    }

    // MARK: - Internals

    private func sessionId() -> String {
        let now = env.now()
        if let s = session, now.timeIntervalSince(s.created) < Client.sessionLength, now >= s.created {
            return s.id
        }
        let s = Session(id: "s_" + env.randomHex(16), created: now)
        session = s
        env.storage.set(encode(s), Keys.session)
        return s.id
    }

    private func makeEvent(_ name: String, params: [String: JSONValue]) -> Event {
        let app = self.app!
        var merged: [String: JSONValue] = [:]
        if let c = click, env.now().timeIntervalSince(c.ts) <= Attribution.lifetime {
            for (k, v) in c.fields { merged[k] = .string(v) }
            merged["landing_url"] = .string(c.landingURL)
        }
        if let signedIn = signedIn { merged[Client.signedInParam] = .string(signedIn ? "1" : "0") }
        for (k, v) in params { merged[k] = v }
        merged["session_id"] = .string(sessionId())
        var e = Event(name: name, ts: Int64(env.now().timeIntervalSince1970 * 1000),
                      url: "app://\(app.id)\(currentPath.isEmpty ? "/" : currentPath)",
                      referrer: nil, dedupe_id: Client.uuid4(env.randomHex(16)), value: nil,
                      currency: nil, params: merged, install: installId)
        if name == "page_view", !lastPath.isEmpty { e.referrer = "app://\(app.id)\(lastPath)" }
        return e
    }

    private func enqueue(_ name: String, params: [String: JSONValue]) {
        push(makeEvent(name, params: params))
    }

    private func push(_ e: Event) {
        events.append(e)
        if events.count > Client.queueCap { events.removeFirst(events.count - Client.queueCap) }
        persist()
        if debug { log("queued \(e.name) \(e.url)") }
        if events.count >= maxBatch { flush() }
    }

    private func persist() { env.storage.set(encode(events), Keys.queue) }

    private func log(_ message: String) { env.log("[MarketingBase] \(message)") }

    private func encode<T: Encodable>(_ value: T) -> String {
        (try? JSONEncoder().encode(value)).flatMap { String(data: $0, encoding: .utf8) } ?? ""
    }

    private func decode<T: Decodable>(_ type: T.Type, _ raw: String?) -> T? {
        guard let raw = raw, let data = raw.data(using: .utf8) else { return nil }
        return try? JSONDecoder().decode(type, from: data)
    }

    static func normalise(_ path: String) -> String {
        var p = path.trimmingCharacters(in: .whitespaces)
        if let cut = p.firstIndex(where: { $0 == "?" || $0 == "#" }) { p = String(p[..<cut]) }
        if !p.hasPrefix("/") { p = "/" + p }
        while p.contains("//") { p = p.replacingOccurrences(of: "//", with: "/") }
        if p.count > 1, p.hasSuffix("/") { p.removeLast() }
        return String(p.prefix(500))
    }

    static func uuid4(_ hex32: String) -> String {
        var h = Array(hex32.padding(toLength: 32, withPad: "0", startingAt: 0).prefix(32))
        h[12] = "4"
        let variant = Array("89ab")[(Int(String(h[16]), radix: 16) ?? 0) % 4]
        h[16] = variant
        let s = String(h)
        func part(_ a: Int, _ b: Int) -> Substring { s[s.index(s.startIndex, offsetBy: a)..<s.index(s.startIndex, offsetBy: b)] }
        return "\(part(0, 8))-\(part(8, 12))-\(part(12, 16))-\(part(16, 20))-\(part(20, 32))"
    }

    // For tests.
    var snapshot: (installId: String, events: [Event], disabled: Bool) { (installId, events, disabled) }
}

extension Client.Event {
    var wire: JSONValue {
        var o: [String: JSONValue] = ["name": .string(name), "ts": .number(Double(ts)), "url": .string(url),
                                      "dedupe_id": .string(dedupe_id), "params": .object(params)]
        if let r = referrer { o["referrer"] = .string(r) }
        if let v = value { o["value"] = .number(v) }
        if let c = currency { o["currency"] = .string(c) }
        return .object(o)
    }
}

/// Where the SDK keeps its state. UserDefaults in the app; a dictionary in the tests.
protocol KeyValueStore {
    func string(_ key: String) -> String?
    func set(_ value: String, _ key: String)
    func remove(_ key: String)
}

final class DefaultsStore: KeyValueStore {
    private let defaults: UserDefaults
    init(_ defaults: UserDefaults = .standard) { self.defaults = defaults }
    func string(_ key: String) -> String? { defaults.string(forKey: key) }
    func set(_ value: String, _ key: String) { defaults.set(value, forKey: key) }
    func remove(_ key: String) { defaults.removeObject(forKey: key) }
}

/// A JSON value, so params can be any JSON the caller passes.
public enum JSONValue: Codable, Equatable {
    case string(String), number(Double), bool(Bool), object([String: JSONValue]), array([JSONValue]), null

    public init(from decoder: Decoder) throws {
        let c = try decoder.singleValueContainer()
        if c.decodeNil() { self = .null }
        else if let b = try? c.decode(Bool.self) { self = .bool(b) }
        else if let n = try? c.decode(Double.self) { self = .number(n) }
        else if let s = try? c.decode(String.self) { self = .string(s) }
        else if let a = try? c.decode([JSONValue].self) { self = .array(a) }
        else { self = .object(try c.decode([String: JSONValue].self)) }
    }

    public func encode(to encoder: Encoder) throws {
        var c = encoder.singleValueContainer()
        switch self {
        case .string(let s): try c.encode(s)
        case .number(let n):
            if n.rounded() == n, abs(n) < 1e15 { try c.encode(Int64(n)) } else { try c.encode(n) }
        case .bool(let b): try c.encode(b)
        case .object(let o): try c.encode(o)
        case .array(let a): try c.encode(a)
        case .null: try c.encodeNil()
        }
    }

    /// Any value a caller passes in params: strings, numbers, booleans, arrays and dictionaries.
    public static func from(_ any: Any) -> JSONValue {
        switch any {
        case let v as JSONValue: return v
        case let v as String: return .string(v)
        case let v as Bool: return .bool(v)
        case let v as Int: return .number(Double(v))
        case let v as Double: return .number(v)
        case let v as Float: return .number(Double(v))
        case let v as [Any]: return .array(v.map(from))
        case let v as [String: Any]: return .object(v.mapValues(from))
        default: return .string(String(describing: any))
        }
    }
}
