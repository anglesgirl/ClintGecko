package com.jhaiian.clint.extensions

import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.jhaiian.clint.R
import com.jhaiian.clint.app.ClintApplication
import com.jhaiian.clint.parental.ParentalControls
import com.jhaiian.clint.parental.ParentalGateRequest
import com.jhaiian.clint.browser.MainActivity
import com.jhaiian.clint.browser.webview.ClintGecko
import com.jhaiian.clint.browser.webview.ClintWebView
import com.jhaiian.clint.util.get
import com.jhaiian.clint.util.ignoreErrors
import com.jhaiian.clint.util.set
import org.mozilla.geckoview.AllowOrDeny
import org.mozilla.geckoview.GeckoResult
import org.mozilla.geckoview.GeckoRuntime
import org.mozilla.geckoview.GeckoSession
import org.mozilla.geckoview.Image
import org.mozilla.geckoview.WebExtension
import org.mozilla.geckoview.WebExtension.InstallException.ErrorCodes
import org.mozilla.geckoview.WebExtensionController
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import androidx.preference.PreferenceManager
import com.jhaiian.clint.profiles.ActiveProfile
import java.io.File
import org.json.JSONObject

object ClintExtensions {

    const val BUILT_IN_ID = "clint@jhaiian.com"
    const val STORE_URL = "https://addons.mozilla.org/android/"
    private const val PINNED_PREF = "pinned_extensions"
    private const val BUTTON_PINNED_PREF = "extensions_button_pinned"
    private const val POPUP_APPROVAL_MS = 5000L
    private const val AUTO_UPDATE_INTERVAL_MS = 12L * 60 * 60 * 1000
    private const val AUTO_UPDATE_DELAY_MS = 15_000L

    internal lateinit var appContext: Context
        private set
    private var controller: WebExtensionController? = null
    private val main = Handler(Looper.getMainLooper())

    val extensions = mutableStateListOf<ExtensionInfo>()
    val icons = mutableStateMapOf<String, ImageBitmap>()
    val actionIcons = mutableStateMapOf<String, ImageBitmap>()

    var loaded by mutableStateOf(false)
        private set
    var pinnedIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var buttonPinned by mutableStateOf(false)
        private set
    var checkingAll by mutableStateOf(false)
        private set
    var autoUpdate by mutableStateOf(true)
        private set
    var autoUpdateWifiOnly by mutableStateOf(true)
        private set
    var busyIds by mutableStateOf<Set<String>>(emptySet())
        private set
    var modal by mutableStateOf<ExtensionModal?>(null)
        private set
    private var actionVersion by mutableIntStateOf(0)
    var installsInFlight by mutableIntStateOf(0)
        private set

    /** Visible diagnostic for the APK-bundled uBlock Origin registration.
     * state: "pending" | "ok" | "failed"; detail carries the raw error so a
     * failure is never silent. Persisted so it survives process death. */
    data class AdBlockerStatus(val state: String, val detail: String, val atMs: Long)

    var adBlockerStatus by mutableStateOf(AdBlockerStatus("pending", "", 0L))
        private set

    fun setAdBlockerStatus(state: String, detail: String) {
        val status = AdBlockerStatus(state, detail, System.currentTimeMillis())
        adBlockerStatus = status
        if (::appContext.isInitialized) {
            runCatching {
                PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                    .putString("adblocker_status_state", status.state)
                    .putString("adblocker_status_detail", status.detail)
                    .putLong("adblocker_status_at", status.atMs)
                    .commit()
            }
        }
    }

    /** Full-chain timing log for the bundled uBlock install (round 12,
     * user order 2026-12-17: log first, then decide how to fix the slow
     * install). One line per step with elapsed + delta, persisted so it
     * survives process death, shown on the status card with a copy button. */
    var adBlockerTimingLog by mutableStateOf("")
        private set
    private var timingStartMs = 0L
    private var timingLastMs = 0L

    @Synchronized
    fun beginAdBlockerTiming(origin: String) {
        timingStartMs = SystemClock.elapsedRealtime()
        timingLastMs = timingStartMs
        adBlockerTimingLog =
            "uBlock install timing ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}\n" +
                "+0.000s (Δ0.000s) begin: $origin"
        persistTimingLog()
        android.util.Log.i("ClintGecko", adBlockerTimingLog)
    }

    @Synchronized
    fun logAdBlockerTiming(step: String) {
        if (timingStartMs == 0L) {
            // Step arrived without a begin (e.g. wizard install raced the
            // background path): start the clock here rather than drop it.
            timingStartMs = SystemClock.elapsedRealtime()
            timingLastMs = timingStartMs
            adBlockerTimingLog =
                "uBlock install timing ${java.text.DateFormat.getDateTimeInstance().format(java.util.Date())}"
        }
        val now = SystemClock.elapsedRealtime()
        val line = "+%.3fs (Δ%.3fs) %s".format(
            (now - timingStartMs) / 1000.0,
            (now - timingLastMs) / 1000.0,
            step
        )
        timingLastMs = now
        adBlockerTimingLog = (adBlockerTimingLog + "\n" + line).takeLast(6000)
        persistTimingLog()
        android.util.Log.i("ClintGecko", line)
    }

    private fun persistTimingLog() {
        if (::appContext.isInitialized) {
            runCatching {
                PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                    .putString("adblocker_timing_log", adBlockerTimingLog)
                    .commit()
            }
        }
    }

    /** Last uncaught crash / guarded callback failure, persisted so it is
     * visible on the extensions screen even after a crash-on-open. */
    var lastCrash by mutableStateOf("")
        private set
    var lastCrashAtMs by mutableStateOf(0L)
        private set

    fun recordCallbackFailure(where: String, error: Throwable) {
        val sw = java.io.StringWriter()
        error.printStackTrace(java.io.PrintWriter(sw))
        val text = "[$where] ${error.javaClass.name}: ${error.message}\n" +
            sw.toString().lines().take(25).joinToString("\n")
        lastCrash = text
        lastCrashAtMs = System.currentTimeMillis()
        if (::appContext.isInitialized) {
            runCatching {
                PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                    .putString("last_crash_stack", text)
                    .putLong("last_crash_at", lastCrashAtMs)
                    .commit()
            }
        }
    }

