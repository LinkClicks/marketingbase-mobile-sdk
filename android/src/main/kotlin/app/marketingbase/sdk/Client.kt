package app.marketingbase.sdk

import org.json.JSONArray
import org.json.JSONObject

/**
 * The SDK's behaviour (SPEC.md), with storage, the network, the clock and randomness passed in.
 * Not thread-safe: [MarketingBase] calls it only from its own single background thread.
 */
internal class Client(private val env: Env) {
    data class AppInfo(
        val id: String,
        val version: String? = null,
        val build: String? = null,
        val osVersion: String? = null,
        val model: String? = null,
        val platform: String = "android",
    )

    interface Store {
        fun get(key: String): String?
        fun put(key: String, value: String)
        fun remove(key: String)
    }

    class Env(
        val store: Store,
        /** Blocking POST; the HTTP status, or null when there was no network. */
        val post: (url: String, body: String, headers: Map<String, String>) -> Int?,
        val now: () -> Long = { System.currentTimeMillis() },
        val randomHex: (bytes: Int) -> String,
        val log: (String) -> Unit = {},
        val userAgent: String? = null,
    )

    class Options(
        val endpoint: String = DEFAULT_ENDPOINT,
        val flushIntervalSeconds: Long = 10,
        val maxBatchSize: Int = 20,
        val trackAppOpens: Boolean = true,
        val debug: Boolean = false,
    )

    private var app: AppInfo? = null
    private var pixelKey = ""
    private var options = Options()
    private var started = false
    private var disabled = false
    /** true / false once the app has said; null while it has not (SPEC.md, setSignedIn). */
    private var signedIn: Boolean? = null
    private var signedInSet = false
    private var installId = ""
    private var sessionId = ""
    private var sessionCreated = 0L
    private var click: JSONObject? = null
    private val events = ArrayList<JSONObject>()
    private var currentPath = ""
    private var lastPath = ""
    private var backoffMs = 0L
    private var retryAt = 0L
    private var backgroundedAt: Long? = null

    val isStarted get() = started
    val maxBatch get() = options.maxBatchSize.coerceIn(1, 100)
    internal val queued: List<JSONObject> get() = events.toList()

    fun start(pixelKey: String, app: AppInfo, options: Options) {
        if (started) return
        if (!UUID_RE.matches(pixelKey)) {
            log("start: pixelKey must be the pixel key from MarketingBase (a UUID).")
            return
        }
        started = true
        this.pixelKey = pixelKey
        this.app = app
        this.options = options
        val store = env.store
        disabled = store.get(K_DISABLED) == "1"
        var firstOpen = false
        val stored = store.get(K_INSTALL)
        if (stored != null && INSTALL_RE.matches(stored)) {
            installId = stored
        } else {
            installId = "i_" + env.randomHex(16)
            store.put(K_INSTALL, installId)
            firstOpen = true
        }
        store.get(K_SESSION)?.let { raw ->
            runCatching { JSONObject(raw) }.getOrNull()?.let {
                sessionId = it.optString("id")
                sessionCreated = it.optLong("created")
            }
        }
        click = store.get(K_CLICK)?.let { runCatching { JSONObject(it) }.getOrNull() }
        if (!signedInSet) {
            signedIn = when (store.get(K_SIGNED_IN)) { "1" -> true; "0" -> false; else -> null }
        }
        store.get(K_QUEUE)?.let { raw ->
            runCatching { JSONArray(raw) }.getOrNull()?.let { arr ->
                for (i in 0 until arr.length()) arr.optJSONObject(i)?.let { events.add(it) }
            }
        }
        if (disabled) return
        if (firstOpen) push(makeEvent("first_open", emptyMap()))
        if (options.trackAppOpens) push(makeEvent("app_open", emptyMap()))
    }

    fun screen(name: String, path: String?) {
        if (!started || disabled) return
        val clean = name.trim().take(120)
        if (clean.isEmpty()) return
        val p = normalise(path ?: "/$clean")
        if (currentPath.isNotEmpty()) lastPath = currentPath
        currentPath = p
        push(makeEvent("page_view", mapOf("screen" to clean)))
    }

