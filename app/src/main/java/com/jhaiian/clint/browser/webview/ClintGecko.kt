package com.jhaiian.clint.browser.webview

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.webkit.JavascriptInterface
import com.jhaiian.clint.settings.sitepermissions.SitePermissionDatabase
import com.jhaiian.clint.settings.sitepermissions.SitePermissionManager
import com.jhaiian.clint.util.ignoreErrors
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.mozilla.geckoview.ContentBlocking
import org.mozilla.geckoview.GeckoPreferenceController
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoRuntimeSettings
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.StorageController
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtensionController
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import java.io.IOException
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import com.jhaiian.clint.ui.theme.AppearancePrefs
import com.jhaiian.clint.util.get
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.graphics.Color
import android.os.SystemClock
import androidx.preference.PreferenceManager
import com.jhaiian.clint.backup.CookieBackup
import com.jhaiian.clint.backup.ExtensionBackup
import com.jhaiian.clint.browser.find.FIND_CURRENT_RGB
import com.jhaiian.clint.browser.find.FIND_MATCH_RGB
import com.jhaiian.clint.browser.home.CLINT_HOME_URL
import com.jhaiian.clint.crash.GeckoCrashService
import com.jhaiian.clint.customtheme.resolveThemeChrome
import com.jhaiian.clint.extensions.ClintExtensions
import com.jhaiian.clint.extensions.PinnedUblockConfig
import com.jhaiian.clint.extensions.UnsignedExtensionStore
import com.jhaiian.clint.privacy.PrivacyGuard
import com.jhaiian.clint.privacy.PrivacyPrefs
import com.jhaiian.clint.settings.accessibility.AccessibilityPrefs
import com.jhaiian.clint.settings.datasaver.DataSaverSiteException
import com.jhaiian.clint.translation.ClintTranslations
import com.jhaiian.clint.ui.theme.ThemeMode
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

object ClintGecko {

    private const val TAG = "ClintGecko"
    private const val EXT_ID = "clint@jhaiian.com"
    private const val EXT_URI = "resource://android/assets/clint-ext/"
    internal const val ADBLOCK_ID = PinnedUblockConfig.ID
    private const val ADBLOCK_XPI_ASSET = "ublock-origin.xpi"
    private const val BG_APP = "clintBg"
    const val CONTENT_APP = "clint"
    private const val READY_TIMEOUT_MS = 8000L
    private const val MAX_PENDING_BINDINGS = 64
    private const val RUNNING_CRITICAL = 15
    private const val TRIM_MEMORY_BACKGROUND_LEVEL = 40
    private const val TRIM_MEMORY_MODERATE_LEVEL = 60
    private const val TRIM_DEBOUNCE_MS = 5000L
    private const val EXTENSION_RESPAWN_COOLDOWN_MS = 30000L
    private const val EXTENSION_STABLE_MS = 300000L
    private const val MAX_FOREGROUND_RESPAWNS = 4
    private const val BACKGROUND_IMAGE_TRIM_DELAY_MS = 60000L
    private const val COOKIES_TIMEOUT_MS = 3000L
    private const val COOKIE_OP_TIMEOUT_MS = 8000L
    private const val UNSIGNED_INSTALL_TIMEOUT_MS = 30000L
    private const val SYNC_TIMEOUT_MS = 1500L
    private const val MAX_QUEUED_OBSERVATION_TABS = 16
    private const val MAX_QUEUED_OBSERVATIONS = 48
    private const val OBSERVATION_BIND_GRACE_MS = 4000L
    const val PREF_WEBSITE_ISOLATION = "website_isolation_enabled"
    const val DEFAULT_WEBSITE_ISOLATION = false

    private lateinit var appContext: Context
    private var runtimeRef: GeckoRuntime? = null
    val runtime: GeckoRuntime get() = runtimeRef!!

    val main = Handler(Looper.getMainLooper())
    val io: ExecutorService = idlePool(3)
    val bridgeExecutor: ExecutorService = idlePool(1)

    private fun idlePool(size: Int): ExecutorService =
        ThreadPoolExecutor(size, size, 30L, TimeUnit.SECONDS, LinkedBlockingQueue<Runnable>()).apply {
            allowCoreThreadTimeOut(true)
        }

    @Volatile var isReady = false
        private set
    private val waiters = ArrayList<() -> Unit>()
    @Volatile var extension: WebExtension? = null
        private set
    @Volatile private var bgPort: WebExtension.Port? = null

    private val views = Collections.synchronizedMap(WeakHashMap<GeckoSession, WeakReference<ClintWebView>>())
    private val pendingNonces = ConcurrentHashMap<String, WeakReference<ClintWebView>>()
    private val pendingTabs = ConcurrentHashMap<String, Pair<Int, String>>()
    private val tabByExt = ConcurrentHashMap<Int, WeakReference<ClintWebView>>()
    private val queuedObservations = LinkedHashMap<Int, MutableList<JSONObject>>()
    private val storeByProfile = ConcurrentHashMap<String, String>()
    private val rpc = PortRpc<JSONObject>()
    private val unsignedQueue = ArrayList<JSONObject>()
    private val seedQueue = ArrayList<JSONObject>()

    // First-install filter-list seeding state: "pending" is set when the
    // bundled uBlock is about to be installed fresh, "done" once the seeded
    // selection is verified in uBlock storage (or immediately for installs
    // that predate seeding, whose user settings must not be touched).
    private const val PREF_UBLOCK_SEED_STATE = "ublock_filter_seed_state"
    // One-time append-only CHN-0 (AdGuard Chinese) addition for installs
    // seeded before it joined the factory defaults (2026-12-17).
    private const val PREF_UBLOCK_CHN_MERGE_DONE = "ublock_chn_merge_done"
    // One-time strip-only enforcement (2026-12-20 final): remove the
    // "uBlock filters" group keys and guard-read storage until stable.
    // cachedManagedStorage adminSettings was a dead path (official XPI
    // has no managed_schema, so vAPI.adminStorage never reads the cache)
    // and a single delayed verify missed late in-memory write-backs.
    private const val PREF_UBLOCK_STRIP_DONE = "ublock_filters_strip_v3_done"
    private const val SEED_RPC_TIMEOUT_MS = 20000L

    @Volatile var foregroundView: WeakReference<ClintWebView>? = null

    fun homepageExtensionUrl(): String? {
        val meta = extension?.metaData ?: return null
        val baseUrl = runCatching { meta.javaClass.getField("baseUrl").get(meta) as? String }
            .getOrNull()?.trimEnd('/') ?: return null
        if (!baseUrl.startsWith("moz-extension://") || baseUrl.contains('#') || baseUrl.contains('?')) return null
        return "$baseUrl/home/movie.html"
    }

    fun isHomepageExtensionUrl(url: String?): Boolean {
        val expected = homepageExtensionUrl() ?: return false
        val candidate = url?.substringBefore('#')?.substringBefore('?') ?: return false
        return candidate == expected
    }

    @Volatile var configProvider: (() -> JSONObject)? = null
    @Volatile var fontSizeOverride: Int? = null

    private class ScriptEntry(val code: String, val topOnly: Boolean)

    private data class BridgeMethodKey(val type: Class<*>, val name: String, val arity: Int)

    private val scripts = LinkedHashMap<String, ScriptEntry>()
    private val specs = ConcurrentHashMap<String, List<String>>()
    private val interfaceMethodNames = ConcurrentHashMap<Class<*>, List<String>>()
    private val bridgeMethods = ConcurrentHashMap<BridgeMethodKey, Method>()
    private var bundleSeq = 0
    private var bundleScheduled = false
    @Volatile private var runtimeJs: String? = null
    @Volatile private var lastTrimAt = 0L
    private var extensionSpawningDisabled = false
    private var spawningDisabledInForeground = false
    private var spawningDisabledAt = 0L
    private var lastExtensionRespawnAt = 0L
    private var foregroundRespawns = 0
    private var startedActivities = 0
    private val extensionRespawn = Runnable { respawnExtensionProcess() }
    private val backgroundImageTrim = Runnable { if (startedActivities == 0) clearImageCache() }
    @Volatile private var bundleInFlight = false
    private val syncWaiters = ArrayList<() -> Unit>()

    val geckoVersion: String by lazy {
        runCatching {
            Class.forName("org.mozilla.geckoview.BuildConfig").getField("MOZ_APP_VERSION").get(null) as String
        }.getOrDefault("159.0")
    }

    fun nativeUserAgent(): String {
        val major = geckoVersion.substringBefore('.')
        return "Mozilla/5.0 (Android ${Build.VERSION.RELEASE}; Mobile; rv:$major.0) Gecko/$major.0 Firefox/$major.0"
    }

    fun genericUserAgent(): String {
        val major = geckoVersion.substringBefore('.')
        return "Mozilla/5.0 (Android 10; Mobile; rv:$major.0) Gecko/$major.0 Firefox/$major.0"
    }

    fun isGenericUserAgentEnabled(): Boolean {
        if (!::appContext.isInitialized) return true
        val context = appContext
        return runCatching {
            PreferenceManager.getDefaultSharedPreferences(context)
                .getBoolean("custom_user_agent", true)
        }.getOrDefault(true)
    }

    fun defaultUserAgent(): String =
        if (isGenericUserAgentEnabled()) genericUserAgent() else nativeUserAgent()

    fun desktopUserAgent(): String {
        val major = geckoVersion.substringBefore('.')
        return "Mozilla/5.0 (X11; Linux x86_64; rv:$major.0) Gecko/20100101 Firefox/$major.0"
    }

    fun userAgent(desktop: Boolean): String = if (desktop) desktopUserAgent() else defaultUserAgent()