    private inline fun guard(where: String, block: () -> Unit) {
        runCatching(block).onFailure { recordCallbackFailure(where, it) }
    }

    private fun loadAdBlockerStatus(prefs: android.content.SharedPreferences) {
        lastCrash = prefs.getString("last_crash_stack", "").orEmpty()
        lastCrashAtMs = prefs.getLong("last_crash_at", 0L)
        adBlockerTimingLog = prefs.getString("adblocker_timing_log", "").orEmpty()
        val state = prefs.getString("adblocker_status_state", null) ?: return
        adBlockerStatus = AdBlockerStatus(
            state,
            prefs.getString("adblocker_status_detail", "").orEmpty(),
            prefs.getLong("adblocker_status_at", 0L)
        )
    }
    private var unsignedPromptAt = 0L
    private var unsignedRestored = false
    private var autoUpdateScheduled = false
    private var silentUpdateId: String? = null

    private val popupApprovals = HashMap<String, Long>()
    private val approvedPages = WeakHashMap<Any, String>()

    @Volatile var tabHost: ExtensionTabHost? = null
    @Volatile var tabHostOwner: Any? = null

    private val modalQueue = ArrayDeque<ExtensionModal>()
    private val hosts = ArrayList<Any>()
    var activeHost by mutableStateOf<Any?>(null)
        private set

    private val defaultActions = HashMap<String, WebExtension.Action>()
    private val browserActionIds = HashSet<String>()
    private val downloadIds = AtomicInteger(1)
    private val sessionActions = WeakHashMap<GeckoSession, HashMap<String, WebExtension.Action>>()
    private val sessions = WeakHashMap<GeckoSession, Boolean>()
    private var activeSession: GeckoSession? = null
    private var refreshPosted = false
    private val recentToasts = HashMap<String, Long>()

    fun init(context: Context, runtime: GeckoRuntime) {
        if (controller != null) return
        appContext = context.applicationContext
        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        pinnedIds = prefs.getStringSet(PINNED_PREF, null)?.toSet().orEmpty()
        buttonPinned = prefs.getBoolean(BUTTON_PINNED_PREF, false)
        autoUpdate = prefs[ExtensionPrefs.AUTO_UPDATE]
        autoUpdateWifiOnly = prefs[ExtensionPrefs.AUTO_UPDATE_WIFI_ONLY]
        loadAdBlockerStatus(prefs)
        val c = runtime.webExtensionController
        controller = c
        c.setPromptDelegate(promptDelegate)
        c.setAddonManagerDelegate(addonDelegate)
        reconcileShortcutDisabled()
        refresh()
    }

    fun liveUuids(): Map<String, String> {
        val out = HashMap<String, String>()
        for (info in extensions.toList()) {
            val meta = runCatching { info.raw.metaData }.getOrNull() ?: continue
            val base = runCatching { meta.javaClass.getField("baseUrl").get(meta) as? String }.getOrNull() ?: continue
            val uuid = base.removePrefix("moz-extension://").substringBefore('/')
            if (uuid.isNotBlank() && !uuid.contains(':')) out[info.id] = uuid
        }
        return out
    }

    fun registerHost(token: Any) {
        hosts.remove(token)
        hosts.add(token)
        activeHost = token
    }

    fun unregisterHost(token: Any) {
        hosts.remove(token)
        activeHost = hosts.lastOrNull()
    }

    fun pinnedLimit(screenWidthDp: Int): Int = when {
        screenWidthDp >= 840 -> 6
        screenWidthDp >= 600 -> 4
        else -> 2
    }

    fun setPinned(id: String, pinned: Boolean, limit: Int = Int.MAX_VALUE) {
        if (pinned && id !in pinnedIds && pinnedIds.size >= limit) {
            toastOnce("pin_limit", R.string.ext_pin_limit_reached, limit)
            return
        }
        val next = if (pinned) pinnedIds + id else pinnedIds - id
        if (next == pinnedIds) return
        pinnedIds = next
        PreferenceManager.getDefaultSharedPreferences(appContext)
            .edit().putStringSet(PINNED_PREF, next).apply()
    }

    fun setExtensionsButtonPinned(pinned: Boolean) {
        if (buttonPinned == pinned) return
        buttonPinned = pinned
        PreferenceManager.getDefaultSharedPreferences(appContext)
            .edit().putBoolean(BUTTON_PINNED_PREF, pinned).apply()
    }

    private fun isBuiltIn(ext: WebExtension) = ext.id == BUILT_IN_ID

    fun isXpiUrl(url: String?): Boolean {
        if (url == null) return false
        if (!url.startsWith("http://", true) && !url.startsWith("https://", true)) return false
        return url.substringBefore('#').substringBefore('?').endsWith(".xpi", true)
    }

    fun isXpiMime(mime: String?, disposition: String?, url: String?): Boolean {
        if (mime != null && mime.equals("application/x-xpinstall", true)) return true
        if (disposition != null && Regex("filename\\*?=[^;]*\\.xpi", RegexOption.IGNORE_CASE).containsMatchIn(disposition.replace("\"", ""))) return true
        return isXpiUrl(url)
    }

    fun installFromWeb(url: String): Boolean {
        if (controller == null) return false
        install(url, WebExtensionController.INSTALLATION_METHOD_MANAGER)
        return true
    }

    fun refresh() {
        if (controller == null || refreshPosted) return
        refreshPosted = true
        main.postDelayed({
            refreshPosted = false
            val c = controller ?: return@postDelayed
            guard("refresh") {
                c.list().accept(
                    { list -> guard("applyList") { applyList(list.orEmpty()) } },
                    { loaded = true }
                )
            }
        }, 60)
    }

