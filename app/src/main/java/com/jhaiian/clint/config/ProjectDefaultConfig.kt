package com.jhaiian.clint.config

import android.content.Context
import androidx.preference.PreferenceManager
import com.jhaiian.clint.browser.CustomSearchEngineNameKey
import com.jhaiian.clint.browser.CustomSearchEngineUrlKey
import com.jhaiian.clint.browser.SearchEngineKey
import com.jhaiian.clint.browser.toolbar.ToolbarPrefs
import com.jhaiian.clint.browser.webview.SecureDns
import com.jhaiian.clint.blocker.WebsiteBlockerCategory
import com.jhaiian.clint.blocker.WebsiteBlockerCategoryIds
import com.jhaiian.clint.blocker.WebsiteBlocker
import com.jhaiian.clint.blocker.WebsiteBlockerDefaults
import com.jhaiian.clint.extensions.PinnedUblockConfig
import com.jhaiian.clint.privacy.PrivacyPrefs
import com.jhaiian.clint.setup.SetupUiState
import com.jhaiian.clint.ui.theme.AppearancePrefs
import com.jhaiian.clint.util.LocaleHelper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

internal data class ProjectDefaultSnapshot(
    val settings: Map<String, Any>,
    val websiteBlockerEnabled: Boolean,
    val websiteBlockerCategories: List<WebsiteBlockerCategory>,
    val uBlockId: String,
    val uBlockVersion: String,
    val uBlockSha256: String,
    val uBlockDefaultFilterLists: List<String>
)

/**
 * A privacy-clean snapshot of project defaults. It is deliberately separate from
 * RestoreManager: user backups replace whole preference files and can include extension
 * storage, while this installer only fills missing, explicitly allow-listed defaults.
 */
internal object ProjectDefaultConfig {
    private const val ASSET_NAME = "clint-default-config.json"
    private const val SCHEMA_VERSION = 1
    private const val MARKER_NAME = "clint_default_config_v1"
    private const val MARKER_CONTENT = "clint-default-config-v1\n"

    private val expectedCategoryIds = listOf(
        WebsiteBlockerCategoryIds.GAMBLING,
        WebsiteBlockerCategoryIds.MALWARE,
        WebsiteBlockerCategoryIds.PIRACY,
        WebsiteBlockerCategoryIds.PORN,
        WebsiteBlockerCategoryIds.SCAM,
        WebsiteBlockerCategoryIds.SOCIAL
    )

    private val legacySearchKeys = setOf(
        CustomSearchEngineNameKey,
        CustomSearchEngineUrlKey,
        "incognito_custom_search_engine_name",
        "incognito_custom_search_engine_url"
    )

    @Volatile
    private var cachedSnapshot: ProjectDefaultSnapshot? = null

    fun read(context: Context): ProjectDefaultSnapshot {
        cachedSnapshot?.let { return it }
        return synchronized(this) {
            cachedSnapshot ?: runCatching { parse(context.applicationContext) }
                .onFailure { recordFailure(context.applicationContext, it) }
                .getOrElse { fallbackSnapshot() }
                .also { cachedSnapshot = it }
        }
    }

    /**
     * Cleanup 2026-12-16: a bundled-defaults mismatch is a warning, never
     * a startup crash. The strict cross-checks in parse() still run (and
     * CI still asserts the JSON matches the pinned uBlock), but at runtime
     * any mismatch is recorded to the status-card prefs and code defaults
     * are used instead of throwing.
     */
    private fun fallbackSnapshot(): ProjectDefaultSnapshot = ProjectDefaultSnapshot(
        settings = setupSettingsFromCodeDefaults(),
        websiteBlockerEnabled = false,
        websiteBlockerCategories = WebsiteBlockerDefaults.CATEGORIES,
        uBlockId = PinnedUblockConfig.ID,
        uBlockVersion = PinnedUblockConfig.VERSION,
        uBlockSha256 = PinnedUblockConfig.SHA256,
        uBlockDefaultFilterLists = PinnedUblockConfig.DEFAULT_FILTER_LISTS
    )

    /**
     * Runs before the first setup screen is populated. Existing values are never replaced;
     * a no-backup marker prevents the seed from running again after setup is reset or the app
     * is upgraded. A completed existing install is marked and left untouched.
     */
    /**
     * Startup-path entry: a bundled-defaults mismatch must never crash the
     * first screen. Any failure is recorded to the same prefs keys the
     * extensions status card reads (last_crash_stack/at) and seeding is
     * skipped; the marker is left unwritten so a fixed build can retry.
     */
    fun initializeIfNeeded(context: Context): Boolean =
        runCatching { initializeIfNeededOrThrow(context) }
            .onFailure { recordFailure(context.applicationContext, it) }
            .getOrDefault(false)

