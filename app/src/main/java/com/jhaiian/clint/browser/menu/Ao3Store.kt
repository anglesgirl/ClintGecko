package com.jhaiian.clint.browser.menu

import android.content.Context
import androidx.preference.PreferenceManager
import org.json.JSONArray
import org.json.JSONObject

/** AO3 recent-reading + library store (prefs JSON), shared by reader and home. */
internal object Ao3Store {
    private const val RECENT_KEY = "ao3_recent_v1"
    private const val LIBRARY_KEY = "ao3_library_v1"
    private const val MAX_RECENT = 30

    private fun load(context: Context, key: String): JSONArray =
        runCatching {
            JSONArray(PreferenceManager.getDefaultSharedPreferences(context).getString(key, "[]"))
        }.getOrDefault(JSONArray())

    private fun save(context: Context, key: String, arr: JSONArray) {
        PreferenceManager.getDefaultSharedPreferences(context).edit()
            .putString(key, arr.toString()).apply()
    }

    private fun upsert(context: Context, key: String, entry: JSONObject, cap: Int) {
        val workId = entry.optString("workId")
        if (workId.isEmpty()) return
        val old = load(context, key)
        val out = JSONArray().put(entry)
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("workId") != workId && out.length() < cap) out.put(item)
        }
        save(context, key, out)
    }

    fun recordRecent(context: Context, entry: JSONObject) =
        upsert(context, RECENT_KEY, entry, MAX_RECENT)

    fun inLibrary(context: Context, workId: String): Boolean {
        val arr = load(context, LIBRARY_KEY)
        for (i in 0 until arr.length()) {
            if (arr.optJSONObject(i)?.optString("workId") == workId) return true
        }
        return false
    }

    fun setLibrary(context: Context, entry: JSONObject, add: Boolean) {
        if (add) {
            upsert(context, LIBRARY_KEY, entry, 500)
        } else {
            remove(context, "library", entry.optString("workId"))
        }
    }

    fun remove(context: Context, kind: String, workId: String) {
        val key = if (kind == "library") LIBRARY_KEY else RECENT_KEY
        val old = load(context, key)
        val out = JSONArray()
        for (i in 0 until old.length()) {
            val item = old.optJSONObject(i) ?: continue
            if (item.optString("workId") != workId) out.put(item)
        }
        save(context, key, out)
    }

    fun data(context: Context): JSONObject = JSONObject()
        .put("recent", load(context, RECENT_KEY))
        .put("library", load(context, LIBRARY_KEY))
}