    private fun applyList(list: List<WebExtension>) {
        // No hiding: every installed extension shows in the list, including
        // the internal clint-ext (toggle/uninstall guarded below).
        list.forEach { register(it) }
        val infos = list.mapNotNull { runCatching { ExtensionInfo.from(it) }.getOrNull() }
            .sortedBy { it.name.lowercase() }
        extensions.clear()
        extensions.addAll(infos)
        val ids = infos.map { it.id }.toSet()
        icons.keys.retainAll(ids)
        actionIcons.keys.retainAll(ids)
        for (info in infos) {
            if (icons[info.id] == null) {
                loadIcon(runCatching { info.raw.metaData.icon }.getOrNull(), 144) { icons[info.id] = it }
            }
        }
        loaded = true
        if (!profileApplied) {
            profileApplied = true
            applyProfile(activeProfileId())
        }
        scheduleAutoUpdate()
    }

    private fun loadIcon(image: Image?, size: Int, onDone: (ImageBitmap) -> Unit) {
        if (image == null) return
        ignoreErrors {
            image.getBitmap(size).accept(
                { bitmap -> if (bitmap != null) onDone(bitmap.asImageBitmap()) },
                { }
            )
        }
    }

    private fun register(ext: WebExtension) {
        if (isBuiltIn(ext)) return
        guard("register.setActionDelegate:${ext.id}") { ext.setActionDelegate(actionDelegate) }
        guard("register.setTabDelegate:${ext.id}") { ext.setTabDelegate(tabDelegate) }
        ignoreErrors { ext.setDownloadDelegate(downloadDelegate) }
        val known = synchronized(sessions) { sessions.keys.toList() }
        known.forEach { attach(it, ext) }
    }

    private fun attach(session: GeckoSession, ext: WebExtension) {
        val sessionController = session.webExtensionController
        ignoreErrors { sessionController.setActionDelegate(ext, sessionActionDelegate) }
        ignoreErrors { sessionController.setTabDelegate(ext, sessionTabDelegate) }
    }

    fun onSessionCreated(session: GeckoSession) {
        synchronized(sessions) { sessions[session] = true }
        val c = controller ?: return
        extensions.toList().filter { it.id != BUILT_IN_ID }.forEach { info -> guard("onSessionCreated.attach:${info.id}") { attach(session, info.raw) } }
        if (session === activeSession && session.isOpen) ignoreErrors { c.setTabActive(session, true) }
    }

    fun hasRequestBlocker(isPrivate: Boolean): Boolean =
        extensions.toList().any { info ->
            info.status == ExtensionStatus.ON &&
                (!isPrivate || info.allowedInPrivate) &&
                "webRequestBlocking" in info.permissions
        }

    fun onSessionReopened(session: GeckoSession) {
        sessionActions.remove(session)
        onSessionCreated(session)
        if (activeSession === session) {
            val c = controller
            if (c != null) {
                ignoreErrors { c.setTabActive(session, false) }
                ignoreErrors { c.setTabActive(session, true) }
            }
        }
        actionVersion++
    }

    fun onSessionDestroyed(session: GeckoSession) {
        synchronized(sessions) { sessions.remove(session) }
        sessionActions.remove(session)
        if (activeSession !== session) return
        activeSession = null
        actionVersion++
    }

    fun reassertActiveSession() {
        val c = controller ?: return
        val session = activeSession ?: return
        if (!session.isOpen) return
        ignoreErrors { c.setTabActive(session, true) }
        actionVersion++
    }

    fun setActiveSession(session: GeckoSession?) {
        val c = controller ?: return
        val previous = activeSession
        if (previous === session) return
        activeSession = session
        previous?.let { ignoreErrors { c.setTabActive(it, false) } }
        session?.let { ignoreErrors { c.setTabActive(it, true) } }
        actionVersion++
    }

    fun actionFor(id: String): WebExtension.Action? {
        val version = actionVersion
        if (version < 0) return null
        val default = defaultActions[id]
        val perSession = activeSession?.let { sessionActions[it]?.get(id) }
        return when {
            default != null && perSession != null -> runCatching { perSession.withDefault(default) }.getOrDefault(perSession)
            else -> perSession ?: default
        }
    }

    fun hasAction(id: String): Boolean = actionFor(id) != null

    fun parentalControlsActive(): Boolean =
        ::appContext.isInitialized && ParentalControls.isProtected(appContext, ParentalControls.AREA_EXTENSIONS)

    private fun requireParentalApproval(title: String, message: String, positiveLabel: String, action: () -> Unit) {
        if (!parentalControlsActive()) {
            action()
            return
        }
        if (activeHost == null) return
        show(ExtensionModal.Gate(ParentalGateRequest(title, message, positiveLabel, action)))
    }

    private fun consumePopupApproval(id: String): Boolean {
        val until = popupApprovals.remove(id) ?: return false
        return SystemClock.uptimeMillis() <= until
    }

    fun isExtensionPageUrl(uri: Uri): Boolean {
        val scheme = uri.scheme?.lowercase() ?: return false
        if (scheme == "moz-extension") return true
        if (scheme != "about") return false
        val target = uri.schemeSpecificPart.orEmpty().substringBefore('?').substringBefore('#').lowercase()
        return target == "addons" || target == "debugging" || target.startsWith("debugging/")
    }

    private fun pageKey(uri: Uri): String = (uri.host ?: uri.schemeSpecificPart.orEmpty()).lowercase()

    fun isPageApproved(owner: Any, uri: Uri): Boolean = approvedPages[owner] == pageKey(uri)

    fun clearPageApproval(owner: Any) {
        approvedPages.remove(owner)
    }

    fun requestPageAccess(view: ClintWebView, uri: Uri) {
        view.restoreUrlAfterDeniedLoad()
        val url = uri.toString()
        val key = pageKey(uri)
        requireParentalApproval(
            appContext.getString(R.string.parental_ext_page_title),
            appContext.getString(R.string.parental_ext_page_message),
            appContext.getString(R.string.parental_ext_open_action)
        ) {
            approvedPages[view] = key
            view.loadUrl(url)
        }
    }

