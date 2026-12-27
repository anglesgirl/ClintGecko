(() => {
  "use strict";
  const NATIVE_HOST = "clintBg";
  const status = document.getElementById("ao3-status");
  const q = document.getElementById("ao3-q");

  function report(msg, isError) {
    status.textContent = msg || "";
    status.classList.toggle("error", !!isError);
  }

  async function callNative(message) {
    if (!globalThis.browser?.runtime?.sendNativeMessage) {
      throw new Error("桥接暂不可用，请返回后重试。");
    }
    return browser.runtime.sendNativeMessage(NATIVE_HOST, { k: "home", ...message });
  }

  document.getElementById("ao3-search").addEventListener("submit", (e) => {
    e.preventDefault();
    const v = q.value.trim();
    if (!v) { report("请先输入搜索内容。", true); q.focus(); return; }
    location.href = "https://archiveofourown.org/works/search?work_search%5Bquery%5D=" +
      encodeURIComponent(v);
  });
  document.getElementById("ao3-tag").addEventListener("click", () => {
    const v = q.value.trim();
    if (!v) { report("请先输入标签。", true); q.focus(); return; }
    location.href = "https://archiveofourown.org/tags/" + encodeURIComponent(v) + "/works";
  });

  document.querySelectorAll("[data-action]").forEach((btn) => {
    btn.addEventListener("click", async () => {
      try {
        const res = await callNative({ action: btn.dataset.action });
        if (!res?.ok) throw new Error("浏览器未接受此操作。");
      } catch (err) {
        report(err instanceof Error ? err.message : "操作失败。", true);
      }
    });
  });

  function workCard(item, kind) {
    const card = document.createElement("div");
    card.className = "work-card";
    const link = document.createElement("a");
    link.className = "work-main";
    link.href = item.url || ("https://archiveofourown.org/works/" + item.workId);
    const title = document.createElement("span");
    title.className = "work-title";
    title.textContent = item.title || ("作品 " + item.workId);
    const sub = document.createElement("span");
    sub.className = "work-sub";
    sub.textContent = [item.author, item.chapterTitle].filter(Boolean).join(" · ");
    link.append(title, sub);
    const del = document.createElement("button");
    del.type = "button";
    del.className = "work-del";
    del.textContent = "✕";
    del.title = kind === "library" ? "移出书库" : "删除记录";
    del.addEventListener("click", async () => {
      try {
        await callNative({ action: "ao3_remove", kind, workId: String(item.workId) });
        card.remove();
        refreshEmpty();
      } catch (err) {
        report("删除失败。", true);
      }
    });
    card.append(link, del);
    return card;
  }

  function refreshEmpty() {
    for (const kind of ["recent", "library"]) {
      const list = document.getElementById(kind + "-list");
      document.getElementById(kind + "-section").hidden = !list.children.length;
    }
  }

  function renderWorks(kind, items) {
    const list = document.getElementById(kind + "-list");
    list.textContent = "";
    (items || []).forEach((item) => list.append(workCard(item, kind)));
    refreshEmpty();
  }

  function renderExtensions(data) {
    const list = document.getElementById("ext-list");
    const summary = document.getElementById("ext-summary");
    list.textContent = "";
    const exts = data.extensions || [];
    const on = exts.filter((e) => e.enabled).length;
    const ad = data.adblocker || {};
    summary.textContent = exts.length
      ? `已装 ${exts.length} 个，启用 ${on} 个`
      : "未读到已装扩展";
    if (!exts.length) {
      const p = document.createElement("p");
      p.className = "status";
      p.textContent = ad.state === "failed"
        ? "uBlock Origin 安装失败：" + (ad.detail || "未知错误") + "，点下面扩展管理查看。"
        : "uBlock Origin 随包内置，首次启动自动安装；若这里一直为空，点下面扩展管理查看状态。";
      list.append(p);
      return;
    }
    exts.forEach((ext) => {
      const card = document.createElement("div");
      card.className = "work-card";
      const main = document.createElement("span");
      main.className = "work-main";
      const title = document.createElement("span");
      title.className = "work-title";
      title.textContent = ext.name || ext.id;
      const sub = document.createElement("span");
      sub.className = "work-sub";
      sub.textContent = [ext.version, ext.enabled ? "已启用" : "未启用", ext.status]
        .filter(Boolean).join(" · ");
      main.append(title, sub);
      card.append(main);
      list.append(card);
    });
  }

  (async () => {
    try {
      const res = await callNative({ action: "ao3_data" });
      if (!res?.ok || !res.data) throw new Error("读取失败");
      renderWorks("recent", res.data.recent);
      renderWorks("library", res.data.library);
      renderExtensions(res.data);
    } catch (err) {
      document.getElementById("ext-summary").textContent = "读取失败";
      report("书库/插件状态读取失败，返回首页重试。", true);
    }
  })();
})();
