import XCTest
@testable import MarketingBase

/// The iOS SDK against SPEC.md, with fake storage, network and clock.
final class ClientTests: XCTestCase {
    final class MemoryStore: KeyValueStore {
        var values: [String: String] = [:]
        func string(_ key: String) -> String? { values[key] }
        func set(_ value: String, _ key: String) { values[key] = value }
        func remove(_ key: String) { values[key] = nil }
    }

    final class Harness {
        let store: MemoryStore
        var clock = Date(timeIntervalSince1970: 1_766_000_000)
        var counter = 0
        var statuses: [Int?] = []
        var sent: [[String: Any]] = []
        var client: Client!

        init(store: MemoryStore = MemoryStore(), statuses: [Int?] = []) {
            self.store = store
            self.statuses = statuses
            let env = Client.Env(
                storage: store,
                post: { [unowned self] _, body, _, done in
                    self.sent.append(try! JSONSerialization.jsonObject(with: body) as! [String: Any])
                    let status: Int? = self.statuses.isEmpty ? 200 : self.statuses.removeFirst()
                    done(status)
                },
                now: { [unowned self] in self.clock },
                randomHex: { [unowned self] bytes in
                    self.counter += 1
                    return String(repeating: "0", count: bytes * 2 - String(self.counter, radix: 16).count)
                        + String(self.counter, radix: 16)
                },
                log: { _ in },
                userAgent: nil
            )
            client = Client(env: env)
        }

        static let app = Client.AppInfo(platform: "ios", id: "com.example.shop", version: "1.2.0", build: "7",
                                        osVersion: "18.2", model: "iPhone15,2")
        static let key = "11111111-2222-4333-8444-555555555555"

        func start(_ options: MarketingBase.Options = .init(maxBatchSize: 50)) {
            sync { client.start(pixelKey: Harness.key, app: Harness.app, options: options) }
        }

        /// Runs on the client's queue and waits, including the async send callbacks.
        func sync(_ work: () -> Void) {
            client.queue.sync(execute: work)
            drain()
        }

        func flush() {
            let done = expectationLike()
            client.queue.async { self.client.flush { done.signal() } }
            done.wait()
            drain()
        }

        func drain() {
            for _ in 0..<5 { client.queue.sync {} }
        }

        func expectationLike() -> DispatchSemaphore { DispatchSemaphore(value: 0) }

        var events: [[String: Any]] { sent.flatMap { $0["events"] as! [[String: Any]] } }
        func names() -> [String] { events.map { $0["name"] as! String } }
    }

    func testFirstStartSendsFirstOpenThenAppOpenWithALastingInstall() {
        let h = Harness()
        h.start()
        h.flush()
        XCTAssertEqual(h.names(), ["first_open", "app_open"])
        let app = h.sent[0]["app"] as! [String: Any]
        let install = app["install_id"] as! String
        XCTAssertNotNil(install.range(of: "^i_[0-9a-f]{32}$", options: .regularExpression))
        XCTAssertEqual(app["first_open"] as? Bool, true)
        XCTAssertEqual(app["sdk"] as? String, "ios/0.2.0")
        XCTAssertEqual(app["model"] as? String, "iPhone15,2")

        let again = Harness(store: h.store)
        again.start()
        again.flush()
        XCTAssertEqual(again.names(), ["app_open"])
        XCTAssertEqual((again.sent[0]["app"] as! [String: Any])["install_id"] as? String, install)
        XCTAssertNil((again.sent[0]["app"] as! [String: Any])["first_open"])
    }

    func testABadKeyStartsNothing() {
        let h = Harness()
        h.sync { h.client.start(pixelKey: "nope", app: Harness.app, options: .init()) }
        h.sync { h.client.screen("Home", path: nil) }
        h.flush()
        XCTAssertTrue(h.sent.isEmpty)
    }