    fun clickAction(id: String) {
        val action = actionFor(id) ?: return
        if (action.enabled == false) return
        val name = extensions.firstOrNull { it.id == id }?.name ?: id
        requireParentalApproval(
            appContext.getString(R.string.parental_ext_open_title),
            appContext.getString(R.string.parental_ext_open_message, name),
            appContext.getString(R.string.parental_ext_open_action)
        ) {
            popupApprovals[id] = SystemClock.uptimeMillis() + POPUP_APPROVAL_MS
            actionFor(id)?.let { ignoreErrors { it.click() } }
        }
    }

    internal fun toast(res: Int, vararg args: Any) {
        guard("toast") {
            Toast.makeText(appContext, appContext.getString(res, *args), Toast.LENGTH_SHORT).show()
        }
    }

    private fun toastOnce(key: String, res: Int, vararg args: Any) {
        val now = System.currentTimeMillis()
        val last = recentToasts[key]
        if (last != null && now - last < 2500) return
        recentToasts[key] = now
        toast(res, *args)
    }

    private fun setBusy(id: String, busy: Boolean) {
        busyIds = if (busy) busyIds + id else busyIds - id
    }

    fun install(uri: String, method: String? = WebExtensionController.INSTALLATION_METHOD_MANAGER) {
        val c = controller ?: return
        val isUblock = uri.contains("ublock-origin", ignoreCase = true)
        if (isUblock) logAdBlockerTiming("ClintExtensions.install() call (method=$method)")
        toastOnce("installing", R.string.ext_toast_installing)
        installsInFlight++
        c.install(uri, method).accept(
            { ext ->
                if (isUblock) logAdBlockerTiming(
                    "ClintExtensions.install() callback id=${ext?.id} " +
                        "version=${ext?.metaData?.version} enabled=${ext?.metaData?.enabled}"
                )
                installsInFlight = (installsInFlight - 1).coerceAtLeast(0)
                if (ext != null) {
                    register(ext)
                    ProfileExtensions.set(appContext, activeProfileId(), ext.id, true, liveEnabledIds())
                    toastOnce("installed:${ext.id}", R.string.ext_toast_installed, ext.metaData.name ?: ext.id)
                }
                refresh()
            },
            { error ->
                if (isUblock) logAdBlockerTiming(
                    "ClintExtensions.install() error callback: " +
                        "${error?.javaClass?.name}: ${error?.message}"
                )
                installsInFlight = (installsInFlight - 1).coerceAtLeast(0)
                refresh()
                if ((error as? WebExtension.InstallException)?.code == ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED) {
                    offerUnsigned(uri)
                } else {
                    reportFailure(error, null)
                }
            }
        )
    }

    private fun offerUnsigned(uri: String) {
        unsignedPromptAt = System.currentTimeMillis()
        if (!hasUnsignedRequest()) show(ExtensionModal.Unsigned(UnsignedInstallRequest(uri)))
    }

    fun answerUnsigned(request: UnsignedInstallRequest, allow: Boolean) {
        dismissModal(ExtensionModal.Unsigned(request))
        if (!allow) return
        toastOnce("installing", R.string.ext_toast_installing)
        val appCtx = appContext
        Thread {
            val staged = runCatching { UnsignedExtensionStore.stage(appCtx, request.uri) }.getOrNull()
            main.post {
                if (staged == null) {
                    toast(R.string.ext_unsigned_failed)
                } else {
                    ClintGecko.installUnsignedAsync(staged.absolutePath) { res -> onUnsignedInstalled(staged, res) }
                }
            }
        }.start()
    }

    private fun onUnsignedInstalled(staged: File, res: JSONObject?) {
        val id = UnsignedExtensionStore.installedId(res)
        if (id == null) {
            staged.delete()
            toast(R.string.ext_unsigned_failed)
            refresh()
            return
        }
        UnsignedExtensionStore.remember(appContext, id, staged)
        toastOnce("installed:$id", R.string.ext_toast_installed, res?.optString("name")?.ifBlank { id } ?: id)
        refresh()
    }

    fun onBridgeReady() {
        if (unsignedRestored || !::appContext.isInitialized) return
        unsignedRestored = true
        UnsignedExtensionStore.restorable(appContext).forEach { (id, file) ->
            if (id == ClintGecko.ADBLOCK_ID) return@forEach
            ClintGecko.installUnsignedAsync(file.absolutePath) { res ->
                val newId = UnsignedExtensionStore.installedId(res)
                if (newId != null && newId != id) UnsignedExtensionStore.remember(appContext, newId, file)
                refresh()
            }
        }
    }

    fun rememberAutomaticUnsignedInstall(id: String, file: File) {
        if (!::appContext.isInitialized || id.isBlank()) return
        UnsignedExtensionStore.remember(appContext, id, file)
        ProfileExtensions.set(appContext, activeProfileId(), id, true, liveEnabledIds())
        refresh()
    }

    private fun forgetRemoved(id: String) {
        defaultActions.remove(id)
        browserActionIds.remove(id)
        setPinned(id, false)
        forgetUnsigned(id)
        ProfileExtensions.forgetExtension(appContext, id)
    }

    private fun forgetUnsigned(id: String) {
        if (!::appContext.isInitialized) return
        UnsignedExtensionStore.forget(appContext, id)
    }

    fun installFromFile(context: Context, source: Uri) {
        val appCtx = context.applicationContext
        Thread {
            val target = runCatching {
                val dir = File(appCtx.cacheDir, "extensions").apply { mkdirs() }
                dir.listFiles()?.forEach { it.delete() }
                val file = File(dir, "install-${System.currentTimeMillis()}.xpi")
                appCtx.contentResolver.openInputStream(source)!!.use { input ->
                    file.outputStream().use { out -> input.copyTo(out) }
                }
                file
            }.getOrNull()
            main.post {
                if (target == null) {
                    toast(R.string.ext_toast_file_failed)
                } else {
                    install(Uri.fromFile(target).toString(), WebExtensionController.INSTALLATION_METHOD_FROM_FILE)
                }
            }
        }.start()
    }

