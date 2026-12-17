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
        async seedFilterLists(id, lists, write, merge) {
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
              const next = merge
                ? [...new Set([...(beforeLists || []), ...lists])]
                : lists;
              await conn.set({ selectedFilterLists: next });
            }
            const after = await conn.get();
            const afterLists =
              after && Array.isArray(after.selectedFilterLists)
                ? after.selectedFilterLists
                : null;
            return { before: beforeLists, after: afterLists };
          } catch (e) {
            return { error: String((e && e.message) || e) };
          }
        }
      }
    };
  }
};
