package app.marketingbase.sdk

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * MarketingBase app analytics (SPEC.md).
 *
 * ```
 * // Application.onCreate():
 * MarketingBase.start(this, "<your pixel key>", trackActivities = true)
 * MarketingBase.screen("Product", "/products/[id]")
 * MarketingBase.track("purchase", value = 19.99, currency = "USD")
 * ```
 *
 * No advertising id; needs only INTERNET. Every call returns at once: the work runs on the
 * SDK's own thread and an error never reaches the app.
 */
object MarketingBase {
    const val SDK_VERSION = Client.SDK_VERSION
    private const val TAG = "MarketingBase"

    private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "marketingbase-sdk").apply { isDaemon = true }
    }
    @Volatile private var client: Client? = null
    private var pendingSignedIn: Boolean? = null
    private var pendingSignedInSet = false
    private var appContextStarted = false

    @JvmStatic
    @JvmOverloads
    fun start(
        context: Context,
        pixelKey: String,
        trackActivities: Boolean = false,
        endpoint: String = Client.DEFAULT_ENDPOINT,
        flushIntervalSeconds: Long = 10,
        maxBatchSize: Int = 20,
        trackAppOpens: Boolean = true,
        debug: Boolean = false,
    ) {
        val app = context.applicationContext as? Application ?: return
        synchronized(this) {
            if (appContextStarted) return
            appContextStarted = true
        }
        val info = appInfo(app)
        val prefs = app.getSharedPreferences("app.marketingbase.sdk", Context.MODE_PRIVATE)
        val store = object : Client.Store {
            override fun get(key: String) = prefs.getString(key, null)
            override fun put(key: String, value: String) { prefs.edit().putString(key, value).apply() }
            override fun remove(key: String) { prefs.edit().remove(key).apply() }
        }
        val random = SecureRandom()
        val env = Client.Env(
            store = store,
            post = ::post,
            randomHex = { n -> ByteArray(n).also { random.nextBytes(it) }.joinToString("") { "%02x".format(it) } },
            log = { Log.i(TAG, it) },
            userAgent = "MarketingBase-SDK/$SDK_VERSION (android ${info.osVersion}; ${info.id}/${info.version ?: ""})",
        )
        val c = Client(env)
        synchronized(this) {
            client = c
            // A setSignedIn made before start: applied first, so the stored value never beats it.
            if (pendingSignedInSet) onSdkThread { it.setSignedIn(pendingSignedIn) }
        }
        val options = Client.Options(endpoint, flushIntervalSeconds, maxBatchSize, trackAppOpens, debug)
        onSdkThread { it.start(pixelKey, info, options) }
        val every = flushIntervalSeconds.coerceAtLeast(1)
        executor.scheduleWithFixedDelay({ safely { c.flush() } }, every, every, TimeUnit.SECONDS)
        app.registerActivityLifecycleCallbacks(Lifecycle(trackActivities))
        app.registerComponentCallbacks(object : ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                if (level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN) onSdkThread { it.onBackground() }
            }
            override fun onConfigurationChanged(newConfig: Configuration) {}
            @Deprecated("Deprecated in Java") override fun onLowMemory() {}
        })
    }

    /** One screen view. [path] is the route pattern (`/products/[id]`), never ids or personal data. */
    @JvmStatic
    @JvmOverloads
    fun screen(name: String, path: String? = null) = onSdkThread { it.screen(name, path) }

    /** A conversion or custom event, with the website's event names (`purchase`, `lead`, …). */
    @JvmStatic
    @JvmOverloads
    fun track(event: String, value: Double? = null, currency: String? = null, params: Map<String, Any?> = emptyMap()) {
        val copy = HashMap(params)
        onSdkThread { it.track(event, value, currency, copy) }
    }

    /** Call with the Intent's data in onCreate and onNewIntent. */
    @JvmStatic
    fun handleDeepLink(uri: Uri?) {
        val link = uri?.toString() ?: return
        onSdkThread { it.handleDeepLink(link) }
    }

    /**
     * `true` when the person signs in, `false` when they sign out, `null` when unknown.
     * Remembered across launches; splits Analytics into signed-in people and everyone else.
     */
    @JvmStatic
    fun setSignedIn(signedIn: Boolean?) {
        synchronized(this) {
            if (client == null) {
                pendingSignedIn = signedIn
                pendingSignedInSet = true
                return
            }
        }
        onSdkThread { it.setSignedIn(signedIn) }
    }

    /** `false` stops collection and deletes queued events (consent). Remembered across launches. */
    @JvmStatic
    fun setEnabled(enabled: Boolean) = onSdkThread { it.setEnabled(enabled) }

    /** Sends what is queued now. The SDK also does this on its own. */
    @JvmStatic
    fun flush() = onSdkThread { it.flush() }

    private fun onSdkThread(work: (Client) -> Unit) {
        val c = client ?: return
        try { executor.execute { safely { work(c) } } } catch (e: Exception) { /* shut down */ }
    }

    private inline fun safely(work: () -> Unit) {
        try { work() } catch (e: Throwable) { Log.w(TAG, "internal error", e) }
    }

    private fun post(url: String, body: String, headers: Map<String, String>): Int? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 15_000
                readTimeout = 30_000
                doOutput = true
                headers.forEach { (k, v) -> setRequestProperty(k, v) }
            }
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            runCatching { (if (status >= 400) conn.errorStream else conn.inputStream)?.use { it.readBytes() } }
            status
        } catch (e: Exception) {
            null
        } finally {
            conn?.disconnect()
        }
    }

    private fun appInfo(app: Application): Client.AppInfo {
        var version: String? = null
        var build: String? = null
        try {
            val pkg = app.packageManager.getPackageInfo(app.packageName, 0)
            version = pkg.versionName
            build = if (Build.VERSION.SDK_INT >= 28) pkg.longVersionCode.toString()
            else @Suppress("DEPRECATION") pkg.versionCode.toString()
        } catch (e: Exception) { }
        return Client.AppInfo(
            id = app.packageName,
            version = version,
            build = build,
            osVersion = Build.VERSION.RELEASE,
            model = Build.MODEL?.take(80),
        )
    }

    /** Foreground/background from started activities, and Activity screens when asked. */
    private class Lifecycle(private val trackActivities: Boolean) : Application.ActivityLifecycleCallbacks {
        private var started = 0
        override fun onActivityStarted(activity: Activity) {
            if (started++ == 0) onSdkThread { it.onForeground() }
        }
        override fun onActivityStopped(activity: Activity) {
            if (--started <= 0) {
                started = 0
                if (!activity.isChangingConfigurations) onSdkThread { it.onBackground() }
            }
        }
        override fun onActivityResumed(activity: Activity) {
            if (!trackActivities) return
            val name = activity.javaClass.simpleName.removeSuffix("Activity").ifEmpty { activity.javaClass.simpleName }
            screen(name, "/" + name.replace(Regex("([a-z0-9])([A-Z])"), "$1-$2").lowercase())
        }
        override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
        override fun onActivityPaused(activity: Activity) {}
        override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
        override fun onActivityDestroyed(activity: Activity) {}
    }
}