    fun uninstall(info: ExtensionInfo) {
        if (info.raw.isBuiltIn || info.id == BUILT_IN_ID || info.id == ClintGecko.ADBLOCK_ID) return
        requireParentalApproval(
            appContext.getString(R.string.parental_ext_uninstall_title, info.name),
            appContext.getString(R.string.parental_ext_uninstall_message),
            appContext.getString(R.string.parental_password_remove_action)
        ) { performUninstall(info) }
    }

    private fun performUninstall(info: ExtensionInfo) {
        val c = controller ?: return
        setBusy(info.id, true)
        c.uninstall(info.raw).accept(
            {
                setBusy(info.id, false)
                forgetRemoved(info.id)
                toastOnce("removed:${info.id}", R.string.ext_toast_removed, info.name)
                refresh()
            },
            {
                setBusy(info.id, false)
                refresh()
            }
        )
    }

    fun setEnabled(info: ExtensionInfo, enabled: Boolean) {
        if (info.id == BUILT_IN_ID) return // internal bridge; listed for visibility, not toggleable
        if (enabled) {
            performSetEnabled(info, true)
            return
        }
        requireParentalApproval(
            appContext.getString(R.string.parental_ext_disable_title, info.name),
            appContext.getString(R.string.parental_ext_disable_message),
            appContext.getString(R.string.website_blocker_guard_turn_off_action)
        ) { performSetEnabled(info, false) }
    }

    private fun activeProfileId(): String = ActiveProfile.id(appContext)

    private fun liveEnabledIds(): Set<String> = extensions.filter { it.enabled }.map { it.id }.toSet()

    private var profileApplied = false

    fun applyProfile(profileId: String) {
        // Cleanup 2026-12-16: profiles no longer auto-enable/disable
        // extensions. An empty/stale profile target used to silently turn
        // off every user extension on startup/profile switch; extension
        // on/off now follows only the user's own toggle. Profile data is
        // still recorded (performSetEnabled) but never enforced.
        guard("applyProfile") {
            val c = controller ?: return@guard
            c.list().accept(
                { list ->
                    val live = list.orEmpty()
                        .filter { it.metaData.enabled }
                        .map { it.id }.toSet()
                    ProfileExtensions.snapshotDefault(appContext, live)
                },
                { }
            )
        }
    }

    private var shortcutDisabled: Set<String> = emptySet()

    fun setShortcutDisabled(ids: Set<String>) {
        val wanted = if (parentalControlsActive()) emptySet() else ids
        if (wanted == shortcutDisabled) return
        shortcutDisabled = wanted
        reconcileShortcutDisabled()
    }

    private fun reconcileShortcutDisabled() {
        val c = controller ?: return
        c.list().accept(
            { list ->
                list.orEmpty().filter { !isBuiltIn(it) && !it.isBuiltIn }.forEach { ext ->
                    val appDisabled = ext.metaData.disabledFlags and WebExtension.DisabledFlags.APP != 0
                    val want = ext.id in shortcutDisabled
                    if (want == appDisabled) return@forEach
                    val result = if (want) {
                        c.disable(ext, WebExtensionController.EnableSource.APP)
                    } else {
                        c.enable(ext, WebExtensionController.EnableSource.APP)
                    }
                    result.accept(
                        { updated -> updated?.let { register(it) }; refresh() },
                        { refresh() }
                    )
                }
            },
            { }
        )
    }

    private fun performSetEnabled(info: ExtensionInfo, enabled: Boolean) {
        val c = controller ?: return
        ProfileExtensions.set(appContext, activeProfileId(), info.id, enabled, liveEnabledIds())
        setBusy(info.id, true)
        val result = if (enabled) {
            c.enable(info.raw, WebExtensionController.EnableSource.USER)
        } else {
            c.disable(info.raw, WebExtensionController.EnableSource.USER)
        }
        result.accept(
            { ext ->
                ext?.let { register(it) }
                setBusy(info.id, false)
                refresh()
            },
            {
                setBusy(info.id, false)
                refresh()
            }
        )
    }

    private fun requireAccessApproval(info: ExtensionInfo, action: () -> Unit) {
        requireParentalApproval(
            appContext.getString(R.string.parental_ext_access_title),
            appContext.getString(R.string.parental_ext_access_message, info.name),
            appContext.getString(R.string.restore_action_continue),
            action
        )
    }

    fun setAllowedInPrivate(info: ExtensionInfo, allowed: Boolean) {
        if (allowed) performSetAllowedInPrivate(info, true) else requireAccessApproval(info) { performSetAllowedInPrivate(info, false) }
    }

    private fun performSetAllowedInPrivate(info: ExtensionInfo, allowed: Boolean) {
        val c = controller ?: return
        setBusy(info.id, true)
        c.setAllowedInPrivateBrowsing(info.raw, allowed).accept(
            { ext ->
                ext?.let { register(it) }
                setBusy(info.id, false)
                refresh()
            },
            {
                setBusy(info.id, false)
                refresh()
            }
        )
    }

    fun setOptionalAccess(info: ExtensionInfo, permission: String?, origin: String?, granted: Boolean) {
        if (granted) {
            performSetOptionalAccess(info, permission, origin, true)
        } else {
            requireAccessApproval(info) { performSetOptionalAccess(info, permission, origin, false) }
        }
    }

    private fun performSetOptionalAccess(info: ExtensionInfo, permission: String?, origin: String?, granted: Boolean) {
        val c = controller ?: return
        val perms = if (permission != null) arrayOf(permission) else emptyArray<String>()
        val origins = if (origin != null) arrayOf(origin) else emptyArray<String>()
        setBusy(info.id, true)
        val result = if (granted) {
            c.addOptionalPermissions(info.id, perms, origins, emptyArray<String>())
        } else {
            c.removeOptionalPermissions(info.id, perms, origins, emptyArray<String>())
        }
        result.accept(
            { ext ->
                ext?.let { register(it) }
                setBusy(info.id, false)
                refresh()
            },
            {
                setBusy(info.id, false)
                refresh()
            }
        )
    }