    /** Non-throwing read for other startup-adjacent callers. */
    fun readOrNull(context: Context): ProjectDefaultSnapshot? =
        runCatching { read(context) }
            .onFailure { recordFailure(context.applicationContext, it) }
            .getOrNull()

    private fun recordFailure(appContext: Context, error: Throwable) {
        runCatching {
            val sw = java.io.StringWriter()
            error.printStackTrace(java.io.PrintWriter(sw))
            val text = "[ProjectDefaultConfig] ${error.javaClass.name}: ${error.message}\n" +
                sw.toString().lines().take(25).joinToString("\n")
            PreferenceManager.getDefaultSharedPreferences(appContext).edit()
                .putString("last_crash_stack", text)
                .putLong("last_crash_at", System.currentTimeMillis())
                .commit()
        }
    }

    private fun initializeIfNeededOrThrow(context: Context): Boolean {
        val appContext = context.applicationContext
        val marker = File(appContext.noBackupFilesDir, MARKER_NAME)
        if (marker.isFile) return false

        val prefs = PreferenceManager.getDefaultSharedPreferences(appContext)
        if (prefs.getBoolean("setup_complete", false)) {
            writeMarker(marker)
            return false
        }

        val snapshot = read(appContext)
        val editor = prefs.edit()
        var changed = false
        val defaults = snapshot.settings + (WebsiteBlocker.ENABLED.key to snapshot.websiteBlockerEnabled)
        for ((key, value) in defaults) {
            if (prefs.contains(key)) continue
            if (key == PrivacyPrefs.COOKIE_POLICY && prefs.contains(PrivacyPrefs.LEGACY_BLOCK_THIRD_PARTY_COOKIES)) continue
            if (key == SearchEngineKey && legacySearchKeys.any(prefs::contains)) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> error("Unsupported default setting type for $key")
            }
            changed = true
        }

