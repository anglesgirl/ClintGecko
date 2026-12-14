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
        throw new Error("Clint's extension bridge is unavailable.");
      }
      const message = { k: "home", action };
      if (typeof query === "string") message.query = query;
      const response = await browser.runtime.sendNativeMessage(NATIVE_HOST, message);
      if (!response?.ok) throw new Error("Clint did not accept that homepage action.");
      report("");
    } catch (error) {
      report(error instanceof Error ? error.message : "The browser action failed. Try again.", true);
    }
  }

  form.addEventListener("submit", (event) => {
    event.preventDefault();
    const query = input.value.trim();
    if (!query) {
      report("Enter a search term or web address.", true);
      input.focus();
      return;
    }
    callClint("search", query);
  });

  document.querySelectorAll("[data-action]").forEach((button) => {
    button.addEventListener("click", () => callClint(button.dataset.action));
  });
})();