    fun checkUpdate(info: ExtensionInfo, onDone: (() -> Unit)? = null, silent: Boolean = false) {
        val c = controller ?: return
        setBusy(info.id, true)
        c.update(info.raw).accept(
            { ext ->
                setBusy(info.id, false)
                if (ext != null) register(ext)
                val newVersion = ext?.metaData?.version
                if (!silent) {
                    if (newVersion != null && newVersion != info.version) {
                        toast(R.string.ext_toast_updated, info.name, newVersion)
                    } else {
                        toast(R.string.ext_toast_up_to_date, info.name)
                    }
                }
                refresh()
                onDone?.invoke()
            },
            { error ->
                setBusy(info.id, false)
                if (!silent) {
                    val code = (error as? WebExtension.InstallException)?.code
                    if (code == ErrorCodes.ERROR_USER_CANCELED ||
                        code == ErrorCodes.ERROR_POSTPONED
                    ) {
                        toast(R.string.ext_toast_up_to_date, info.name)
                    } else {
                        toast(R.string.ext_toast_update_failed)
                    }
                }
                refresh()
                onDone?.invoke()
            }
        )
    }

    fun checkAllUpdates() = sweepUpdates(silent = false)

    fun setAutoUpdateEnabled(enabled: Boolean) {
        if (autoUpdate == enabled) return
        autoUpdate = enabled
        PreferenceManager.getDefaultSharedPreferences(appContext)[ExtensionPrefs.AUTO_UPDATE] = enabled
        scheduleAutoUpdate()
    }

    fun setAutoUpdateOnWifiOnly(wifiOnly: Boolean) {
        if (autoUpdateWifiOnly == wifiOnly) return
        autoUpdateWifiOnly = wifiOnly
        PreferenceManager.getDefaultSharedPreferences(appContext)[ExtensionPrefs.AUTO_UPDATE_WIFI_ONLY] = wifiOnly
    }

    private fun scheduleAutoUpdate() {
        if (autoUpdateScheduled || !autoUpdate || controller == null) return
        autoUpdateScheduled = true
        main.postDelayed({ runAutoUpdate() }, AUTO_UPDATE_DELAY_MS)
    }

    private fun runAutoUpdate() {
        if (!autoUpdate || checkingAll || !autoUpdateDue() || !autoUpdateNetworkAllowed()) return
        PreferenceManager.getDefaultSharedPreferences(appContext).edit()
            .putLong(ExtensionPrefs.LAST_AUTO_UPDATE, System.currentTimeMillis())
            .apply()
        sweepUpdates(silent = true)
    }

    private fun autoUpdateDue(): Boolean {
        val last = PreferenceManager.getDefaultSharedPreferences(appContext).getLong(ExtensionPrefs.LAST_AUTO_UPDATE, 0L)
        val elapsed = System.currentTimeMillis() - last
        return elapsed < 0 || elapsed >= AUTO_UPDATE_INTERVAL_MS
    }