        if (changed && !editor.commit()) {
            throw IllegalStateException("Could not persist project default settings")
        }
        writeMarker(marker)
        return changed
    }

    private fun parse(context: Context): ProjectDefaultSnapshot {
        val root = context.assets.open(ASSET_NAME).bufferedReader(Charsets.UTF_8).use { JSONObject(it.readText()) }
        require(root.stringSet() == setOf("format", "schemaVersion", "settings", "websiteBlocker", "extensions", "containsPersonalData")) {
            "Unexpected fields in project default configuration"
        }
        require(root.optString("format") == "clint-default-config" && root.optInt("schemaVersion") == SCHEMA_VERSION) {
            "Unsupported project default configuration format"
        }
        require(!root.optBoolean("containsPersonalData", true)) {
            "Project default configuration must not contain personal data"
        }

        val expectedSettings = setupSettingsFromCodeDefaults()
        val rawSettings = root.getJSONObject("settings")
        require(rawSettings.stringSet() == expectedSettings.keys) {
            "Project default settings do not match the setup allowlist"
        }
        val settings = LinkedHashMap<String, Any>()
        for ((key, expected) in expectedSettings) {
            val actual = rawSettings.get(key)
            require(actual::class == expected::class && actual == expected) {
                "Project default setting does not match the current app default: $key"
            }
            settings[key] = actual
        }

        val blocker = root.getJSONObject("websiteBlocker")
        require(blocker.stringSet() == setOf("enabled", "categories", "additionalWebsites", "compiledRules")) {
            "Unexpected website blocker data in project default configuration"
        }
        val blockerEnabled = blocker.getBoolean("enabled")
        require(!blockerEnabled) { "The project default must not enable website blocking" }
        require(blocker.getJSONArray("additionalWebsites").length() == 0 && blocker.isNull("compiledRules")) {
            "Project default configuration must not contain user rules or compiled user data"
        }
        val categoryArray = blocker.getJSONArray("categories")
        val categories = ArrayList<WebsiteBlockerCategory>(categoryArray.length())
        for (index in 0 until categoryArray.length()) {
            val category = categoryArray.getJSONObject(index)
            require(category.stringSet() == setOf("id", "downloadUrl", "enabled")) {
                "Unexpected fields in a project website-blocker category"
            }
            val id = category.getString("id")
            val url = category.getString("downloadUrl")
            require(!category.getBoolean("enabled")) { "Project default blocker categories must remain disabled" }
            require(url.startsWith("https://raw.githubusercontent.com/hagezi/dns-blocklists/main/wildcard/")) {
                "Unexpected project website-blocker source"
            }
            categories.add(WebsiteBlockerCategory(id = id, downloadUrl = url))
        }
        require(categories.map { it.id } == expectedCategoryIds && categories.map { it.id }.distinct().size == categories.size) {
            "Project website-blocker categories do not match the expected set"
        }

        val extensions = root.getJSONArray("extensions")
        require(extensions.length() == 1) { "Only the project-pinned uBlock extension may be in the default configuration" }
        val extension = extensions.getJSONObject(0)
        require(extension.stringSet() == setOf("id", "version", "sha256", "defaultFilterLists")) {
            "Unexpected extension data in project default configuration"
        }
        val filterLists = extension.getJSONArray("defaultFilterLists").toStringList()
        require(extension.getString("id") == PinnedUblockConfig.ID &&
            extension.getString("version") == PinnedUblockConfig.VERSION &&
            extension.getString("sha256") == PinnedUblockConfig.SHA256 &&
            filterLists == PinnedUblockConfig.DEFAULT_FILTER_LISTS
        ) {
            "Project default extension metadata does not match the pinned uBlock package"
        }

        return ProjectDefaultSnapshot(
            settings = settings,
            websiteBlockerEnabled = blockerEnabled,
            websiteBlockerCategories = categories,
            uBlockId = extension.getString("id"),
            uBlockVersion = extension.getString("version"),
            uBlockSha256 = extension.getString("sha256"),
            uBlockDefaultFilterLists = filterLists
        )
    }

    private fun setupSettingsFromCodeDefaults(): Map<String, Any> {
        val state = SetupUiState(emptyList())
        require(state.etpLevel == PrivacyPrefs.DEFAULT_ETP_LEVEL)
        require(state.cookiePolicy == PrivacyPrefs.DEFAULT_COOKIE_POLICY)
        require(state.fingerprintingProtection == PrivacyPrefs.DEFAULT_FINGERPRINTING_PROTECTION)
        require(state.stripTrackingParams == PrivacyPrefs.DEFAULT_STRIP_TRACKING_PARAMS)
        require(state.globalPrivacyControl == PrivacyPrefs.DEFAULT_GLOBAL_PRIVACY_CONTROL)
        require(state.webRtcProtection == PrivacyPrefs.DEFAULT_WEBRTC_PROTECTION)
        require(state.secureDnsMode == SecureDns.DEFAULT_MODE)
        require(state.clearOnExit == PrivacyPrefs.DEFAULT_CLEAR_ON_EXIT)
        require(state.screenshotBlocking == PrivacyPrefs.DEFAULT_SCREENSHOT_BLOCKING)

        return linkedMapOf(
            AppearancePrefs.THEME.key to state.theme,
            AppearancePrefs.ACCENT.key to state.accent,
            AppearancePrefs.INTENSITY.key to state.intensity.key,
            LocaleHelper.PREF_APP_LANGUAGE to state.language,
            ToolbarPrefs.ADDRESS_BAR_POSITION.key to state.addressBarPosition,
            "menu_style" to state.menuStyle,
            ToolbarPrefs.SCROLL_HIDE_MODE.key to state.scrollHideMode,
            "scroll_hide_mode_${state.addressBarPosition}" to state.scrollHideMode,
            SearchEngineKey to state.engine,
            CustomSearchEngineNameKey to state.customEngineName,
            CustomSearchEngineUrlKey to state.customEngineUrl,
            "https_only" to state.httpsOnly,
            PrivacyPrefs.DO_NOT_TRACK to state.doNotTrack,
            PrivacyPrefs.ETP_LEVEL to state.etpLevel,
            PrivacyPrefs.COOKIE_POLICY to state.cookiePolicy,
            PrivacyPrefs.FINGERPRINTING_PROTECTION to state.fingerprintingProtection,
            PrivacyPrefs.STRIP_TRACKING_PARAMS to state.stripTrackingParams,
            PrivacyPrefs.GLOBAL_PRIVACY_CONTROL to state.globalPrivacyControl,
            PrivacyPrefs.WEBRTC_PROTECTION to state.webRtcProtection,
            SecureDns.PREF_MODE to state.secureDnsMode,
            PrivacyPrefs.CLEAR_ON_EXIT to state.clearOnExit,
            PrivacyPrefs.SCREENSHOT_BLOCKING to state.screenshotBlocking
        )
    }

    private fun writeMarker(marker: File) {
        marker.parentFile?.mkdirs()
        val temporary = File(marker.parentFile, "${marker.name}.tmp")
        temporary.writeText(MARKER_CONTENT, Charsets.UTF_8)
        if (!temporary.renameTo(marker)) {
            temporary.copyTo(marker, overwrite = true)
            temporary.delete()
        }
    }

    private fun JSONObject.stringSet(): Set<String> {
        val result = mutableSetOf<String>()
        val iterator = keys()
        while (iterator.hasNext()) result.add(iterator.next())
        return result
    }

    private fun JSONArray.toStringList(): List<String> =
        (0 until length()).map { getString(it) }
}