    func testScreensAndEvents() {
        let h = Harness()
        h.start(.init(maxBatchSize: 50, trackAppOpens: false))
        h.sync {
            h.client.screen("Home", path: nil)
            h.client.screen("Product", path: "/products/[id]?x=1")
            h.client.track("purchase", value: 19.99, currency: "usd",
                           params: ["order_id": .string("A-1"), "session_id": .string("mine")])
        }
        h.flush()
        let events = h.events.filter { ($0["name"] as! String) != "first_open" }
        XCTAssertEqual(events.map { $0["url"] as! String }, [
            "app://com.example.shop/Home", "app://com.example.shop/products/[id]", "app://com.example.shop/products/[id]",
        ])
        XCTAssertEqual(events[1]["referrer"] as? String, "app://com.example.shop/Home")
        XCTAssertEqual(events[2]["value"] as? Double, 19.99)
        XCTAssertEqual(events[2]["currency"] as? String, "USD")
        let params = events[2]["params"] as! [String: Any]
        XCTAssertEqual(params["order_id"] as? String, "A-1")
        XCTAssertNotEqual(params["session_id"] as? String, "mine")
        XCTAssertEqual(Set(events.map { $0["dedupe_id"] as! String }).count, 3)
    }

    func testTheSessionLasts24Hours() {
        let h = Harness()
        h.start(.init(maxBatchSize: 50, trackAppOpens: false))
        h.sync { h.client.screen("A", path: nil) }
        h.clock.addTimeInterval(Client.sessionLength - 1)
        h.sync { h.client.screen("B", path: nil) }
        h.clock.addTimeInterval(2)
        h.sync { h.client.screen("C", path: nil) }
        h.flush()
        let ids = h.events.filter { ($0["name"] as! String) == "page_view" }
            .map { ($0["params"] as! [String: Any])["session_id"] as! String }
        XCTAssertEqual(ids[0], ids[1])
        XCTAssertNotEqual(ids[1], ids[2])
    }

    func testADeepLinkKeepsItsClickFor30DaysAndDropsEverythingElse() {
        let h = Harness()
        h.start(.init(maxBatchSize: 50, trackAppOpens: false))
        h.sync {
            h.client.handleDeepLink(URL(string: "https://shop.example.com/products/42?utm_source=tiktok&ttclid=E.C.P.abc&token=SECRET")!)
            h.client.screen("Product", path: "/products/[id]")
        }
        h.clock.addTimeInterval(31 * 86_400)
        h.sync { h.client.screen("Home", path: nil) }
        h.flush()
        let events = h.events.filter { ($0["name"] as! String) != "first_open" }
        XCTAssertEqual(events[0]["name"] as? String, "app_open")
        XCTAssertEqual(events[0]["url"] as? String, "app://com.example.shop/products/42?utm_source=tiktok&ttclid=E.C.P.abc")
        let body = String(data: try! JSONSerialization.data(withJSONObject: h.sent), encoding: .utf8)!
        XCTAssertFalse(body.contains("SECRET"))
        let p1 = events[1]["params"] as! [String: Any]
        XCTAssertEqual(p1["click_id"] as? String, "E.C.P.abc")
        XCTAssertEqual(p1["click_src"] as? String, "ttclid")
        XCTAssertNil((events[2]["params"] as! [String: Any])["click_id"])
    }

    func testCustomSchemeAndSnapchat() {
        let p = Attribution.parse(URL(string: "myapp://products/42?ScCid=abc&UTM_SOURCE=snap")!)
        XCTAssertEqual(p?.path, "/products/42")
        XCTAssertEqual(p?.click["click_src"], "sccid")
        XCTAssertEqual(p?.click["utm_source"], "snap")
        XCTAssertNil(Attribution.parse(URL(string: "myapp://settings?tab=billing")!))
    }

    func testServerErrorsKeepTheBatchAndBackOffAndA400DropsIt() {
        let h = Harness(statuses: [503, nil, 400])
        h.start(.init(maxBatchSize: 50, trackAppOpens: false))
        h.sync { h.client.screen("Home", path: nil) }
        h.flush()
        XCTAssertEqual(h.client.queue.sync { h.client.snapshot.events.count }, 2)
        h.flush()  // inside the 2 s backoff
        XCTAssertEqual(h.sent.count, 1)
        h.clock.addTimeInterval(2.1)
        h.flush()  // no network
        h.clock.addTimeInterval(4.1)
        h.flush()  // 400: dropped
        XCTAssertEqual(h.client.queue.sync { h.client.snapshot.events.count }, 0)
        let first = (h.sent[0]["events"] as! [[String: Any]]).map { $0["dedupe_id"] as! String }
        let last = (h.sent[2]["events"] as! [[String: Any]]).map { $0["dedupe_id"] as! String }
        XCTAssertEqual(first, last)
    }