    private fun autoUpdateNetworkAllowed(): Boolean {
        val manager = appContext.getSystemService(ConnectivityManager::class.java) ?: return false
        val capabilities = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        if (!capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        return !autoUpdateWifiOnly || capabilities.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
    }

    private fun sweepUpdates(silent: Boolean) {
        if (checkingAll) return
        val targets = extensions.filter { !it.temporary }
        if (targets.isEmpty()) {
            if (!silent) toast(R.string.ext_toast_no_extensions)
            return
        }
        checkingAll = true
        var updated = 0
        fun finish() {
            checkingAll = false
            silentUpdateId = null
        }
        fun next(index: Int) {
            if (index >= targets.size) {
                finish()
                if (!silent) toast(R.string.ext_toast_all_checked, targets.size, updated)
                return
            }
            val info = targets[index]
            val c = controller
            if (c == null) {
                finish()
                return
            }
            silentUpdateId = if (silent) info.id else null
            setBusy(info.id, true)
            c.update(info.raw).accept(
                { ext ->
                    setBusy(info.id, false)
                    if (ext != null) {
                        register(ext)
                        if (ext.metaData.version != info.version) updated++
                    }
                    next(index + 1)
                },
                {
                    setBusy(info.id, false)
                    next(index + 1)
                }
            )
        }
        next(0)
        refresh()
    }

    private fun reportFailure(error: Throwable?, name: String?) {
        val ex = error as? WebExtension.InstallException
        val code = ex?.code
        if (code == ErrorCodes.ERROR_USER_CANCELED || code == ErrorCodes.ERROR_POSTPONED) return
        if (code == ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED &&
            (installsInFlight > 0 || hasUnsignedRequest() || System.currentTimeMillis() - unsignedPromptAt < 5000)
        ) return
        val res = when (code) {
            ErrorCodes.ERROR_NETWORK_FAILURE -> R.string.ext_err_network
            ErrorCodes.ERROR_CORRUPT_FILE, ErrorCodes.ERROR_INCORRECT_HASH -> R.string.ext_err_corrupt
            ErrorCodes.ERROR_FILE_ACCESS -> R.string.ext_err_file
            ErrorCodes.ERROR_SIGNEDSTATE_REQUIRED -> R.string.ext_err_unsigned
            ErrorCodes.ERROR_UNEXPECTED_ADDON_TYPE, ErrorCodes.ERROR_UNSUPPORTED_ADDON_TYPE -> R.string.ext_err_unsupported
            ErrorCodes.ERROR_BLOCKLISTED, ErrorCodes.ERROR_SOFT_BLOCKED -> R.string.ext_err_blocked
            ErrorCodes.ERROR_INCOMPATIBLE, ErrorCodes.ERROR_UNEXPECTED_ADDON_VERSION -> R.string.ext_err_incompatible
            ErrorCodes.ERROR_INVALID_DOMAIN -> R.string.ext_err_insecure
            else -> R.string.ext_err_generic
        }
        toastOnce("fail:$res", res)
    }

    private fun show(next: ExtensionModal) {
        if (modal == null) modal = next else modalQueue.addLast(next)
    }

    fun dismissModal(done: ExtensionModal) {
        if (modal == done) modal = modalQueue.removeFirstOrNull() else modalQueue.remove(done)
    }

    private fun hasUnsignedRequest(): Boolean =
        modal is ExtensionModal.Unsigned || modalQueue.any { it is ExtensionModal.Unsigned }

    private fun enqueue(p: ExtensionPrompt) = show(ExtensionModal.Permission(p))

    fun answerInstall(p: ExtensionPrompt.Install, allow: Boolean, allowPrivate: Boolean) {
        p.result.complete(WebExtension.PermissionPromptResponse(allow, allow && allowPrivate, allow))
        dismissModal(ExtensionModal.Permission(p))
    }

    fun answer(p: ExtensionPrompt, allow: Boolean) {
        val decision = if (allow) AllowOrDeny.ALLOW else AllowOrDeny.DENY
        when (p) {
            is ExtensionPrompt.Update -> p.result.complete(decision)
            is ExtensionPrompt.Optional -> p.result.complete(decision)
            is ExtensionPrompt.Install -> p.result.complete(WebExtension.PermissionPromptResponse(allow, false, allow))
        }
        dismissModal(ExtensionModal.Permission(p))
    }

    // Built-in extensions ship inside the APK; the user never chose to
    // install them, so a permission prompt at startup can only hang
    // ensureBuiltIn forever (modal queued before any host is visible).
    // Always auto-allow them, never enqueue a prompt.
    private fun isAutoAllowedBuiltIn(extension: WebExtension): Boolean =
        extension.id == BUILT_IN_ID || extension.id == PinnedUblockConfig.ID

    private val promptDelegate = object : WebExtensionController.PromptDelegate {
        override fun onInstallPromptRequest(
            extension: WebExtension,
            permissions: Array<String>,
            origins: Array<String>,
            dataCollectionPermissions: Array<String>
        ): GeckoResult<WebExtension.PermissionPromptResponse>? {
            if (isAutoAllowedBuiltIn(extension)) {
                logAdBlockerTiming("prompt delegate: onInstallPromptRequest auto-allow id=${extension.id}")
                return GeckoResult.fromValue(WebExtension.PermissionPromptResponse(true, true, true))
            }
            logAdBlockerTiming("prompt delegate: onInstallPromptRequest ENQUEUE modal id=${extension.id}")
            val result = GeckoResult<WebExtension.PermissionPromptResponse>()
            runCatching {
                enqueue(ExtensionPrompt.Install(extension, permissions.toList(), origins.toList(), dataCollectionPermissions.toList(), result))
            }.onFailure {
                recordCallbackFailure("prompt.onInstallPromptRequest:${extension.id}", it)
                result.complete(WebExtension.PermissionPromptResponse(false, false, false))
            }
            return result
        }

        override fun onUpdatePrompt(
            extension: WebExtension,
            newPermissions: Array<String>,
            newOrigins: Array<String>,
            newDataCollectionPermissions: Array<String>
        ): GeckoResult<AllowOrDeny>? {
            if (isAutoAllowedBuiltIn(extension)) {
                logAdBlockerTiming("prompt delegate: onUpdatePrompt auto-allow id=${extension.id}")
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }
            if (extension.id == silentUpdateId) return GeckoResult.fromValue(AllowOrDeny.DENY)
            val result = GeckoResult<AllowOrDeny>()
            runCatching {
                enqueue(ExtensionPrompt.Update(extension, newPermissions.toList(), newOrigins.toList(), newDataCollectionPermissions.toList(), result))
            }.onFailure {
                recordCallbackFailure("prompt.onUpdatePrompt:${extension.id}", it)
                result.complete(AllowOrDeny.DENY)
            }
            return result
        }

        override fun onOptionalPrompt(
            extension: WebExtension,
            permissions: Array<String>,
            origins: Array<String>,
            dataCollectionPermissions: Array<String>
        ): GeckoResult<AllowOrDeny>? {
            if (isAutoAllowedBuiltIn(extension)) {
                logAdBlockerTiming("prompt delegate: onOptionalPrompt auto-allow id=${extension.id}")
                return GeckoResult.fromValue(AllowOrDeny.ALLOW)
            }
            val result = GeckoResult<AllowOrDeny>()
            runCatching {
                enqueue(ExtensionPrompt.Optional(extension, permissions.toList(), origins.toList(), dataCollectionPermissions.toList(), result))
            }.onFailure {
                recordCallbackFailure("prompt.onOptionalPrompt:${extension.id}", it)
                result.complete(AllowOrDeny.DENY)
            }
            return result
        }
    }

    private val addonDelegate = object : WebExtensionController.AddonManagerDelegate {
        override fun onInstalled(extension: WebExtension) {
            if (extension.id == ClintGecko.ADBLOCK_ID) {
                logAdBlockerTiming("AddonManagerDelegate.onInstalled (uBlock background started)")
            }
            guard("addon.onInstalled:${extension.id}") {
                if (isBuiltIn(extension)) return@guard
                val alreadyInstalled = extensions.any { it.id == extension.id }
                register(extension)
                if (!alreadyInstalled) {
                    toastOnce("installed:${extension.id}", R.string.ext_toast_installed, extension.metaData.name ?: extension.id)
                }
                refresh()
            }
        }

        override fun onUninstalled(extension: WebExtension) { guard("addon.onUninstalled:${extension.id}") {
            if (isBuiltIn(extension)) return
            forgetRemoved(extension.id)
            refresh()
            }
        }

        override fun onEnabled(extension: WebExtension) { guard("addon.onEnabled:${extension.id}") {
            if (!isBuiltIn(extension)) refresh()
            }
        }

        override fun onDisabled(extension: WebExtension) { guard("addon.onDisabled:${extension.id}") {
            if (!isBuiltIn(extension)) refresh()
            }
        }

        override fun onReady(extension: WebExtension) { guard("addon.onReady:${extension.id}") {
            if (!isBuiltIn(extension)) refresh()
            }
        }

        override fun onOptionalPermissionsChanged(extension: WebExtension) { guard("addon.onOptionalPermissionsChanged:${extension.id}") {
            if (!isBuiltIn(extension)) refresh()
            }
        }

        override fun onInstallationFailed(extension: WebExtension?, installException: WebExtension.InstallException) {
            guard("addon.onInstallationFailed") { reportFailure(installException, extension?.metaData?.name) }
        }
    }

    private fun storeAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action, pageAction: Boolean) {
        guard("storeAction:${extension.id}") { storeActionInner(extension, session, action, pageAction) }
    }