    fun track(event: String, value: Double?, currency: String?, params: Map<String, Any?>) {
        if (!started || disabled) return
        val name = event.trim().take(120)
        if (name.isEmpty()) return
        val e = makeEvent(name, params)
        if (value != null && !value.isNaN() && !value.isInfinite()) e.put("value", value)
        if (!currency.isNullOrEmpty()) e.put("currency", currency.take(10).uppercase())
        push(e)
    }

    fun handleDeepLink(link: String) {
        val app = app ?: return
        if (!started || disabled) return
        val parsed = Attribution.parse(link) ?: return
        val landing = "app://${app.id}${normalise(parsed.path)}" +
            if (parsed.query.isEmpty()) "" else "?${parsed.query}"
        val stored = JSONObject()
        val fields = JSONObject()
        for ((k, v) in parsed.click) fields.put(k, v)
        stored.put("fields", fields).put("landing_url", landing).put("ts", env.now())
        click = stored
        env.store.put(K_CLICK, stored.toString())
        val e = makeEvent("app_open", emptyMap())
        e.put("url", landing)
        push(e)
    }

    fun setEnabled(enabled: Boolean) {
        disabled = !enabled
        if (disabled) {
            events.clear()
            env.store.put(K_DISABLED, "1")
            env.store.remove(K_QUEUE)
        } else {
            env.store.remove(K_DISABLED)
        }
    }

    fun setSignedIn(value: Boolean?) {
        signedIn = value
        signedInSet = true
        if (value == null) env.store.remove(K_SIGNED_IN) else env.store.put(K_SIGNED_IN, if (value) "1" else "0")
    }

    fun onBackground() {
        backgroundedAt = env.now()
        flush()
    }

    fun onForeground() {
        if (!started || disabled) return
        val away = backgroundedAt
        if (away != null && env.now() - away >= REOPEN_AFTER_MS && options.trackAppOpens) {
            push(makeEvent("app_open", emptyMap()))
        }
        backgroundedAt = null
    }

    /** Sends what is queued, one request at a time, until it is empty or a send fails. */
    fun flush() {
        val app = app ?: return
        while (started && !disabled && events.isNotEmpty() && env.now() >= retryAt) {
            val install = events[0].optString("_install")
            val batch = ArrayList<JSONObject>()
            for (e in events) {
                if (e.optString("_install") != install) break
                batch.add(e)
                if (batch.size >= maxBatch) break
            }
            val appBody = JSONObject()
                .put("platform", app.platform).put("id", app.id)
                .put("sdk", "android/$SDK_VERSION").put("install_id", install)
            app.version?.let { appBody.put("version", it) }
            app.build?.let { appBody.put("build", it) }
            app.osVersion?.let { appBody.put("os_version", it) }
            app.model?.let { appBody.put("model", it) }
            if (batch.any { it.optString("name") == "first_open" }) appBody.put("first_open", true)
            val wire = JSONArray()
            for (e in batch) {
                val copy = JSONObject(e.toString())
                copy.remove("_install")
                wire.put(copy)
            }
            val body = JSONObject().put("pixel_key", pixelKey).put("app", appBody).put("events", wire)
            val headers = LinkedHashMap<String, String>()
            headers["Content-Type"] = "application/json"
            env.userAgent?.let { headers["User-Agent"] = it }
            val status = try { env.post(options.endpoint, body.toString(), headers) } catch (e: Exception) { null }
            if (options.debug) log("sent ${batch.size} event(s): HTTP ${status ?: "no network"}")
            val done = status != null && (status in 200..299 || status == 400 || status == 413)
            if (!done) {
                backoffMs = if (backoffMs == 0L) 2_000L else minOf(backoffMs * 2, MAX_BACKOFF_MS)
                retryAt = env.now() + backoffMs
                return
            }
            if (status == 400 || status == 413) log("dropped ${batch.size} event(s) the server refused (HTTP $status)")
            backoffMs = 0
            retryAt = 0
            val ids = batch.map { it.optString("dedupe_id") }.toSet()
            events.removeAll { it.optString("dedupe_id") in ids }
            persist()
        }
    }

    private fun currentSession(): String {
        val now = env.now()
        if (sessionId.isEmpty() || now < sessionCreated || now - sessionCreated >= SESSION_MS) {
            sessionId = "s_" + env.randomHex(16)
            sessionCreated = now
            env.store.put(K_SESSION, JSONObject().put("id", sessionId).put("created", now).toString())
        }
        return sessionId
    }