    fun init(context: Context) {
        if (runtimeRef != null) return
        appContext = context.applicationContext
        val startupPrefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        val aboutConfigEnabled = startupPrefs.getBoolean("about_config_enabled", false)
        val websiteIsolationEnabled = startupPrefs.getBoolean(PREF_WEBSITE_ISOLATION, DEFAULT_WEBSITE_ISOLATION)
        val settings = GeckoRuntimeSettings.Builder()
            .javaScriptEnabled(true)
            .aboutConfigEnabled(aboutConfigEnabled)
            .fissionEnabled(websiteIsolationEnabled)
            .remoteDebuggingEnabled(false)
            .extensionsWebAPIEnabled(true)
            .consoleOutput((appContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0)
            .crashHandler(GeckoCrashService::class.java)
            .build()
        ignoreErrors { ExtensionBackup.applyPending(appContext) }
        ignoreErrors { CookieBackup.applyPending(appContext) }
        runtimeRef = GeckoRuntime.create(appContext, settings)
        // Each startup step is isolated: runtimeRef is already set, so a
        // throwing step must not abort init and permanently skip the
        // built-in extension registration below (no retry would ever run).
        fun step(name: String, block: () -> Unit) {
            runCatching(block).onFailure { Log.e(TAG, "init step failed: $name", it) }
        }
        step("disableTelemetry") { disableTelemetry() }
        step("applyFindColors") { applyFindColors() }
        step("applyFontSize") { applyFontSize(appContext) }
        step("applyForceZoom") { applyForceZoom(appContext) }
        step("applyColorFilter") { applyColorFilter(appContext) }
        step("translations") { ClintTranslations.applyPrefs(appContext) }
        step("secureDns") { SecureDns.apply(appContext) }
        step("privacyPrefs") { PrivacyPrefs.applyGeckoPrefs(appContext) }
        step("performancePrefs") { PerformancePrefs.applyGeckoPrefs(appContext) }
        step("trackingProtection") { applyTrackingProtection(appContext) }
        step("privacyGuard") { PrivacyGuard.onRuntimeReady(appContext) }
        step("webNotifications") { ClintWebNotifications.install(appContext, runtime) }
        step("extensionProcessDelegate") {
            runtime.webExtensionController.setExtensionProcessDelegate(extensionProcessDelegate)
        }
        step("extensionsInit") { ClintExtensions.init(appContext, runtime) }
        step("addonBlocklistOff") {
            // The ~105s install (round 13 timing log) is Gecko's add-on
            // network checks (blocklist / signature services) timing out
            // on CN network. The bundled XPI is signature-verified
            // locally; skip the blocklist network check so install does
            // not wait on unreachable Mozilla services.
            GeckoPreferenceController.setGeckoPref(
                "extensions.blocklist.enabled", false,
                GeckoPreferenceController.PREF_BRANCH_USER
            )
        }
        step("installExtension") { installExtension() }
        step("ensureBuiltInAdBlocker") {
            // Round 12 (user order 2026-12-17): install right after the
            // setup wizard completes, no self-imposed delay. The old 4s
            // deferral (test3 crash-on-open era) is gone; crash safety now
            // comes from the full-chain runCatching isolation, not waiting.
            // During the wizard itself (setup not complete) do not race the
            // wizard's own add-on flow; finishSetup() triggers it instead.
            // Round 13 (device timing log 2026-12-17 23:14): the install
            // itself takes ~105s inside Gecko (signature/blocklist network
            // checks timing out on CN network), whichever path starts it.
            // Start it at runtime init — during the setup wizard — so it
            // runs in the background while the user walks the wizard and
            // is done (or nearly) by the time the main UI opens, instead
            // of starting the 105s clock only after wizard completion.
            ClintExtensions.beginAdBlockerTiming(
                if (startupPrefs.getBoolean("setup_complete", false)) {
                    "app launch (setup already complete)"
                } else {
                    "runtime init during setup wizard (background pre-install)"
                }
            )
            main.post { runCatching { ensureBuiltInAdBlocker() } }
        }
        main.postDelayed({ markReady() }, READY_TIMEOUT_MS)
        io.execute {
            ignoreErrors { loadRuntime() }
            ignoreErrors { "https://www.example.com/".toHttpUrlOrNull()?.topPrivateDomain() }
        }
    }

    private val telemetryOffBooleans = listOf(
        "datareporting.healthreport.uploadEnabled",
        "datareporting.policy.dataSubmissionEnabled",
        "datareporting.usage.uploadEnabled",
        "toolkit.telemetry.enabled",
        "toolkit.telemetry.unified",
        "toolkit.telemetry.archive.enabled",
        "toolkit.telemetry.newProfilePing.enabled",
        "toolkit.telemetry.shutdownPingSender.enabled",
        "toolkit.telemetry.updatePing.enabled",
        "toolkit.telemetry.bhrPing.enabled",
        "toolkit.telemetry.firstShutdownPing.enabled",
        "toolkit.telemetry.coverage.opt-out",
        "toolkit.coverage.opt-out",
        "browser.ping-centre.telemetry",
        "browser.discovery.enabled",
        "browser.crashReports.unsubmittedCheck.enabled",
        "browser.crashReports.unsubmittedCheck.autoSubmit2",
        "app.shield.optoutstudies.enabled",
        "app.normandy.enabled",
        "messaging-system.rsexperimentloader.enabled",
        "network.captive-portal-service.enabled",
        "network.connectivity-service.enabled"
    )

    private val telemetryOffStrings = mapOf(
        "toolkit.telemetry.server" to "data:,",
        "toolkit.telemetry.server_owner" to "",
        "toolkit.coverage.endpoint.base" to "",
        "datareporting.healthreport.about.reportUrl" to ""
    )

    private val findColorPrefs = mapOf(
        "ui.textHighlightBackground" to "#%06x".format(FIND_MATCH_RGB),
        "ui.textHighlightForeground" to "#000000",
        "ui.textSelectAttentionBackground" to "#%06x".format(FIND_CURRENT_RGB)
    )

    private fun applyFindColors() {
        findColorPrefs.forEach { (pref, value) ->
            ignoreErrors { GeckoPreferenceController.setGeckoPref(pref, value, GeckoPreferenceController.PREF_BRANCH_USER) }
        }
    }

    private fun disableTelemetry() {
        telemetryOffBooleans.forEach { pref ->
            ignoreErrors { GeckoPreferenceController.setGeckoPref(pref, false, GeckoPreferenceController.PREF_BRANCH_USER) }
        }
        telemetryOffStrings.forEach { (pref, value) ->
            ignoreErrors { GeckoPreferenceController.setGeckoPref(pref, value, GeckoPreferenceController.PREF_BRANCH_USER) }
        }
    }

    fun whenReady(action: () -> Unit) {
        if (isReady) {
            action()
            return
        }
        synchronized(waiters) { waiters.add(action) }
    }

    private fun markReady() {
        if (isReady) return
        isReady = true
        val list = synchronized(waiters) { ArrayList(waiters).also { waiters.clear() } }
        list.forEach { runCatching { it() }.onFailure { e -> Log.e(TAG, "ready waiter crashed", e) } }
    }

    private fun installExtension() {
        runtime.webExtensionController.ensureBuiltIn(EXT_URI, EXT_ID).accept(
            { ext -> runCatching {
                if (ext != null) {
                    extension = ext
                    ext.setMessageDelegate(backgroundDelegate, BG_APP)
                    synchronized(views) { views.values.toList() }.forEach { it.get()?.attachExtension(ext) }
                }
                markReady()
            }.onFailure { Log.e(TAG, "installExtension callback crashed", it); markReady() } },
            { markReady() }
        )
    }

    @Volatile private var adBlockerGeneration = 0
    @Volatile private var adBlockerInFlight = false
    // True while a controller.install() call for the bundled XPI has not
    // called back yet. A watchdog/manual retry must never start a second
    // concurrent install of the same XPI; it waits for this one instead.
    @Volatile private var adBlockerInstallOutstanding = false

    /**
     * Setup-wizard install for uBlock: the wizard's own add-on flow
     * (ClintExtensions.install on user tap, ExtensionHost composed) is the
     * proven path, but its AMO download URL is blocked for CN IPs
     * (user-reported 2026-12-17). Feed it the APK-bundled signed XPI as a
     * local file instead of the store download. Filter-list seeding still
     * runs from ensureBuiltInAdBlocker once the main UI starts.
     */
    private fun tlog(step: String) {
        runCatching { ClintExtensions.logAdBlockerTiming(step) }
    }

    /**
     * Setup wizard just completed: install/verify bundled uBlock NOW
     * (user order 2026-12-17), before the main UI settles, with the
     * full-chain timing log running so any slowness is attributable.
     */
    fun onSetupComplete(context: Context) {
        init(context)
        // Install already started in the background at runtime init
        // (round 13); just make sure it is running, do not reset the
        // timing log or restart the ~105s install clock.
        tlog("setup wizard completed")
        main.post { runCatching { ensureBuiltInAdBlocker() } }
    }

    fun installBundledUblockFromWizard(context: Context) {
        ClintExtensions.beginAdBlockerTiming("setup wizard uBlock tap")
        init(context)
        tlog("wizard: runtime init returned")
        if (ublockSeedState() == null) setUblockSeedState("pending")
        ClintExtensions.setAdBlockerStatus(
            "pending",
            "Installing bundled uBlock Origin ${PinnedUblockConfig.VERSION} " +
                "via setup wizard (bundled XPI, no store download)"
        )
        io.execute {
            tlog("wizard: staging XPI from assets (io thread)")
            val staged = runCatching {
                val target = java.io.File(
                    appContext.filesDir,
                    "ublock-origin-${PinnedUblockConfig.VERSION}.xpi"
                )
                appContext.assets.open(ADBLOCK_XPI_ASSET).use { input ->
                    target.outputStream().use { output -> input.copyTo(output) }
                }
                target
            }.getOrElse { error ->
                tlog("wizard: staging FAILED — ${describeError(error)}")
                main.post {
                    ClintExtensions.setAdBlockerStatus(
                        "failed",
                        "Could not stage bundled uBlock Origin XPI from assets — ${describeError(error)}"
                    )
                }
                return@execute
            }
            tlog("wizard: XPI staged (${staged.length()} bytes)")
            main.post {
                // Same ready gate as the background path (round 13): an
                // install issued before clint-ext registration completes
                // never calls back.
                if (!isReady) tlog("wizard: waiting for Gecko runtime ready before install")
                whenReady {
                    tlog("wizard: handing staged XPI to ClintExtensions.install")
                    ClintExtensions.install(
                        android.net.Uri.fromFile(staged).toString(),
                        WebExtensionController.INSTALLATION_METHOD_FROM_FILE
                    )
                }
            }
        }
    }

    /** Manual retry from the extensions screen status card. */
    fun retryEnsureBuiltInAdBlocker() {
        if (runtimeRef == null) {
            ClintExtensions.setAdBlockerStatus("failed", "Gecko runtime not created yet")
            return
        }
        // Force a fresh attempt even if one looks stuck in "pending":
        // bumping the generation makes the old attempt's callbacks no-ops,
        // and adBlockerInstallOutstanding prevents a duplicate install().
        adBlockerInFlight = false
        ClintExtensions.beginAdBlockerTiming("manual retry from extensions screen")
        ensureBuiltInAdBlocker(attempt = 0)
    }

    private fun describeError(error: Throwable?): String {
        if (error == null) return "unknown error (null)"
        val code = (error as? WebExtension.InstallException)?.code
        val base = "${error.javaClass.name}: ${error.message ?: "(no message)"}"
        return if (code != null) "$base (InstallException code=$code)" else base
    }

    private fun ensureBuiltInAdBlocker(attempt: Int = 0, waited: Int = 0) {
        runCatching { ensureBuiltInAdBlockerInner(attempt, waited) }.onFailure { error ->
            adBlockerInFlight = false
            Log.e(TAG, "uBlock registration crashed synchronously", error)
            runCatching {
                ClintExtensions.recordCallbackFailure("ensureBuiltInAdBlocker", error)
                ClintExtensions.setAdBlockerStatus(
                    "failed",
                    "uBlock registration threw synchronously — ${describeError(error)}"
                )
            }
        }
    }

    private fun ensureBuiltInAdBlockerInner(attempt: Int = 0, waited: Int = 0) {
        if (adBlockerInFlight) return
        if (!isReady) {
            // Round 13 (device timing log 2026-12-17 23:14): installing
            // immediately on wizard completion hung forever — list() saw
            // 0 extensions, controller.install(FROM_FILE) never called
            // back, 45s watchdog failed, retries waited on the dead call.
            // The wizard-tap install that worked (test11) ran long after
            // runtime init, with clint-ext already registered. Gate on
            // the same condition: markReady() fires from the clint-ext
            // ensureBuiltIn callback (8s fallback), i.e. Gecko's
            // extension subsystem is actually up before we install.
            tlog("waiting for Gecko runtime ready (clint-ext registered) before install")
            ClintExtensions.setAdBlockerStatus(
                "pending",
                "Installing bundled uBlock Origin ${PinnedUblockConfig.VERSION} " +
                    "— step: waiting for Gecko runtime ready"
            )
            whenReady { main.post { runCatching { ensureBuiltInAdBlocker(attempt, waited) } } }
            return
        }
        adBlockerInFlight = true
        val generation = ++adBlockerGeneration
        val controller = runtime.webExtensionController
        fun stepStatus(step: String) {
            if (generation != adBlockerGeneration) return
            tlog("attempt ${attempt + 1}/3 step: $step")
            ClintExtensions.setAdBlockerStatus(
                "pending",
                "Installing bundled uBlock Origin ${PinnedUblockConfig.VERSION} " +
                    "(attempt ${attempt + 1}/3) — step: $step"
            )
        }
        stepStatus("checking installed extensions")

        fun fail(detail: String, error: Throwable? = null) {
            if (generation != adBlockerGeneration) return
            adBlockerInFlight = false
            val full = if (error != null) "$detail — ${describeError(error)}" else detail
            tlog("FAILED attempt ${attempt + 1}/3: $full")
            Log.e(TAG, "Built-in uBlock Origin failed: $full", error)
            if (attempt < 2) {
                val delayMs = 3000L * (attempt + 1)
                ClintExtensions.setAdBlockerStatus(
                    "failed", "$full (auto-retry ${attempt + 2}/3 in ${delayMs / 1000}s)"
                )
                main.postDelayed({ ensureBuiltInAdBlocker(attempt = attempt + 1) }, delayMs)
            } else {
                ClintExtensions.setAdBlockerStatus("failed", full)
            }
            runCatching { ClintExtensions.refresh() }
        }

        // Watchdog: a hung install (e.g. stuck behind a permission prompt)
        // must surface as a visible failure and auto-retry, not sit in
        // "pending" forever (user screenshot 2026-12-17: attempt 1 stuck).
        main.postDelayed({
            if (generation == adBlockerGeneration && adBlockerInFlight) {
                fail("uBlock install did not finish within 180s (attempt ${attempt + 1}/3)")
            }
        }, 180_000L)

        fun finishOk(extension: WebExtension, detail: String) {
            tlog("READY: $detail")
            adBlockerInFlight = false
            runCatching { UnsignedExtensionStore.forget(appContext, ADBLOCK_ID) }
            ClintExtensions.setAdBlockerStatus("ok", detail)
            Log.i(TAG, "Bundled uBlock Origin ${extension.metaData.version} is ready: $detail")
            ClintExtensions.refresh()
        }

        // Factory-default filter lists, first install only. uBlock's own
        // first-launch defaults enable the whole "uBlock filters" group,
        // whose cosmetic rules hide the 7mm player (user-verified
        // 2026-12-16), so seed PinnedUblockConfig.DEFAULT_FILTER_LISTS
        // (group excluded) into uBlock storage via the clint-ext experiment
        // API, restart uBlock so it reloads the selection, then read the
        // selection back. Only runs while seed state is "pending" (set on
        // fresh install); existing installs are marked "done" untouched, so
        // user-changed lists are never overwritten.
        // Restart uBlock (disable+enable) and ALWAYS end enabled: any
        // failure after disable() must still attempt enable(), otherwise
        // the extension stays user-disabled forever (2026-12-20 test21:
        // disable-first seeding errored while stopped and never
        // re-enabled). onDone receives the extension object to report.
        fun restartUblock(extension: WebExtension, label: String, onDone: (WebExtension) -> Unit) {
            tlog("$label restart: disable()")
            controller.disable(extension, WebExtensionController.EnableSource.USER).accept(
                { disabled -> runCatching {
                    if (generation != adBlockerGeneration) return@accept
                    val stopped = disabled ?: extension
                    tlog("$label restart: enable()")
                    controller.enable(stopped, WebExtensionController.EnableSource.USER).accept(
                        { enabled -> runCatching {
                            if (generation != adBlockerGeneration) return@accept
                            tlog("$label restart: enable callback enabled=${enabled?.metaData?.enabled}")
                            onDone(enabled ?: stopped)
                        }.onFailure { e -> fail("$label restart enable callback crashed", e) } },
                        { e -> fail("Could not re-enable uBlock after $label", e) }
                    )
                }.onFailure { e -> fail("$label restart disable callback crashed", e) } },
                { e ->
                    // Disable itself failed: uBlock is still running, which
                    // is a safe state; proceed so seeding still completes
                    // on next app launch via cachedManagedStorage.
                    tlog("$label restart: disable failed (${describeError(e)}), continuing enabled")
                    if (generation == adBlockerGeneration) onDone(extension)
                }
            )
        }

        fun seedAndRestart(extension: WebExtension, seedAttempt: Int, waited: Int = 0) {
            if (generation != adBlockerGeneration) return
            stepStatus("seeding default filter lists (uBlock filters group off, seed attempt ${seedAttempt + 1})")
            // Seed WHILE RUNNING, but only after uBlock's first-launch
            // default selection has materialized in storage
            // (2026-12-20 root cause, uBlock 1.75 js/storage.js
            // loadSelectedFilterLists): on first launch storage has no
            // selectedFilterLists, so uBlock asynchronously auto-selects
            // its defaults (uBlock filters group ON) and saves them.
            // Seeding before that save lands loses the race -- the
            // pending default save overwrites the seed, and an immediate
            // read-back still shows the seed, so verification passed
            // while the group stayed checked. Disable-first (test21)
            // was worse: WebExtensionPolicy.getByID returns null for a
            // disabled extension, so the seed RPC errored while stopped
            // and the error path never re-enabled uBlock.
            // Fix: poll until the default selection exists, then write
            // the seed plus cachedManagedStorage adminSettings (parent.js;
            // uBlock's restoreAdminSettings re-applies it on the restart
            // below, then self-wipes the cache), restart, and verify
            // after a delay so a late overwrite is caught and retried.
            seedUblockRpc(write = false) { probe -> runCatching {
                if (generation != adBlockerGeneration) return@seedUblockRpc
                val current = probe?.optJSONArray("after")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }
                }
                tlog("seed probe: selected=$current waited=${waited}s")
                if (current == null && waited < 30) {
                    main.postDelayed({ seedAndRestart(extension, seedAttempt, waited + 1) }, 1000L)
                    return@seedUblockRpc
                }
                if (current == PinnedUblockConfig.DEFAULT_FILTER_LISTS) {
                    setUblockSeedState("done")
                    setUblockChnMergeDone()
                    finishOk(
                        extension,
                        "uBlock Origin ${extension.metaData.version} registered; " +
                            "default filter lists already seeded (uBlock filters group off)"
                    )
                    return@seedUblockRpc
                }
                tlog("seed RPC write call (uBlock running, defaults materialized=$current)")
                seedUblockRpc(write = true) { res -> runCatching {
                    tlog("seed RPC write reply: error=${res?.optString("error")} after=${res?.optJSONArray("after")}")
                    if (generation != adBlockerGeneration) return@seedUblockRpc
                    val error = res?.optString("error")?.takeIf { it.isNotEmpty() }
                    val after = res?.optJSONArray("after")?.let { array ->
                        (0 until array.length()).map { array.optString(it) }
                    }
                    if (res == null || error != null || after != PinnedUblockConfig.DEFAULT_FILTER_LISTS) {
                        fail(
                            "Filter-list seeding failed (error=${error ?: "no reply"}, " +
                                "selected=$after); uBlock keeps running with its own " +
                                "defaults, seeding retries next launch"
                        )
                        return@seedUblockRpc
                    }
                    restartUblock(extension, "seed") { restarted ->
                        // Delayed verify: give the restarted uBlock time to
                        // run restoreAdminSettings/loadSelectedFilterLists
                        // (and any late first-launch save a chance to land)
                        // before judging whether the seed stuck.
                        main.postDelayed({
                            if (generation != adBlockerGeneration) return@postDelayed
                            seedUblockRpc(write = false) { verify -> runCatching {
                                tlog("seed RPC verify reply: after=${verify?.optJSONArray("after")}")
                                if (generation != adBlockerGeneration) return@seedUblockRpc
                                val now = verify?.optJSONArray("after")?.let { array ->
                                    (0 until array.length()).map { array.optString(it) }
                                }
                                when {
                                    now == PinnedUblockConfig.DEFAULT_FILTER_LISTS -> {
                                        setUblockSeedState("done")
                                        setUblockChnMergeDone()
                                        finishOk(
                                            restarted,
                                            "uBlock Origin ${restarted.metaData.version} registered; " +
                                                "default filter lists seeded " +
                                                "(${PinnedUblockConfig.DEFAULT_FILTER_LISTS.joinToString(", ")}; " +
                                                "uBlock filters group off)"
                                        )
                                    }
                                    seedAttempt < 2 -> seedAndRestart(restarted, seedAttempt + 1)
                                    else -> fail(
                                        "Seeded filter-list selection did not stick " +
                                            "(selected=$now); uBlock left enabled, retries next launch"
                                    )
                                }
                            }.onFailure { e -> fail("seed verify callback crashed", e) } }
                        }, 3000L)
                    }
                }.onFailure { e -> fail("seed callback crashed", e) } }
            }.onFailure { e -> fail("seed probe callback crashed", e) } }
        }

