"use strict";

this.clintAddons = class extends ExtensionAPI {
  getAPI(context) {
    return {
      clintAddons: {
        async installUnsigned(path) {
          try {
            const { AddonManager } = ChromeUtils.importESModule("resource://gre/modules/AddonManager.sys.mjs");
            const file = Cc["@mozilla.org/file/local;1"].createInstance(Ci.nsIFile);
            file.initWithPath(path);
            if (!file.exists()) return { error: "missing" };
            const addon = await AddonManager.installTemporaryAddon(file);
            if (!addon) return { error: "failed" };
            return { id: addon.id, name: addon.name || addon.id };
          } catch (e) {
            return { error: String((e && e.message) || e) };
          }
        },

        // First-install seeding of the bundled uBlock Origin filter-list
        // selection. The signed XPI cannot be patched, and uBlock's own
        // first-launch defaults enable the whole "uBlock filters" group,
        // whose cosmetic rules hide the 7mm player. Writing
        // selectedFilterLists into uBlock's storage.local (the exact key
        // uBlock's loadSelectedFilterLists reads) before the user ever
        // configures it gives factory defaults without the group; the
        // caller restarts uBlock afterwards so it reloads the selection.
        // write=false only reads the current selection back for verify.
        // merge=true appends lists to the current selection instead of
        // replacing it (one-time CHN-0 addition for already-seeded
        // installs, 2026-12-17; user choices are never overwritten).
        async seedFilterLists(id, lists, write, merge, strip) {
          try {
            const { ExtensionStorageIDB } = ChromeUtils.importESModule(
              "resource://gre/modules/ExtensionStorageIDB.sys.mjs"
            );
            const { WebExtensionPolicy } = Cu.getGlobalForObject(ExtensionStorageIDB);
            const policy = WebExtensionPolicy.getByID(id);
            if (!policy || !policy.extension) return { error: "extension-not-found" };
            const principal = ExtensionStorageIDB.getStoragePrincipal(policy.extension);
            const conn = await ExtensionStorageIDB.open(principal);
            const before = await conn.get();
            const beforeLists =
              before && Array.isArray(before.selectedFilterLists)
                ? before.selectedFilterLists
                : null;
            if (write) {
              if ((merge || strip) && !beforeLists) {
                // uBlock's first-launch default selection has not
                // materialized yet; merging now would produce a
                // selection of only the merged lists. Caller retries.
                return { error: "selection-not-ready", before: null, after: null };
              }
              const next = strip
                ? beforeLists.filter(k => !lists.includes(k))
                : merge
                  ? [...new Set([...beforeLists, ...lists])]
                  : lists;
              // Also plant cachedManagedStorage adminSettings
              // (2026-12-20): the official XPI has no managed_schema,
              // so real storage.managed/adminSettings is unavailable,
              // but uBlock's vAPI.adminStorage falls back to a local
              // "cachedManagedStorage" copy and restoreAdminSettings()
              // re-applies adminSettings.selectedFilterLists into
              // storage.local at every startup, before
              // loadSelectedFilterLists reads it. That makes the seed
              // win even if uBlock's pending first-launch default save
              // overwrites selectedFilterLists after our write. The
              // cache self-wipes on that same startup
              // (cacheManagedStorage refreshes from the empty managed
              // store), so later user changes are never overwritten.
              // Strict-blocking warning page off by default (user
              // 2026-12-20): global hostname switch, preserved alongside
              // any existing switches.
              const switches = typeof before.hostnameSwitchesString === "string"
                ? before.hostnameSwitchesString : "";
              const lines = switches.split("\n").filter(l => l.trim() !== "");
              if (!lines.some(l => l.trim() === "no-strict-blocking: * true")) {
                lines.push("no-strict-blocking: * true");
              }
              await conn.set({
                selectedFilterLists: next,
                hostnameSwitchesString: lines.join("\n")
              });
            }
            const after = await conn.get();
            const afterLists =
              after && Array.isArray(after.selectedFilterLists)
                ? after.selectedFilterLists
                : null;
            return {
              before: beforeLists,
              after: afterLists,
              switches: after && typeof after.hostnameSwitchesString === "string"
                ? after.hostnameSwitchesString : ""
            };
          } catch (e) {
            return { error: String((e && e.message) || e) };
          }
        }
      }
    };
  }
};