    private fun storeActionInner(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action, pageAction: Boolean) {
        if (pageAction) {
            if (extension.id in browserActionIds) return
        } else {
            browserActionIds.add(extension.id)
        }
        if (session == null) {
            defaultActions[extension.id] = action
            loadIcon(action.icon, 96) { actionIcons[extension.id] = it }
        } else {
            sessionActions.getOrPut(session) { HashMap() }[extension.id] = action
        }
        actionVersion++
    }

    private val actionDelegate = object : WebExtension.ActionDelegate {
        override fun onBrowserAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) {
            storeAction(extension, session, action, false)
        }

        override fun onPageAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) {
            storeAction(extension, session, action, true)
        }

        override fun onTogglePopup(extension: WebExtension, action: WebExtension.Action): GeckoResult<GeckoSession>? =
            openApprovedPopup(extension)

        override fun onOpenPopup(extension: WebExtension, action: WebExtension.Action): GeckoResult<GeckoSession>? =
            openApprovedPopup(extension)
    }

    private fun openApprovedPopup(extension: WebExtension): GeckoResult<GeckoSession>? {
        if (parentalControlsActive() && !consumePopupApproval(extension.id)) return null
        return ExtensionPopupHost.open(extension, false)
    }

    private val sessionActionDelegate = object : WebExtension.ActionDelegate {
        override fun onBrowserAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) {
            storeAction(extension, session, action, false)
        }

        override fun onPageAction(extension: WebExtension, session: GeckoSession?, action: WebExtension.Action) {
            storeAction(extension, session, action, true)
        }
    }

    private val tabDelegate = object : WebExtension.TabDelegate {
        override fun onNewTab(source: WebExtension, createDetails: WebExtension.CreateTabDetails): GeckoResult<GeckoSession>? {
            val result = runCatching { tabHost?.createTab(createDetails) }
                .onFailure { recordCallbackFailure("tab.onNewTab:${source.id}", it) }
                .getOrNull() ?: return null
            if (createDetails.active != false && ExtensionPopupHost.popup?.fullScreen == false) ExtensionPopupHost.close()
            return result
        }

        override fun onOpenOptionsPage(source: WebExtension) {
            guard("tab.onOpenOptionsPage:${source.id}") { showOptions(source) }
        }
    }

    private val sessionTabDelegate = object : WebExtension.SessionTabDelegate {
        override fun onUpdateTab(
            extension: WebExtension,
            session: GeckoSession,
            details: WebExtension.UpdateTabDetails
        ): GeckoResult<AllowOrDeny> {
            ignoreErrors { tabHost?.updateTab(session, details) }
            return GeckoResult.allow()
        }

        override fun onCloseTab(source: WebExtension?, session: GeckoSession): GeckoResult<AllowOrDeny> {
            val closed = runCatching { tabHost?.closeTab(session) == true }.getOrDefault(false)
            return if (closed) GeckoResult.allow() else GeckoResult.deny()
        }
    }

    private val downloadDelegate = object : WebExtension.DownloadDelegate {
        override fun onDownload(
            source: WebExtension,
            request: WebExtension.DownloadRequest
        ): GeckoResult<WebExtension.DownloadInitData>? {
            val result = GeckoResult<WebExtension.DownloadInitData>()
            main.post {
                val c = controller
                val accepted = c != null && runCatching { tabHost?.download(request) == true }.getOrDefault(false)
                val download = if (c != null && accepted) runCatching { c.createDownload(downloadIds.getAndIncrement()) }.getOrNull() else null
                if (download == null) {
                    result.completeExceptionally(IllegalStateException("downloads.download is not supported"))
                    return@post
                }
                val name = request.filename?.substringAfterLast('/').orEmpty()
                val referrer = request.request.referrer.orEmpty()
                val startedAt = System.currentTimeMillis()
                val info = object : WebExtension.Download.Info {
                    override fun filename(): String = name
                    override fun referrer(): String = referrer
                    override fun startTime(): Long = startedAt
                }
                result.complete(WebExtension.DownloadInitData(download, info))
            }
            return result
        }
    }

    fun showOptions(extension: WebExtension) {
        val url = extension.metaData.optionsPageUrl?.takeIf { it.isNotBlank() } ?: return
        requireParentalApproval(
            appContext.getString(R.string.parental_ext_open_title),
            appContext.getString(R.string.parental_ext_open_message, extension.metaData.name ?: extension.id),
            appContext.getString(R.string.parental_ext_open_action)
        ) {
            if (extension.metaData.openOptionsPageInTab && !parentalControlsActive() && tabHost != null &&
                currentActivityContext() is MainActivity
            ) {
                openInTab(url)
            } else {
                val result = ExtensionPopupHost.open(extension, true)
                result.accept({ session -> session?.loadUri(url) }, { })
            }
        }
    }

    fun showOptions(info: ExtensionInfo) = showOptions(info.raw)

    fun openInTab(url: String) {
        val host = tabHost
        if (host != null) {
            host.openUrl(url)
            return
        }
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
            .setClass(appContext, MainActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ignoreErrors { appContext.startActivity(intent) }
    }

    fun currentActivityContext(): Context =
        (appContext as? ClintApplication)?.currentActivity ?: appContext
}