    func testSetEnabledFalseDeletesAndIsRemembered() {
        let h = Harness()
        h.start(.init(maxBatchSize: 50, trackAppOpens: false))
        h.sync {
            h.client.screen("Home", path: nil)
            h.client.setEnabled(false)
            h.client.screen("Other", path: nil)
        }
        h.flush()
        XCTAssertTrue(h.sent.isEmpty)
        XCTAssertNil(h.store.values["mb_queue_v1"])
        let again = Harness(store: h.store)
        again.start()
        again.sync { again.client.screen("X", path: nil) }
        again.flush()
        XCTAssertTrue(again.sent.isEmpty)
    }

    func testAppOpenOnlyAfter30SecondsAway() {
        let h = Harness()
        h.start()
        h.sync { h.client.didEnterBackground() }
        h.clock.addTimeInterval(10)
        h.sync { h.client.willEnterForeground(); h.client.didEnterBackground() }
        h.clock.addTimeInterval(31)
        h.sync { h.client.willEnterForeground() }
        h.flush()
        XCTAssertEqual(h.names().filter { $0 == "app_open" }.count, 2)
    }

    func testBatchesAreCapped() {
        let h = Harness()
        h.start(.init(maxBatchSize: 3, trackAppOpens: false))
        h.sync { for _ in 0..<7 { h.client.track("custom_tap", value: nil, currency: nil, params: [:]) } }
        h.flush()
        XCTAssertTrue(h.sent.allSatisfy { ($0["events"] as! [Any]).count <= 3 })
        XCTAssertEqual(h.events.count, 8)
    }

    func testUUIDShape() {
        XCTAssertNotNil(Client.uuid4("0123456789abcdef0123456789abcdef")
            .range(of: "^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$", options: .regularExpression))
    }

    func testSetSignedInMarksLaterEventsAndIsRemembered() {
        let h = Harness()
        h.start()
        h.sync { h.client.screen("Home", path: "/home") }
        h.sync { h.client.setSignedIn(true) }
        h.sync { h.client.screen("Account", path: "/account") }
        h.sync { h.client.track("purchase", value: 5, currency: "USD", params: ["lc_signed_in": .string("0")]) }
        h.flush()
        func flag(_ e: [String: Any]) -> String? { (e["params"] as! [String: Any])["lc_signed_in"] as? String }
        let byURL = Dictionary(grouping: h.events, by: { "\($0["name"]!) \($0["url"]!)" })
        XCTAssertNil(flag(byURL["page_view app://com.example.shop/home"]![0]))
        XCTAssertEqual(flag(byURL["page_view app://com.example.shop/account"]![0]), "1")
        XCTAssertEqual(flag(h.events.first { $0["name"] as? String == "purchase" }!), "0", "the caller's own value wins")

        let again = Harness(store: h.store)
        again.start()
        again.flush()
        XCTAssertEqual(flag(again.events[0]), "1", "remembered across launches")
        again.sync { again.client.setSignedIn(nil) }
        again.sync { again.client.screen("About", path: "/about") }
        again.flush()
        XCTAssertNil(flag(again.events.last!))
        XCTAssertNil(h.store.values["mb_signed_in_v1"])
    }

    func testSetSignedInBeforeStartWins() {
        let store = MemoryStore()
        store.values["mb_signed_in_v1"] = "0"
        let h = Harness(store: store)
        h.sync { h.client.setSignedIn(true) }
        h.start()
        h.flush()
        func flag(_ e: [String: Any]) -> String? { (e["params"] as! [String: Any])["lc_signed_in"] as? String }
        XCTAssertEqual(h.events.map(flag), ["1", "1"])
    }
}
