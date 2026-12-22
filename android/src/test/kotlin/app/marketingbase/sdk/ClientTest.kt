package app.marketingbase.sdk

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The Android SDK against SPEC.md, with fake storage, network and clock. */
class ClientTest {
    class MemoryStore : Client.Store {
        val values = HashMap<String, String>()
        override fun get(key: String) = values[key]
        override fun put(key: String, value: String) { values[key] = value }
        override fun remove(key: String) { values.remove(key) }
    }

    internal class Harness(val store: MemoryStore = MemoryStore(), statuses: List<Int?> = emptyList()) {
        var clock = 1_766_000_000_000L
        var counter = 0
        val statuses = ArrayList(statuses)
        val sent = ArrayList<JSONObject>()
        val client = Client(
            Client.Env(
                store = store,
                post = { _, body, _ ->
                    sent.add(JSONObject(body))
                    if (this.statuses.isEmpty()) 200 else this.statuses.removeAt(0)
                },
                now = { clock },
                randomHex = { n -> (++counter).toString(16).padStart(n * 2, '0') },
            ),
        )

        fun start(options: Client.Options = Client.Options(maxBatchSize = 50)) =
            client.start(KEY, APP, options)

        val events: List<JSONObject>
            get() = sent.flatMap { b -> (0 until b.getJSONArray("events").length()).map { b.getJSONArray("events").getJSONObject(it) } }

        fun names() = events.map { it.getString("name") }
    }

    companion object {
        const val KEY = "11111111-2222-4333-8444-555555555555"
        internal val APP = Client.AppInfo(id = "com.example.shop", version = "1.2.0", build = "7", osVersion = "15", model = "Pixel 8")
        internal val NO_OPENS = Client.Options(maxBatchSize = 50, trackAppOpens = false)
    }

    @Test fun firstStartSendsFirstOpenThenAppOpenWithALastingInstall() {
        val h = Harness()
        h.start()
        h.client.flush()
        assertEquals(listOf("first_open", "app_open"), h.names())
        val app = h.sent[0].getJSONObject("app")
        val install = app.getString("install_id")
        assertTrue(Regex("^i_[0-9a-f]{32}$").matches(install))
        assertTrue(app.getBoolean("first_open"))
        assertEquals("android/0.2.0", app.getString("sdk"))
        assertEquals("android", app.getString("platform"))
        assertFalse(h.events[0].has("_install"))

        val again = Harness(h.store)
        again.start()
        again.client.flush()
        assertEquals(listOf("app_open"), again.names())
        assertEquals(install, again.sent[0].getJSONObject("app").getString("install_id"))
        assertFalse(again.sent[0].getJSONObject("app").has("first_open"))
    }

    @Test fun aBadKeyStartsNothing() {
        val h = Harness()
        h.client.start("nope", APP, Client.Options())
        h.client.screen("Home", null)
        h.client.flush()
        assertTrue(h.sent.isEmpty())
    }

    @Test fun screensAndEvents() {
        val h = Harness()
        h.start(NO_OPENS)
        h.client.screen("Home", null)
        h.client.screen("Product", "/products/[id]?x=1")
        h.client.track("purchase", 19.99, "usd", mapOf("order_id" to "A-1", "session_id" to "mine", "items" to listOf(1, 2)))
        h.client.flush()
        val events = h.events.filter { it.getString("name") != "first_open" }
        assertEquals(
            listOf("app://com.example.shop/Home", "app://com.example.shop/products/[id]", "app://com.example.shop/products/[id]"),
            events.map { it.getString("url") },
        )
        assertEquals("app://com.example.shop/Home", events[1].getString("referrer"))
        assertEquals(19.99, events[2].getDouble("value"), 0.0)
        assertEquals("USD", events[2].getString("currency"))
        val params = events[2].getJSONObject("params")
        assertEquals("A-1", params.getString("order_id"))
        assertEquals(2, params.getJSONArray("items").length())
        assertNotEquals("mine", params.getString("session_id"))
        assertEquals(3, events.map { it.getString("dedupe_id") }.toSet().size)
    }

    @Test fun theSessionLasts24Hours() {
        val h = Harness()
        h.start(NO_OPENS)
        h.client.screen("A", null)
        h.clock += Client.SESSION_MS - 1
        h.client.screen("B", null)
        h.clock += 2
        h.client.screen("C", null)
        h.client.flush()
        val ids = h.events.filter { it.getString("name") == "page_view" }.map { it.getJSONObject("params").getString("session_id") }
        assertEquals(ids[0], ids[1])
        assertNotEquals(ids[1], ids[2])
    }

    @Test fun aDeepLinkKeepsItsClickFor30DaysAndDropsEverythingElse() {
        val h = Harness()
        h.start(NO_OPENS)
        h.client.handleDeepLink("https://shop.example.com/products/42?utm_source=tiktok&ttclid=E.C.P.abc&token=SECRET")
        h.client.screen("Product", "/products/[id]")
        h.clock += 31L * 86_400_000L
        h.client.screen("Home", null)
        h.client.flush()
        val events = h.events.filter { it.getString("name") != "first_open" }
        assertEquals("app_open", events[0].getString("name"))
        assertEquals("app://com.example.shop/products/42?utm_source=tiktok&ttclid=E.C.P.abc", events[0].getString("url"))
        assertFalse(h.sent.toString().contains("SECRET"))
        val p1 = events[1].getJSONObject("params")
        assertEquals("E.C.P.abc", p1.getString("click_id"))
        assertEquals("ttclid", p1.getString("click_src"))
        assertEquals("tiktok", p1.getString("utm_source"))
        assertFalse(events[2].getJSONObject("params").has("click_id"))
    }