    private fun makeEvent(name: String, params: Map<String, Any?>): JSONObject {
        val app = app!!
        val p = JSONObject()
        click?.let { c ->
            if (env.now() - c.optLong("ts") <= Attribution.LIFETIME_MS) {
                val fields = c.optJSONObject("fields")
                fields?.keys()?.forEach { k -> p.put(k, fields.optString(k)) }
                p.put("landing_url", c.optString("landing_url"))
            }
        }
        signedIn?.let { p.put(SIGNED_IN_PARAM, if (it) "1" else "0") }
        for ((k, v) in params) p.put(k, toJson(v))
        p.put("session_id", currentSession())
        val e = JSONObject()
            .put("name", name)
            .put("ts", env.now())
            .put("url", "app://${app.id}${currentPath.ifEmpty { "/" }}")
            .put("dedupe_id", uuid4(env.randomHex(16)))
            .put("params", p)
            .put("_install", installId)
        if (name == "page_view" && lastPath.isNotEmpty()) e.put("referrer", "app://${app.id}$lastPath")
        return e
    }

    private fun push(e: JSONObject) {
        events.add(e)
        while (events.size > QUEUE_CAP) events.removeAt(0)
        persist()
        if (options.debug) log("queued ${e.optString("name")} ${e.optString("url")}")
        if (events.size >= maxBatch) flush()
    }

    private fun persist() {
        val arr = JSONArray()
        for (e in events) arr.put(e)
        env.store.put(K_QUEUE, arr.toString())
    }

    private fun log(message: String) = env.log("[MarketingBase] $message")

    companion object {
        const val SDK_VERSION = "0.2.0"
        const val DEFAULT_ENDPOINT = "https://pixel.marketingbase.app/c/"
        const val SESSION_MS = 24L * 3_600_000L
        const val QUEUE_CAP = 1000
        const val REOPEN_AFTER_MS = 30_000L
        const val MAX_BACKOFF_MS = 300_000L
        private const val K_INSTALL = "mb_install_v1"
        private const val K_SESSION = "mb_session_v1"
        private const val K_CLICK = "mb_click_v1"
        private const val K_QUEUE = "mb_queue_v1"
        private const val K_DISABLED = "mb_disabled_v1"
        private const val K_SIGNED_IN = "mb_signed_in_v1"
        /** The param the website's loader uses for lk('visitor', {signed_in}); the server reads it. */
        const val SIGNED_IN_PARAM = "lc_signed_in"
        private val UUID_RE = Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
        private val INSTALL_RE = Regex("^i_[0-9a-f]{32}$")

        fun normalise(path: String): String {
            var p = path.trim()
            val cut = p.indexOfFirst { it == '?' || it == '#' }
            if (cut >= 0) p = p.substring(0, cut)
            if (!p.startsWith("/")) p = "/$p"
            while (p.contains("//")) p = p.replace("//", "/")
            if (p.length > 1 && p.endsWith("/")) p = p.dropLast(1)
            return p.take(500)
        }

        fun uuid4(hex32: String): String {
            val h = hex32.padEnd(32, '0').take(32).toCharArray()
            h[12] = '4'
            h[16] = "89ab"[(h[16].digitToIntOrNull(16) ?: 0) % 4]
            val s = String(h)
            return "${s.substring(0, 8)}-${s.substring(8, 12)}-${s.substring(12, 16)}-${s.substring(16, 20)}-${s.substring(20)}"
        }

        fun toJson(v: Any?): Any = when (v) {
            null -> JSONObject.NULL
            is Map<*, *> -> JSONObject().also { o -> v.forEach { (k, x) -> o.put(k.toString(), toJson(x)) } }
            is Iterable<*> -> JSONArray().also { a -> v.forEach { a.put(toJson(it)) } }
            is Array<*> -> JSONArray().also { a -> v.forEach { a.put(toJson(it)) } }
            is String, is Boolean, is Int, is Long, is Double -> v
            is Float -> v.toDouble()
            is Number -> v.toDouble()
            else -> v.toString()
        }
    }
}