        // One-time append-only CHN-0 addition for installs seeded before
        // AdGuard Chinese joined the factory defaults (user order
        // 2026-12-17: without it many Chinese-site ads survive). Merge
        // only appends; the user's other list choices are untouched.
        // Failure is logged and retried next launch, never blocks READY.
        // Same order as seeding: write while running (disable-first broke
        // the RPC and left uBlock disabled, test21), restart after.
        fun mergeChnAndRestart(extension: WebExtension) {
            stepStatus("adding AdGuard Chinese (CHN-0) to filter lists (one-time)")
            tlog("CHN-0 merge RPC write call (uBlock running)")
            seedUblockRpc(
                write = true,
                merge = true,
                lists = listOf(PinnedUblockConfig.CHN_LIST_ID)
            ) { res -> runCatching {
                tlog("CHN-0 merge RPC reply: error=${res?.optString("error")} after=${res?.optJSONArray("after")}")
                if (generation != adBlockerGeneration) return@seedUblockRpc
                val error = res?.optString("error")?.takeIf { it.isNotEmpty() }
                val after = res?.optJSONArray("after")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }
                }
                val merged = res != null && error == null &&
                    after != null && PinnedUblockConfig.CHN_LIST_ID in after
                if (!merged) {
                    // Nothing written (or write failed): uBlock is still
                    // enabled with the user's lists; retry next launch.
                    tlog("CHN-0 merge failed (error=${error ?: "no reply"}); retries next launch")
                    finishOk(
                        extension,
                        "uBlock Origin ${extension.metaData.version} registered and listed"
                    )
                    return@seedUblockRpc
                }
                restartUblock(extension, "CHN-0 merge") { restarted ->
                    setUblockChnMergeDone()
                    finishOk(
                        restarted,
                        "uBlock Origin ${restarted.metaData.version} registered; " +
                            "AdGuard Chinese (CHN-0) added to filter lists"
                    )
                }
            }.onFailure { e -> fail("CHN-0 merge callback crashed", e) } }
        }

        // Final enforcement (2026-12-20): guard-read selectedFilterLists
        // every 5s; whenever a "uBlock filters" group key is present,
        // strip it (pending installs get the full factory selection),
        // restart uBlock (always ending enabled), and keep guarding.
        // Done only after 3 consecutive clean reads 5s apart, so a late
        // in-memory write-back cannot silently resurrect the group.
        fun enforceFiltersGroupOff(extension: WebExtension, restarts: Int = 0, cleanReads: Int = 0, waited: Int = 0) {
            if (generation != adBlockerGeneration) return
            stepStatus("checking uBlock filters group is off (guard read ${cleanReads + 1}/3)")
            seedUblockRpc(write = false) { probe -> runCatching {
                if (generation != adBlockerGeneration) return@seedUblockRpc
                val current = probe?.optJSONArray("after")?.let { array ->
                    (0 until array.length()).map { array.optString(it) }
                }
                val groupOn = current?.filter { it in PinnedUblockConfig.FILTERS_GROUP_KEYS }.orEmpty()
                val strictOff = probe?.optString("switches")
                    ?.contains("no-strict-blocking: * true") == true
                tlog("filters guard: selected=$current groupOn=$groupOn strictOff=$strictOff clean=$cleanReads restarts=$restarts")
                when {
                    current == null && waited < 30 ->
                        main.postDelayed({ enforceFiltersGroupOff(extension, restarts, 0, waited + 1) }, 1000L)
                    groupOn.isEmpty() && strictOff && current != null && cleanReads >= 2 -> {
                        setUblockStripDone()
                        if (ublockSeedState() == "pending") setUblockSeedState("done")
                        setUblockChnMergeDone()
                        finishOk(
                            extension,
                            "uBlock Origin ${extension.metaData.version} registered; " +
                                "uBlock filters group verified OFF (selected=$current)"
                        )
                    }
                    groupOn.isEmpty() && strictOff && current != null ->
                        main.postDelayed({ enforceFiltersGroupOff(extension, restarts, cleanReads + 1, waited) }, 5000L)
                    restarts >= 4 -> fail(
                        "uBlock filters group keeps reappearing (selected=$current); " +
                            "uBlock left enabled, guard retries next launch"
                    )
                    else -> {
                        val pending = ublockSeedState() == "pending"
                        tlog("filters guard: ${if (pending) "seeding factory lists" else "stripping group $groupOn"}")
                        seedUblockRpc(
                            write = true,
                            strip = !pending,
                            lists = if (pending) PinnedUblockConfig.DEFAULT_FILTER_LISTS
                                    else PinnedUblockConfig.FILTERS_GROUP_KEYS
                        ) { res -> runCatching {
                            if (generation != adBlockerGeneration) return@seedUblockRpc
                            val error = res?.optString("error")?.takeIf { it.isNotEmpty() }
                            tlog("filters guard write reply: error=$error after=${res?.optJSONArray("after")}")
                            if (res == null || error != null) {
                                main.postDelayed({ enforceFiltersGroupOff(extension, restarts + 1, 0, waited) }, 3000L)
                            } else {
                                restartUblock(extension, "filters guard") { restarted ->
                                    main.postDelayed(
                                        { enforceFiltersGroupOff(restarted, restarts + 1, 0, waited) },
                                        5000L
                                    )
                                }
                            }
                        }.onFailure { e -> fail("filters guard write callback crashed", e) } }
                    }
                }
            }.onFailure { e -> fail("filters guard probe callback crashed", e) } }
        }

        fun maybeSeedFilterLists(extension: WebExtension) {
            when {
                !ublockStripDone() -> enforceFiltersGroupOff(extension)
                ublockSeedState() == "pending" -> seedAndRestart(extension, 0)
                !ublockChnMergeDone() -> mergeChnAndRestart(extension)
                else -> finishOk(
                    extension,
                    "uBlock Origin ${extension.metaData.version} registered and listed"
                )
            }
        }

        fun verifyListed(extension: WebExtension) {
            stepStatus("verifying uBlock is listed")
            controller.list().accept(
                { list -> runCatching {
                    if (generation != adBlockerGeneration) return@accept
                    val ids = list.orEmpty().map { it.id }
                    if (ADBLOCK_ID in ids) {
                        maybeSeedFilterLists(extension)
                    } else {
                        fail("uBlock registration succeeded but controller.list() has no $ADBLOCK_ID (listed: $ids)")
                    }
                }.onFailure { error -> fail("verifyListed callback crashed", error) } },
                { error -> fail("controller.list() verification failed", error) }
            )
        }

        fun reportEnabledInner(extension: WebExtension) {
            if (generation != adBlockerGeneration) return
            if (!extension.metaData.enabled) {
                fail(
                    "Bundled uBlock Origin remains disabled " +
                        "(disabledFlags=${extension.metaData.disabledFlags})"
                )
                return
            }
            verifyListed(extension)
        }

        fun reportEnabled(extension: WebExtension) {
            runCatching { reportEnabledInner(extension) }
                .onFailure { error -> fail("reportEnabled crashed", error) }
        }

        // GeckoView built-in registration rejects extensions whose manifest
        // carries "default_locale" (Mozilla bug 1764929: ensureBuiltIn fails
        // with "Error: Extension is invalid"; confirmed on device with
        // GeckoView 162). uBlock Origin's official manifest has that key, so
        // install the official signed XPI through the normal install path
        // instead, where default_locale is legal. List first so restarts do
        // not reinstall over the user's settings.
        fun installStagedXpi(staged: java.io.File) {
            if (generation != adBlockerGeneration) return
            stepStatus("installing signed XPI")
            adBlockerInstallOutstanding = true
            runCatching {
                // FROM_FILE, matching ClintExtensions.installFromFile (the
                // proven local-file path). MANAGER is for https downloads
                // (setup wizard / AMO); with a file:// URI its install()
                // never called back on device (2026-12-17, test10 stuck
                // at "waiting for previous install() to return").
                controller.install(
                    android.net.Uri.fromFile(staged).toString(),
                    WebExtensionController.INSTALLATION_METHOD_FROM_FILE
                ).accept(
                    { ext -> adBlockerInstallOutstanding = false; tlog("controller.install() callback id=${ext?.id} enabled=${ext?.metaData?.enabled}"); runCatching {
                        if (generation != adBlockerGeneration) return@accept
                        if (ext == null || ext.id != ADBLOCK_ID ||
                            ext.metaData.version != PinnedUblockConfig.VERSION
                        ) {
                            fail(
                                "XPI install returned unexpected extension: " +
                                    "id=${ext?.id} version=${ext?.metaData?.version} " +
                                    "(expected $ADBLOCK_ID ${PinnedUblockConfig.VERSION})"
                            )
                            return@accept
                        }
                        if (ext.metaData.enabled) {
                            reportEnabled(ext)
                        } else {
                            stepStatus("enabling uBlock")
                            controller.enable(ext, WebExtensionController.EnableSource.USER).accept(
                                { enabled -> reportEnabled(enabled ?: ext) },
                                { error -> fail("Could not enable bundled uBlock Origin (USER)", error) }
                            )
                        }
                    }.onFailure { error -> fail("install callback crashed", error) } },
                    { error -> adBlockerInstallOutstanding = false; tlog("controller.install() error callback: ${describeError(error)}"); fail("install(bundled uBlock Origin XPI) failed", error) }
                )
            }.onFailure { error -> adBlockerInstallOutstanding = false; fail("install(bundled uBlock Origin XPI) threw synchronously", error) }
        }


        fun installBundledXpi() {
            if (generation != adBlockerGeneration) return
            stepStatus("staging XPI from assets")
            // Stage the 4.6MB XPI off the main thread; install back on main.
            io.execute {
                val staged = runCatching {
                    val target = java.io.File(
                        appContext.filesDir,
                        "ublock-origin-${PinnedUblockConfig.VERSION}.xpi"
                    )
                    appContext.assets.open(ADBLOCK_XPI_ASSET).use { input ->
                        target.outputStream().use { output -> input.copyTo(output) }
                    }
                    target
                }.getOrElse { error ->
                    main.post { fail("Could not stage bundled uBlock Origin XPI from assets", error) }
                    return@execute
                }
                tlog("XPI staged (${staged.length()} bytes)")
                main.post {
                    if (generation != adBlockerGeneration) return@post
                    installStagedXpi(staged)
                }
            }
        }

        runCatching {
            tlog("controller.list() call (before install)")
            controller.list().accept(
                { list -> runCatching {
                    tlog("controller.list() callback: ${list.orEmpty().size} extensions, uBlock present=${list.orEmpty().any { it.id == ADBLOCK_ID }}")
                    if (generation != adBlockerGeneration) return@accept
                    val existing = list.orEmpty().firstOrNull { it.id == ADBLOCK_ID }
                    when {
                        existing == null -> {
                            if (adBlockerInstallOutstanding) {
                                // Previous attempt's install() still has not
                                // called back: wait and re-check the list
                                // instead of installing the same XPI twice.
                                if (waited >= 6) {
                                    // Waited 60s+: that install is dead.
                                    // Clear the flag so fail()'s auto-retry
                                    // actually installs again instead of
                                    // waiting forever (test10 dead-end).
                                    // If the old install ever does land,
                                    // the retry sees it in list() and
                                    // takes the existing-install path.
                                    adBlockerInstallOutstanding = false
                                    fail("previous install() never returned (waited 60s+), reinstalling")
                                    return@accept
                                }
                                stepStatus("waiting for previous install() to return (${waited + 1}/6)")
                                adBlockerInFlight = false
                                main.postDelayed({ ensureBuiltInAdBlocker(attempt, waited + 1) }, 10_000L)
                                return@accept
                            }
                            // Fresh install: seed factory filter lists once
                            // uBlock is up (see seedAndRestart).
                            setUblockSeedState("pending")
                            installBundledXpi()
                        }
                        else -> {
                            // Pre-existing install with no seed state predates
                            // seeding: never touch its filter lists. A
                            // "pending" state (seed failed last launch) is
                            // retried in maybeSeedFilterLists.
                            if (ublockSeedState() == null) setUblockSeedState("done")
                            if (existing.metaData.enabled) {
                                reportEnabled(existing)
                            } else {
                                stepStatus("enabling uBlock")
                                controller.enable(
                                    existing, WebExtensionController.EnableSource.USER
                                ).accept(
                                    { enabled -> reportEnabled(enabled ?: existing) },
                                    { error -> fail("Could not enable bundled uBlock Origin (USER)", error) }
                                )
                            }
                        }
                    }
                }.onFailure { error -> fail("list-before-install callback crashed", error) } },
                { error -> fail("controller.list() before uBlock install failed", error) }
            )
        }.onFailure { error -> fail("uBlock registration threw synchronously", error) }
    }

    private val backgroundDelegate = object : WebExtension.MessageDelegate {
        override fun onConnect(port: WebExtension.Port) {
            bgPort = port
            port.setDelegate(object : WebExtension.PortDelegate {
                override fun onPortMessage(message: Any, port: WebExtension.Port) {
                    (message as? JSONObject)?.let { onBackgroundPortMessage(it) }
                }

                override fun onDisconnect(port: WebExtension.Port) {
                    if (bgPort !== port) return
                    bgPort = null
                    bundleInFlight = false
                    flushSyncWaiters()
                }
            })
        }

        override fun onMessage(nativeApp: String, message: Any, sender: WebExtension.MessageSender): GeckoResult<Any>? {
            if (nativeApp != BG_APP) return null
            val msg = message as? JSONObject ?: return null
            return when (msg.optString("k")) {
                "home" -> handleHomepageMessage(msg, sender)
                "obs" -> {
                    handleObservation(msg)
                    null
                }
                "tab" -> {
                    onTabInfo(msg.optString("n"), msg.optInt("tabId", -1), msg.optString("storeId"))
                    null
                }
                else -> null
            }
        }
    }

    private fun handleHomepageMessage(msg: JSONObject, sender: WebExtension.MessageSender): GeckoResult<Any> {
        val senderUrl = runCatching { sender.url }.getOrNull()
        val topLevel = runCatching { sender.isTopLevel }.getOrDefault(false)
        val session = runCatching { sender.session }.getOrNull()
        val view = viewFor(session)
        var accepted = false
        if (topLevel && isHomepageExtensionUrl(senderUrl) && view != null &&
            view.session === session && view.url == CLINT_HOME_URL && view.isHomepageExtensionPage
        ) {
            val action = msg.optString("action")
            val query = if (msg.has("query")) msg.opt("query") as? String else null
            val queryAction = action == "search"
            val validPayload = if (queryAction) {
                query != null && query.length <= 256 && query.none { it.code < 0x20 || it.code == 0x7f }
            } else !msg.has("query")
            if (validPayload && action in setOf("search", "bookmarks", "history", "downloads", "extensions", "sales_rankings", "new_releases")) {
                accepted = view.webViewClient?.handleHomepageAction(view, action, query) == true
            }
            if (action == "ao3_data" || action == "ao3_remove") {
                val ctx = view.context
                if (action == "ao3_remove") {
                    val kind = msg.optString("kind")
                    val workId = msg.optString("workId")
                    if (kind in setOf("recent", "library") && workId.isNotEmpty() && workId.length <= 32) {
                        com.jhaiian.clint.browser.menu.Ao3Store.remove(ctx, kind, workId)
                    }
                }
                val exts = JSONArray()
                for (info in ClintExtensions.extensions) {
                    exts.put(JSONObject().put("id", info.id).put("name", info.name)
                        .put("version", info.version).put("enabled", info.enabled)
                        .put("status", info.status.name))
                }
                val data = com.jhaiian.clint.browser.menu.Ao3Store.data(ctx)
                    .put("extensions", exts)
                    .put("adblocker", JSONObject()
                        .put("state", ClintExtensions.adBlockerStatus.state)
                        .put("detail", ClintExtensions.adBlockerStatus.detail))
                return GeckoResult.fromValue(JSONObject().put("ok", true).put("data", data))
            }
        }
        return GeckoResult.fromValue(JSONObject().put("ok", accepted))
    }

    private fun onBackgroundPortMessage(msg: JSONObject) {
        when (msg.optString("k")) {
            "ready" -> {
                pushConfig()
                pushBundle()
                flushUnsignedQueue()
                flushSeedQueue()
                ClintExtensions.onBridgeReady()
            }
            "unsignedRes", "syncOk", "cookiesRes", "ckRes", "homeFetchRes", "seedUblockRes" ->
                rpc.resolve(msg.optInt("id"), msg)
            "bundleOk" -> {
                if (msg.optInt("seq") >= synchronized(this) { bundleSeq }) {
                    bundleInFlight = false
                    flushSyncWaiters()
                }
                markReady()
            }
        }
    }

    private fun postToBackground(msg: JSONObject) {
        main.post { bgPort?.postMessage(msg) }
    }

    fun registerView(view: ClintWebView) {
        views[view.session] = WeakReference(view)
        ClintExtensions.onSessionCreated(view.session)
        extension?.let { view.attachExtension(it) }
    }

    fun unregisterView(view: ClintWebView) {
        views.remove(view.session)
        tabByExt.entries.removeAll { it.value.get() === view || it.value.get() == null }
        pendingNonces.entries.removeAll { it.value.get() === view || it.value.get() == null }
    }

    fun setForeground(view: ClintWebView) {
        if (foregroundView?.get() !== view) foregroundView = WeakReference(view)
    }

    fun onAppForeground() {
        startedActivities++
        if (startedActivities != 1) return
        main.removeCallbacks(backgroundImageTrim)
        if (foregroundRespawns > MAX_FOREGROUND_RESPAWNS) foregroundRespawns = MAX_FOREGROUND_RESPAWNS
        scheduleExtensionRespawn()
    }

    fun onAppBackground() {
        startedActivities = (startedActivities - 1).coerceAtLeast(0)
        if (startedActivities == 0) main.removeCallbacks(extensionRespawn)
    }

    private val extensionProcessDelegate = object : WebExtensionController.ExtensionProcessDelegate {
        override fun onDisabledProcessSpawning() {
            val now = SystemClock.elapsedRealtime()
            extensionSpawningDisabled = true
            spawningDisabledAt = now
            spawningDisabledInForeground = startedActivities > 0
            if (spawningDisabledInForeground) {
                if (now - lastExtensionRespawnAt > EXTENSION_STABLE_MS) foregroundRespawns = 0
                foregroundRespawns++
            }
            runCatching { scheduleExtensionRespawn() }
        }
    }

    private fun scheduleExtensionRespawn() {
        if (!extensionSpawningDisabled || startedActivities == 0) return
        main.removeCallbacks(extensionRespawn)
        if (!spawningDisabledInForeground) {
            main.post(extensionRespawn)
            return
        }
        if (foregroundRespawns > MAX_FOREGROUND_RESPAWNS) return
        val backoff = EXTENSION_RESPAWN_COOLDOWN_MS shl (foregroundRespawns - 1).coerceAtLeast(0)
        val wait = spawningDisabledAt + backoff - SystemClock.elapsedRealtime()
        main.postDelayed(extensionRespawn, wait.coerceAtLeast(0L))
    }

    private fun respawnExtensionProcess() {
        if (!extensionSpawningDisabled || startedActivities == 0 || runtimeRef == null) return
        extensionSpawningDisabled = false
        lastExtensionRespawnAt = SystemClock.elapsedRealtime()
        runCatching { runtime.webExtensionController.enableExtensionProcessSpawning() }
    }

    fun clearForeground(view: ClintWebView) {
        if (foregroundView?.get() === view) foregroundView = null
    }

    private fun <V : Any> ConcurrentHashMap<String, V>.capAt(limit: Int) {
        var excess = size - limit
        if (excess <= 0) return
        val iter = keys.iterator()
        while (excess > 0 && iter.hasNext()) {
            remove(iter.next())
            excess--
        }
    }

    fun trimMemory(level: Int) {
        if (runtimeRef == null) return
        if (level >= TRIM_MEMORY_BACKGROUND_LEVEL) runtimeJs = null
        when {
            level >= TRIM_MEMORY_MODERATE_LEVEL || level == RUNNING_CRITICAL -> clearImageCache()
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && level >= TRIM_MEMORY_BACKGROUND_LEVEL -> {
                main.removeCallbacks(backgroundImageTrim)
                main.postDelayed(backgroundImageTrim, BACKGROUND_IMAGE_TRIM_DELAY_MS)
            }
        }
    }

    private fun clearImageCache() {
        val rt = runtimeRef ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastTrimAt < TRIM_DEBOUNCE_MS) return
        lastTrimAt = now
        ignoreErrors { rt.storageController.clearData(StorageController.ClearFlags.IMAGE_CACHE) }
    }

    fun viewFor(session: GeckoSession?): ClintWebView? = session?.let { views[it]?.get() }

    fun noteNonce(nonce: String, view: ClintWebView) {
        val tab = pendingTabs.remove(nonce)
        if (tab != null) {
            bindTab(tab.first, tab.second, view)
        } else {
            pendingNonces[nonce] = WeakReference(view)
            pendingNonces.capAt(MAX_PENDING_BINDINGS)
        }
    }

    private fun onTabInfo(nonce: String, tabId: Int, storeId: String) {
        val view = pendingNonces.remove(nonce)?.get()
        if (view != null) {
            bindTab(tabId, storeId, view)
        } else {
            pendingTabs[nonce] = tabId to storeId
            pendingTabs.capAt(MAX_PENDING_BINDINGS)
        }
    }

    private fun bindTab(tabId: Int, storeId: String, view: ClintWebView) {
        if (tabId >= 0) {
            val queued = synchronized(queuedObservations) {
                tabByExt[tabId] = WeakReference(view)
                queuedObservations.remove(tabId)
            }
            queued?.forEach { handleObservation(it) }
        }
        if (storeId.isNotEmpty()) {
            view.cookieStoreId = storeId
            storeByProfile[view.profileId ?: ""] = storeId
        }
    }

    private fun viewForPage(pageUrl: String): ClintWebView? {
        if (pageUrl.isEmpty()) return null
        val matches = synchronized(views) {
            views.values.mapNotNull { ref -> ref.get()?.takeIf { it.url == pageUrl || it.rawUrl == pageUrl } }
        }
        val foreground = foregroundView?.get()
        return matches.firstOrNull { it === foreground } ?: matches.singleOrNull()
    }

    private fun siteOf(url: String?): String? =
        url?.toHttpUrlOrNull()?.let { it.topPrivateDomain() ?: it.host }

    private fun viewForSite(pageUrl: String): ClintWebView? {
        viewForPage(pageUrl)?.let { return it }
        val site = siteOf(pageUrl) ?: return null
        return foregroundView?.get()?.takeIf { siteOf(it.url) == site }
    }

    private fun resolveObservation(msg: JSONObject): ClintWebView? {
        val tabId = msg.optInt("tab", -1)
        if (tabId < 0) return viewForSite(msg.optString("page"))
        synchronized(queuedObservations) {
            tabByExt[tabId]?.get()?.let { return it }
            val queue = queuedObservations[tabId]
            if (queue != null) {
                if (queue.size < MAX_QUEUED_OBSERVATIONS) queue.add(msg)
                return null
            }
            if (queuedObservations.size >= MAX_QUEUED_OBSERVATION_TABS) {
                queuedObservations.remove(queuedObservations.keys.first())
            }
            queuedObservations[tabId] = mutableListOf(msg)
        }
        main.postDelayed({ releaseQueuedObservations(tabId) }, OBSERVATION_BIND_GRACE_MS)
        return null
    }

    private fun releaseQueuedObservations(tabId: Int) {
        val queued = synchronized(queuedObservations) { queuedObservations.remove(tabId) } ?: return
        io.execute {
            queued.forEach { msg ->
                ignoreErrors {
                    val view = tabByExt[tabId]?.get() ?: viewForPage(msg.optString("page"))
                    if (view != null) deliverObservation(view, msg)
                }
            }
        }
    }

    private fun deliverObservation(view: ClintWebView, msg: JSONObject) {
        val client = view.webViewClient ?: return
        val headers = LinkedHashMap<String, String>()
        msg.optJSONObject("h")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
        val request = ClintRequest.fromExtension(
            msg.optString("u"),
            msg.optString("mt", "GET"),
            msg.optString("t", "other"),
            headers,
            msg.optString("ct").takeIf { it.isNotBlank() }
        )
        val page = msg.optString("page").takeIf { it.isNotEmpty() && msg.optInt("tab", -1) >= 0 }
        client.onMediaObserved(request, page)
    }

    private fun handleObservation(msg: JSONObject) {
        io.execute {
            ignoreErrors { resolveObservation(msg)?.let { deliverObservation(it, msg) } }
        }
    }

    fun pushConfig() {
        val cfg = runCatching { configProvider?.invoke() }.getOrNull() ?: return
        postToBackground(JSONObject().put("k", "cfg").put("cfg", cfg))
    }

    fun setScript(id: String, code: String?, topOnly: Boolean = false) {
        val changed = synchronized(scripts) {
            if (code == null) scripts.remove(id) != null
            else {
                val prev = scripts[id]
                scripts[id] = ScriptEntry(code, topOnly)
                prev == null || prev.code != code || prev.topOnly != topOnly
            }
        }
        if (changed) scheduleBundle()
    }

    fun registerInterface(name: String, obj: Any) {
        val names = interfaceMethodNames.getOrPut(obj.javaClass) {
            obj.javaClass.methods.filter { it.isAnnotationPresent(JavascriptInterface::class.java) }.map { it.name }.distinct()
        }
        if (specs.put(name, names) != names) scheduleBundle()
    }

    fun bridgeMethod(type: Class<*>, name: String, arity: Int): Method? {
        val key = BridgeMethodKey(type, name, arity)
        bridgeMethods[key]?.let { return it }
        val method = type.methods.firstOrNull {
            it.name == name && it.parameterTypes.size == arity && it.isAnnotationPresent(JavascriptInterface::class.java)
        } ?: return null
        method.isAccessible = true
        bridgeMethods[key] = method
        return method
    }

    fun syncThen(action: () -> Unit) {
        val fired = AtomicBoolean(false)
        val run: () -> Unit = { if (fired.compareAndSet(false, true)) action() }
        if (synchronized(this) { bundleScheduled } || bundleInFlight) {
            synchronized(syncWaiters) { syncWaiters.add(run) }
            main.postDelayed({ run() }, SYNC_TIMEOUT_MS)
            return
        }
        val id = rpc.open(SYNC_TIMEOUT_MS) { main.post { run() } }
        main.post {
            val port = bgPort
            if (port == null) rpc.resolve(id, null)
            else port.postMessage(JSONObject().put("k", "sync").put("id", id))
        }
    }

    private fun flushSyncWaiters() {
        val list = synchronized(syncWaiters) { ArrayList(syncWaiters).also { syncWaiters.clear() } }
        list.forEach { task -> main.post { task() } }
    }

    fun scheduleBundle() {
        synchronized(this) {
            if (bundleScheduled) return
            bundleScheduled = true
        }
        main.postDelayed({
            synchronized(this) { bundleScheduled = false }
            pushBundle()
        }, 150)
    }

    private fun pushBundle() {
        if (bgPort == null) return
        io.execute {
            val code = runCatching { buildBundle() }.getOrNull() ?: return@execute
            val seq = synchronized(this) { ++bundleSeq }
            bundleInFlight = true
            postToBackground(JSONObject().put("k", "bundle").put("seq", seq).put("code", code))
        }
    }

    private fun loadRuntime(): String =
        runtimeJs ?: (
            appContext.assets.open("JavaScript/clint_runtime.js").bufferedReader().use { it.readText() } + "\n" +
                appContext.assets.open("JavaScript/readability.js").bufferedReader().use { it.readText() } + "\n" +
                appContext.assets.open("JavaScript/media_scanner.js").bufferedReader().use { it.readText() }
            ).also { runtimeJs = it }

    private fun buildBundle(): String {
        val cfg = JSONObject()
        val ifaces = JSONArray()
        for ((name, methods) in specs) {
            ifaces.put(JSONObject().put("n", name).put("m", JSONArray(methods)))
        }
        cfg.put("ifaces", ifaces)

        val dsx = JSONArray()
        ignoreErrors {
            SitePermissionManager.getAllByType(appContext, SitePermissionDatabase.TYPE_DATA_SAVER_EXCEPTION).forEach { dsx.put(it.first) }
        }
        DataSaverSiteException.overrideSite?.let { dsx.put(it) }
        cfg.put("dsx", dsx)
        colorFilter?.let { cfg.put("cfx", JSONObject(it.toString())) }

        val list = JSONArray()
        synchronized(scripts) {
            scripts.forEach { (_, e) -> list.put(JSONObject().put("c", e.code).put("top", e.topOnly)) }
        }
        cfg.put("scripts", list)

        val json = cfg.toString().replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return "(function(){var CFG=$json;\n${loadRuntime()}\n})();"
    }

    fun cookiesAsync(url: String, storeId: String?, callback: (String) -> Unit) {
        if (bgPort == null) {
            main.post { callback("") }
            return
        }
        val id = rpc.open(COOKIES_TIMEOUT_MS) { reply -> callback(reply?.optString("cookie") ?: "") }
        val msg = JSONObject().put("k", "cookies").put("id", id).put("url", url)
        if (!storeId.isNullOrEmpty()) msg.put("storeId", storeId)
        postToBackground(msg)
    }

    fun cookieOpAsync(op: String, url: String, storeId: String?, payload: JSONObject?, callback: (Any?) -> Unit) {
        if (bgPort == null) {
            main.post { callback(null) }
            return
        }
        val id = rpc.open(COOKIE_OP_TIMEOUT_MS) { reply -> callback(reply?.opt("res")?.takeIf { it !== JSONObject.NULL }) }
        val msg = JSONObject().put("k", "ck").put("id", id).put("op", op).put("url", url)
        if (!storeId.isNullOrEmpty()) msg.put("storeId", storeId)
        payload?.keys()?.forEach { key -> msg.put(key, payload.get(key)) }
        postToBackground(msg)
    }

    data class HomepageFetchResponse(val status: Int, val finalUrl: String, val contentType: String, val html: String)

    fun fetchHomepageHtmlBlocking(
        rawUrl: String,
        allowedRoot: String,
        allowRouHostFamily: Boolean = false,
        cookie: String = "",
        userAgent: String,
        maxBytes: Int,
        maxRedirects: Int = 5,
        timeoutMs: Long = 25000L
    ): HomepageFetchResponse {
        check(Looper.myLooper() != Looper.getMainLooper()) { "Gecko homepage fetch cannot block the main thread" }
        val url = rawUrl.toHttpUrlOrNull() ?: throw IOException("Invalid URL")
        val root = allowedRoot.trim().lowercase().removePrefix("www.")
        val host = url.host.lowercase()
        val allowedHost = (host == root || host.endsWith(".$root")) || (allowRouHostFamily &&
            (host == "rou.video" || host.endsWith(".rou.video") || Regex("^rouv[a-z][0-9]+\\.xyz$").matches(host)))
        if ((url.scheme != "https" && url.scheme != "http") || !allowedHost ||
            url.username.isNotEmpty() || url.password.isNotEmpty() ||
            (url.scheme == "https" && url.port != 443) || (url.scheme == "http" && url.port != 80)) {
            throw IOException("URL is outside the trusted homepage source")
        }
        if (root.isBlank() || root.length > 253 || !root.matches(Regex("[a-z0-9.-]+"))) {
            throw IOException("Invalid trusted homepage host")
        }
        if (cookie.length > 4096 || cookie.any { it == '\r' || it == '\n' || it.code == 0 }) {
            throw IOException("Invalid homepage request header")
        }
        if (userAgent.length > 512 || userAgent.any { it == '\r' || it == '\n' || it.code == 0 }) {
            throw IOException("Invalid homepage user agent")
        }

        val boundedTimeout = timeoutMs.coerceIn(1000L, 45000L)
        val latch = CountDownLatch(1)
        val requestIdRef = AtomicInteger(0)
        var reply: JSONObject? = null
        val id = rpc.open(boundedTimeout + 2500L) { response ->
            if (response == null) {
                val activeId = requestIdRef.get()
                if (activeId > 0) postToBackground(JSONObject().put("k", "homeFetchCancel").put("id", activeId))
            }
            reply = response
            latch.countDown()
        }
        requestIdRef.set(id)
        postToBackground(JSONObject()
            .put("k", "homeFetch")
            .put("id", id)
            .put("url", rawUrl)
            .put("root", root)
            .put("rou", allowRouHostFamily)
            .put("cookie", cookie)
            .put("userAgent", userAgent)
            .put("maxBytes", maxBytes.coerceIn(1024, 4 * 1024 * 1024))
            .put("maxRedirects", maxRedirects.coerceIn(0, 5))
            .put("timeoutMs", boundedTimeout))

        try {
            if (!latch.await(boundedTimeout + 3500L, TimeUnit.MILLISECONDS)) {
                postToBackground(JSONObject().put("k", "homeFetchCancel").put("id", id))
                rpc.resolve(id, null)
                throw SocketTimeoutException("Gecko fetch timed out")
            }
        } catch (e: InterruptedException) {
            postToBackground(JSONObject().put("k", "homeFetchCancel").put("id", id))
            rpc.resolve(id, null)
            Thread.currentThread().interrupt()
            throw e
        }
        val result = reply ?: throw SocketTimeoutException("Gecko fetch timed out")
        if (!result.optBoolean("ok")) {
            val error = result.optString("error", "network")
            if (error == "timeout") throw SocketTimeoutException("Gecko fetch timed out")
            throw IOException("Gecko fetch failed: $error")
        }
        val finalUrl = result.optString("url", rawUrl)
        val finalParsed = finalUrl.toHttpUrlOrNull()
        val finalHost = finalParsed?.host?.lowercase().orEmpty()
        val rouHostAllowed = allowRouHostFamily &&
            (finalHost == "rou.video" || finalHost.endsWith(".rou.video") ||
                Regex("^rouv[a-z][0-9]+\\.xyz$").matches(finalHost))
        val finalAllowed = finalParsed != null &&
            (finalHost == root || finalHost.endsWith(".$root") || rouHostAllowed) &&
            finalParsed.username.isEmpty() && finalParsed.password.isEmpty() &&
            ((finalParsed.scheme == "https" && finalParsed.port == 443) || (finalParsed.scheme == "http" && finalParsed.port == 80))
        if (!finalAllowed) throw IOException("Gecko fetch ended outside the trusted homepage source")
        return HomepageFetchResponse(
            result.optInt("status"), finalUrl, result.optString("contentType"), result.optString("html")
        )
    }

    fun allowScriptedFullscreen(action: () -> Unit) {
        val pref = "full-screen-api.allow-trusted-requests-only"
        val done = AtomicBoolean(false)
        val run = { if (done.compareAndSet(false, true)) action() }
        main.removeCallbacks(restoreFullscreenGate)
        runCatching {
            GeckoPreferenceController.setGeckoPref(pref, false, GeckoPreferenceController.PREF_BRANCH_USER)
                .accept({ main.post(run) }, { main.post(run) })
        }.onFailure { main.post(run) }
        main.postDelayed(run, 600)
        main.postDelayed(restoreFullscreenGate, 2000)
    }

    private val restoreFullscreenGate = Runnable {
        ignoreErrors { GeckoPreferenceController.clearGeckoUserPref("full-screen-api.allow-trusted-requests-only") }
    }

    fun installUnsignedAsync(path: String, callback: (JSONObject?) -> Unit) {
        main.post {
            val msg = JSONObject().put("k", "unsigned").put("path", path)
            val id = rpc.open(UNSIGNED_INSTALL_TIMEOUT_MS) { reply ->
                if (reply == null) unsignedQueue.remove(msg)
                callback(reply?.optJSONObject("res"))
            }
            msg.put("id", id)
            val port = bgPort
            if (port != null) port.postMessage(msg) else unsignedQueue.add(msg)
        }
    }

    private fun flushUnsignedQueue() {
        val port = bgPort ?: return
        val pending = ArrayList(unsignedQueue)
        unsignedQueue.clear()
        pending.forEach { port.postMessage(it) }
    }

    private fun ublockSeedState(): String? = runCatching {
        PreferenceManager.getDefaultSharedPreferences(appContext)
            .getString(PREF_UBLOCK_SEED_STATE, null)
    }.getOrNull()

    private fun setUblockSeedState(state: String) {
        runCatching {
            PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                .putString(PREF_UBLOCK_SEED_STATE, state)
                .commit()
        }
    }

    private fun ublockChnMergeDone(): Boolean = runCatching {
        PreferenceManager.getDefaultSharedPreferences(appContext)
            .getBoolean(PREF_UBLOCK_CHN_MERGE_DONE, false)
    }.getOrDefault(false)

    private fun setUblockChnMergeDone() {
        runCatching {
            PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                .putBoolean(PREF_UBLOCK_CHN_MERGE_DONE, true)
                .commit()
        }
    }

    private fun ublockStripDone(): Boolean = runCatching {
        PreferenceManager.getDefaultSharedPreferences(appContext)
            .getBoolean(PREF_UBLOCK_STRIP_DONE, false)
    }.getOrDefault(false)

    private fun setUblockStripDone() {
        runCatching {
            PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                .putBoolean(PREF_UBLOCK_STRIP_DONE, true)
                .commit()
        }
    }

    /** Ask clint-ext (privileged experiment API) to write/read the bundled
     * uBlock's selectedFilterLists in its storage.local. Queued until the
     * background port is up, like installUnsignedAsync. */
    private fun seedUblockRpc(
        write: Boolean,
        merge: Boolean = false,
        strip: Boolean = false,
        lists: List<String> = PinnedUblockConfig.DEFAULT_FILTER_LISTS,
        callback: (JSONObject?) -> Unit
    ) {
        main.post {
            val msg = JSONObject()
                .put("k", "seedUblock")
                .put("extId", ADBLOCK_ID)
                .put("lists", JSONArray(lists))
                .put("write", write)
                .put("merge", merge)
                .put("strip", strip)
            val id = rpc.open(SEED_RPC_TIMEOUT_MS) { reply ->
                if (reply == null) seedQueue.remove(msg)
                callback(reply?.optJSONObject("res"))
            }
            msg.put("id", id)
            val port = bgPort
            if (port != null) port.postMessage(msg) else seedQueue.add(msg)
        }
    }

    private fun flushSeedQueue() {
        val port = bgPort ?: return
        val pending = ArrayList(seedQueue)
        seedQueue.clear()
        pending.forEach { port.postMessage(it) }
    }

    fun cookieStoreFor(profileId: String?): String? = storeByProfile[profileId ?: ""]

    fun cookiesBlocking(url: String, profileId: String? = null): String {
        if (Looper.myLooper() == Looper.getMainLooper()) return ""
        val latch = CountDownLatch(1)
        var out = ""
        cookiesAsync(url, cookieStoreFor(profileId)) {
            out = it
            latch.countDown()
        }
        latch.await(3500, TimeUnit.MILLISECONDS)
        return out
    }

    fun clearAllData() {
        runtime.storageController.clearData(StorageController.ClearFlags.ALL)
    }

    fun isRuntimeReady(): Boolean = runtimeRef != null

    fun clearData(flags: Long, onDone: () -> Unit) {
        val started = runCatching {
            runtime.storageController.clearData(flags).accept({ onDone() }, { onDone() })
        }
        if (started.isFailure) onDone()
    }

    fun clearDataFromBaseDomain(baseDomain: String, flags: Long, onDone: () -> Unit) {
        val started = runCatching {
            runtime.storageController.clearDataFromBaseDomain(baseDomain, flags).accept({ onDone() }, { onDone() })
        }
        if (started.isFailure) onDone()
    }

    fun clearCache() {
        runtime.storageController.clearData(StorageController.ClearFlags.ALL_CACHES)
    }

    fun clearContextData(contextId: String) {
        runtime.storageController.clearDataForSessionContext(contextId)
    }

    fun setCookiePolicy(policy: String) {
        val behavior = when (policy) {
            PrivacyPrefs.COOKIE_POLICY_ALLOW_ALL -> ContentBlocking.CookieBehavior.ACCEPT_ALL
            PrivacyPrefs.COOKIE_POLICY_BLOCK_THIRD_PARTY -> ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY
            else -> ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS
        }
        val privateBehavior = if (behavior == ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY) {
            ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY
        } else {
            ContentBlocking.CookieBehavior.ACCEPT_FIRST_PARTY_AND_ISOLATE_OTHERS
        }
        ignoreErrors {
            runtime.settings.contentBlocking
                .setCookieBehavior(behavior)
                .setCookieBehaviorPrivateMode(privateBehavior)
        }
    }

    @Volatile
    var trackingProtectionLevel: String = PrivacyPrefs.DEFAULT_ETP_LEVEL
        private set

    val isTrackingProtectionEnabled: Boolean
        get() = trackingProtectionLevel != PrivacyPrefs.ETP_LEVEL_OFF

    fun blocksTrackingContent(isPrivate: Boolean): Boolean = when (trackingProtectionLevel) {
        PrivacyPrefs.ETP_LEVEL_STRICT -> true
        PrivacyPrefs.ETP_LEVEL_STANDARD -> isPrivate
        else -> false
    }

    fun applyTrackingProtection(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val level = PrivacyPrefs.etpLevel(prefs)
        val fingerprinting = prefs.getBoolean(
            PrivacyPrefs.FINGERPRINTING_PROTECTION,
            PrivacyPrefs.DEFAULT_FINGERPRINTING_PROTECTION
        )
        trackingProtectionLevel = level
        val categories = when (level) {
            PrivacyPrefs.ETP_LEVEL_STRICT -> ContentBlocking.AntiTracking.STRICT
            PrivacyPrefs.ETP_LEVEL_STANDARD -> ContentBlocking.AntiTracking.DEFAULT or ContentBlocking.AntiTracking.CRYPTOMINING
            else -> ContentBlocking.AntiTracking.NONE
        }
        val antiTracking = if (fingerprinting) {
            categories or ContentBlocking.AntiTracking.FINGERPRINTING
        } else {
            categories and ContentBlocking.AntiTracking.FINGERPRINTING.inv()
        }
        val etpLevel = when (level) {
            PrivacyPrefs.ETP_LEVEL_STRICT -> ContentBlocking.EtpLevel.STRICT
            PrivacyPrefs.ETP_LEVEL_STANDARD -> ContentBlocking.EtpLevel.DEFAULT
            else -> ContentBlocking.EtpLevel.NONE
        }
        val category = when (level) {
            PrivacyPrefs.ETP_LEVEL_STRICT -> ContentBlocking.EtpCategory.STRICT
            PrivacyPrefs.ETP_LEVEL_STANDARD -> ContentBlocking.EtpCategory.STANDARD
            else -> ContentBlocking.EtpCategory.CUSTOM
        }
        ignoreErrors {
            runtime.settings.contentBlocking
                .setEnhancedTrackingProtectionLevel(etpLevel)
                .setEnhancedTrackingProtectionCategory(category)
                .setAntiTracking(antiTracking)
                .setStrictSocialTrackingProtection(level == PrivacyPrefs.ETP_LEVEL_STRICT)
                .setEmailTrackerBlockingPrivateBrowsing(level != PrivacyPrefs.ETP_LEVEL_OFF)
        }
    }

    fun applyFontSize(context: Context) {
        val rt = runtimeRef ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val override = fontSizeOverride
        val auto = override == null && AccessibilityPrefs.autoFontSize(prefs)
        val percent = override ?: AccessibilityPrefs.fontSizePercent(prefs)
        ignoreErrors {
            rt.settings.setAutomaticFontSizeAdjustment(auto)
            if (!auto) rt.settings.setFontSizeFactor(percent / 100f)
        }
    }

    fun applyForceZoom(context: Context) {
        val rt = runtimeRef ?: return
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val enabled = AccessibilityPrefs.forceZoom(prefs)
        ignoreErrors { rt.settings.setForceUserScalableEnabled(enabled) }
    }

    @Volatile
    private var colorFilter: JSONObject? = null

    fun applyColorFilter(context: Context) {
        val prefs = PreferenceManager.getDefaultSharedPreferences(context)
        val mode = AccessibilityPrefs.colorFilter(prefs)
        val next = if (mode == AccessibilityPrefs.COLOR_FILTER_OFF) null else {
            JSONObject().put("m", mode).also {
                if (mode == AccessibilityPrefs.COLOR_FILTER_MONOCHROME) {
                    it.put("t", colorFilterTint(context, prefs))
                }
                if (AccessibilityPrefs.colorFilterKeepImages(prefs)) it.put("i", true)
            }
        }
        if (next?.toString() == colorFilter?.toString()) return
        colorFilter = next
        scheduleBundle()
        val message = next ?: JSONObject()
        synchronized(views) { views.values.toList() }.forEach { it.get()?.applyColorFilter(message) }
    }

    private fun colorFilterTint(context: Context, prefs: SharedPreferences): JSONArray {
        val theme = prefs[AppearancePrefs.THEME]
        val primary = runCatching {
            resolveThemeChrome(
                context,
                if (ThemeMode.isLight(theme)) "light" else "dark",
                prefs[AppearancePrefs.ACCENT],
                prefs[AppearancePrefs.INTENSITY]
            ).primary
        }.getOrDefault(0xFF3F6FD8.toInt())
        return JSONArray()
            .put(Color.red(primary) / 255.0)
            .put(Color.green(primary) / 255.0)
            .put(Color.blue(primary) / 255.0)
    }

    fun setDarkMode(mode: Int) {
        runtime.settings.preferredColorScheme = when (mode) {
            1 -> GeckoRuntimeSettings.COLOR_SCHEME_LIGHT
            2 -> GeckoRuntimeSettings.COLOR_SCHEME_DARK
            else -> GeckoRuntimeSettings.COLOR_SCHEME_SYSTEM
        }
    }
}
