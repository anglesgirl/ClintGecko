(() => {
  "use strict";

  const NATIVE_HOST = "clintBg";
  const form = document.getElementById("search-form");
  const input = document.getElementById("search-input");
  const status = document.getElementById("status");

  function report(message, isError = false) {
    status.textContent = message;
    status.classList.toggle("error", isError);
  }

  async function callClint(action, query) {
    try {
      if (!globalThis.browser?.runtime?.sendNativeMessage) {
        throw new Error("浏览器首页桥接暂不可用，请返回后重试。");
      }
      const message = { k: "home", action };
      if (typeof query === "string") message.query = query;
      const response = await browser.runtime.sendNativeMessage(NATIVE_HOST, message);
      if (!response?.ok) throw new Error("浏览器未接受此操作，请稍后重试。");
      report("");
    } catch (error) {
      report(error instanceof Error ? error.message : "操作失败，请重试。", true);
    }
  }

  function currentQuery() {
    const query = input.value.trim();
    if (!query) {
      report("请先输入搜索内容。", true);
      input.focus();
      return null;
    }
    return query;
  }

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const query = currentQuery();
    if (query !== null) callClint("search", query);
  });

  document.getElementById("unified-search").addEventListener("click", () => {
    const query = currentQuery();
    if (query !== null) callClint("unified_search", query);
  });

  document.querySelectorAll("[data-action]").forEach((button) => {
    button.addEventListener("click", () => callClint(button.dataset.action));
  });
})();