    @Test fun customSchemeAndSnapchat() {
        val p = Attribution.parse("myapp://products/42?ScCid=abc&UTM_SOURCE=snap")
        assertEquals("/products/42", p?.path)
        assertEquals("sccid", p?.click?.get("click_src"))
        assertEquals("snap", p?.click?.get("utm_source"))
        assertNull(Attribution.parse("myapp://settings?tab=billing"))
    }

    @Test fun serverErrorsKeepTheBatchAndBackOffAndA400DropsIt() {
        val h = Harness(statuses = listOf(503, null, 400))
        h.start(NO_OPENS)
        h.client.screen("Home", null)
        h.client.flush()
        assertEquals(2, h.client.queued.size)
        h.client.flush() // inside the 2 s backoff
        assertEquals(1, h.sent.size)
        h.clock += 2_100
        h.client.flush() // no network
        h.clock += 4_100
        h.client.flush() // 400: dropped
        assertEquals(0, h.client.queued.size)
        fun ids(i: Int) = h.sent[i].getJSONArray("events").let { a -> (0 until a.length()).map { a.getJSONObject(it).getString("dedupe_id") } }
        assertEquals(ids(0), ids(2))
    }

    @Test fun setEnabledFalseDeletesAndIsRemembered() {
        val h = Harness()
        h.start(NO_OPENS)
        h.client.screen("Home", null)
        h.client.setEnabled(false)
        h.client.screen("Other", null)
        h.client.flush()
        assertTrue(h.sent.isEmpty())
        assertNull(h.store.values["mb_queue_v1"])
        val again = Harness(h.store)
        again.start()
        again.client.screen("X", null)
        again.client.flush()
        assertTrue(again.sent.isEmpty())
    }

    @Test fun appOpenOnlyAfter30SecondsAway() {
        val h = Harness()
        h.start()
        h.client.onBackground()
        h.clock += 10_000
        h.client.onForeground()
        h.client.onBackground()
        h.clock += 31_000
        h.client.onForeground()
        h.client.flush()
        assertEquals(2, h.names().count { it == "app_open" })
    }

    @Test fun batchesAreCappedAndTheQueueKeepsTheNewest() {
        val h = Harness()
        h.start(Client.Options(maxBatchSize = 3, trackAppOpens = false))
        repeat(7) { h.client.track("custom_tap", null, null, emptyMap()) }
        h.client.flush()
        assertTrue(h.sent.all { it.getJSONArray("events").length() <= 3 })
        assertEquals(8, h.events.size)

        val offline = Harness(statuses = List(2000) { null })
        offline.start(Client.Options(maxBatchSize = 100, trackAppOpens = false))
        repeat(1100) { offline.client.track("t$it", null, null, emptyMap()) }
        assertEquals(Client.QUEUE_CAP, offline.client.queued.size)
        assertEquals("t1099", offline.client.queued.last().getString("name"))
    }

    @Test fun uuidShape() {
        assertTrue(Regex("^[0-9a-f]{8}-[0-9a-f]{4}-4[0-9a-f]{3}-[89ab][0-9a-f]{3}-[0-9a-f]{12}$")
            .matches(Client.uuid4("0123456789abcdef0123456789abcdef")))
        assertEquals("/products/[id]", Client.normalise("products//[id]/?q=1"))
    }

    @Test fun setSignedInMarksLaterEventsAndIsRemembered() {
        val h = Harness()
        h.start(NO_OPENS)
        h.client.screen("Home", "/home")
        h.client.setSignedIn(true)
        h.client.screen("Account", "/account")
        h.client.track("purchase", 5.0, "USD", mapOf("lc_signed_in" to "0"))
        h.client.flush()
        fun flag(e: JSONObject) = e.getJSONObject("params").optString("lc_signed_in", "")
        assertEquals(listOf("", "1", "0"), h.events.filter { it.getString("name") != "first_open" }.map(::flag))

        val again = Harness(h.store)
        again.start(Client.Options(maxBatchSize = 50))
        again.client.flush()
        assertEquals("1", flag(again.events[0]))
        again.client.setSignedIn(null)
        again.client.screen("About", "/about")
        again.client.flush()
        assertEquals("", flag(again.events.last()))
        assertNull(h.store.get("mb_signed_in_v1"))
    }

    @Test fun setSignedInBeforeStartWins() {
        val store = MemoryStore()
        store.put("mb_signed_in_v1", "0")
        val h = Harness(store)
        h.client.setSignedIn(true)
        h.start(Client.Options(maxBatchSize = 50))
        h.client.flush()
        assertEquals(listOf("1", "1"), h.events.map { it.getJSONObject("params").getString("lc_signed_in") })
    }
}
