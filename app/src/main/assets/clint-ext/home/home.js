(() => {
  "use strict";

  const NATIVE_HOST = "clintBg";
  const form = document.getElementById("search-form");
  const input = document.getElementById("search-input");
  const status = document.getElementById("status");
  const resultsPanel = document.getElementById("search-results");
  const sourceControls = document.getElementById("search-source-controls");
  const sourceResults = document.getElementById("search-source-results");
  const searchSummary = document.getElementById("search-summary");
  const searchHeading = document.getElementById("search-results-heading");

  const MAX_HTML_BYTES = 3 * 1024 * 1024;
  const MAX_VISIBLE_RESULTS = 20;
  const REQUEST_TIMEOUT_MS = 18000;
  const EMPTY_MARKERS = ["no results", "no result", "未找到", "没有结果", "无结果", "検索結果がありません"];
  const fc2Code = /^FC2[-_ ]*(?:PPV[-_ ]*)?(\d{5,10})$/i;
  const regularCode = /^([A-Z]{2,10})[-_ ]?(\d{1,10}(?:-\d{2,5})?)$/i;
  const codeInText = /(?<![A-Z0-9])([A-Z]{2,10})[-_ ]?(\d{1,10}(?:-\d{2,5})?)(?![A-Z0-9])/i;
  const fc2InText = /(?<![A-Z0-9])FC2[-_ ]*(?:PPV[-_ ]*)?(\d{5,10})(?![A-Z0-9])/i;
  const sites = [
    { id: "missav", name: "MissAV", host: "missav.ws", makeUrl: q => `https://missav.ws/search/${encodePath(q)}`, linkSelector: ".thumbnail a[href], .video-item a[href]", cardSelector: ".thumbnail, .video-item", detailPath: /^\/(?!(?:search|tags?|categories|category|actresses|actors|makers|genres|login|register)\/)(?:[a-z0-9-]{1,16}\/)?(?=[a-z0-9-]*[0-9])[a-z0-9]+(?:-[a-z0-9]+)+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "jable", name: "Jable.TV", host: "jable.tv", makeUrl: q => `https://jable.tv/search/${encodePath(q)}/`, linkSelector: ".video-img-box a[href], a.video-img-box[href], .video-item a[href], a[href*='/videos/']", cardSelector: ".video-img-box, .video-item", detailPath: /^\/videos\/[^/]+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "avjoy", name: "AvJoy", host: "avjoy.me", makeUrl: q => `https://avjoy.me/search/videos/${encodePath(q)}`, linkSelector: ".content-row .content-info a[href]", cardSelector: ".content-row", detailPath: /^\/videos?\/(?:[0-9]+\/)?[^/]+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "pigav", name: "PigAV", host: "pigav.com", makeUrl: q => `https://pigav.com/search?search=${encodeParam(q)}&searchTarget=local`, apiUrl: q => `https://pigav.com/api/v1/search/videos?search=${encodeParam(q)}&searchTarget=local&start=0&count=20`, linkSelector: "a[href*='/w/'], a[href*='/videos/watch/']", cardSelector: ".video-item, .video, .thumbnail", detailPath: /^\/(?:w\/[^/]+|videos?\/watch\/[^/]+|videos?\/[^/]+)\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "avtoday", name: "AVToday", host: "avtoday.io", makeUrl: q => `https://avtoday.io/search?s=${encodeParam(q)}`, linkSelector: ".thumbnail a[href], .video-item a[href]", cardSelector: ".thumbnail, .video-item", detailPath: /^\/(?:[a-z0-9_-]+\/)?videos?\/[^/]+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "javhd", name: "JavHDPorn", host: "javhdporn.net", makeUrl: q => `https://www.javhdporn.net/?s=${encodeParam(q)}`, linkSelector: "article a[href], .video-item a[href]", cardSelector: "article, .video-item", detailPath: /^\/(?:videos?\/|zh\/(?:[^/]+\/)?videos?\/)?[^/]+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "7mmtv", name: "7MMTV", host: "7mmtv.sx", makeUrl: q => `https://7mmtv.sx/zh/searchall_search/all/${encodePath(q)}/1.html`, linkSelector: "a[href*='_content/']", cardSelector: ".video, .item, li, .thumbnail", detailPath: /^\/(?:[a-z]+\/)?[a-z_]+_content\/[0-9]+\/[^/]+\.html$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "avple", name: "Avple", host: "avple.tv", makeUrl: q => `https://avple.tv/search?key=${encodeParam(q)}`, linkSelector: "a[href*='/video/']", cardSelector: ".video-item, .video, .card", detailPath: /^\/video\/[^/]+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "whos", name: "Whos.tv", host: "whos.tv", makeUrl: q => `https://whos.tv/result?search=${encodeParam(q)}`, linkSelector: "a[href*='/videos/']", cardSelector: ".video-item, .video, .card", detailPath: /^\/videos\/[^/]+\/?$/i, emptySelector: ".search-results .no-results, .search-results .no-result" },
    { id: "javday", name: "JAVDAY", host: "javday.app", makeUrl: q => `https://javday.app/search/wd/${encodePath(q)}/`, linkSelector: "a.videoBox[href], section.sectionContent .videoGroup a[href*='/videos/']", cardSelector: ".videoBox, .col-style, .video-wrapper", detailPath: /^\/videos\/[^/]+\/?$/i, emptySelector: ".search-results .no-results" },
    { id: "supjav", name: "SUPJAV", host: "supjav.com", makeUrl: q => `https://supjav.com/?s=${encodeParam(q)}`, linkSelector: ".post a.img[href], .post h3 a[href]", cardSelector: ".post", detailPath: /^\/(?:zh\/|en\/|ja\/)?[0-9]+\.html$/i, emptySelector: ".no-results" },
    { id: "javrate", name: "JavRate", host: "javrate.com", makeUrl: q => `https://www.javrate.com/search/a%E7%89%87/${encodePath(q.toLowerCase())}/?tab=movie`, linkSelector: ".mgn-item a.movie-card-link[href]", cardSelector: ".mgn-item", detailPath: /^\/movie\/detail\/[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}\.html$/i, emptySelector: ".search-page .search-stats-detail" },
    { id: "rou_video", name: "ROU · 影片", host: "rou.video", rou: true, makeUrl: q => `https://rou.video/search?q=${encodeParam(q)}`, linkSelector: "main a.group[href^='/v/']", cardSelector: "a.group", detailPath: /^\/v\/[A-Za-z0-9_-]+\/?$/, emptySelector: "main h2" },
    { id: "rou_series", name: "ROU · 影集", host: "rou.video", rou: true, makeUrl: q => `https://rou.video/search?q=${encodeParam(q)}&tab=series`, linkSelector: "main a.group[href^='/s/']", cardSelector: "a.group", detailPath: /^\/s\/[A-Za-z0-9_-]+\/?$/, emptySelector: "main h2" }
  ];

  let generation = 0;
  let activeQuery = "";
  let selectedSites = [];
  const controllers = new Map();
  const cards = new Map();
  const results = new Map();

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
    if (/[\u0000-\u001f\u007f]/.test(query)) {
      report("搜索内容包含不可用字符。", true);
      input.focus();
      return null;
    }
    return query;
  }

  function encodePath(value) {
    return encodeURIComponent(value);
  }

  function encodeParam(value) {
    return encodeURIComponent(value).replace(/%20/g, "+");
  }

  function normalizeCode(value) {
    const query = value.trim();
    const fc2 = fc2Code.exec(query);
    if (fc2) return `FC2-PPV-${fc2[1]}`;
    const regular = regularCode.exec(query);
    if (regular) return `${regular[1].toUpperCase()}-${regular[2]}`;
    return null;
  }

  function compactCode(value) {
    return value.toUpperCase().replace(/[^A-Z0-9]/g, "");
  }

  function extractCode(value) {
    const fc2 = fc2InText.exec(value);
    if (fc2) return `FC2-PPV-${fc2[1]}`;
    const regular = codeInText.exec(value);
    if (regular) return `${regular[1].toUpperCase()}-${regular[2]}`;
    return null;
  }

  function allowsUrl(raw, site) {
    let url;
    try { url = new URL(raw); } catch (_) { return false; }
    if (!(url.protocol === "https:" || url.protocol === "http:") || url.username || url.password) return false;
    if ((url.protocol === "https:" && url.port && url.port !== "443") ||
        (url.protocol === "http:" && url.port && url.port !== "80")) return false;
    const host = url.hostname.toLowerCase();
    const root = site.host.toLowerCase();
    if (site.rou) {
      return host === "rou.video" || host.endsWith(".rou.video") ||
        /^(?:www\.)?rouv[a-z][0-9]+\.xyz$/.test(host) || host === root || host.endsWith(`.${root}`);
    }
    return host === root || host.endsWith(`.${root}`);
  }

  function createSourceControls() {
    const fragment = document.createDocumentFragment();
    sites.forEach(site => {
      const label = document.createElement("label");
      label.className = "source-option";
      const checkbox = document.createElement("input");
      checkbox.type = "checkbox";
      checkbox.checked = true;
      checkbox.dataset.sourceId = site.id;
      const name = document.createElement("span");
      name.textContent = site.name;
      label.append(checkbox, name);
      fragment.append(label);
    });
    sourceControls.replaceChildren(fragment);
  }

  function makeCard(site) {
    const card = document.createElement("article");
    card.className = "source-result";
    const head = document.createElement("div");
    head.className = "source-result-head";
    const title = document.createElement("h3");
    title.textContent = site.name;
    const retry = document.createElement("button");
    retry.type = "button";
    retry.className = "retry-button";
    retry.textContent = "重试";
    head.append(title, retry);
    const state = document.createElement("p");
    state.className = "source-result-state";
    state.setAttribute("role", "status");
    const list = document.createElement("div");
    list.className = "source-result-list";
    card.append(head, state, list);
    retry.addEventListener("click", () => runSource(site, generation));
    return { card, retry, state, list };
  }

  function updateSummary() {
    const completed = results.size;
    const total = selectedSites.length;
    const count = Array.from(results.values()).reduce((sum, result) => sum + result.items.length, 0);
    const running = completed < total;
    searchSummary.textContent = total === 0 ? "尚未开始搜索。" :
      `已完成 ${completed} / ${total} 个来源 · 找到 ${count} 条${running ? " · 其他来源仍在查询" : ""}`;
    if (!running && total > 0) report(`综合搜索完成：${count} 条结果，${total} 个来源已返回。`);
  }

  function renderResult(site, result, requestGeneration, controller) {
    if (requestGeneration !== generation || controllers.get(site.id) !== controller) return;
    const card = cards.get(site.id);
    if (!card) return;
    results.set(site.id, result);
    card.retry.disabled = false;
    card.state.textContent = result.message;
    card.state.className = `source-result-state ${result.status.toLowerCase()}`;
    card.list.replaceChildren();
    result.items.slice(0, MAX_VISIBLE_RESULTS).forEach(item => {
      const link = document.createElement("a");
      link.className = "source-result-link";
      link.href = item.url;
      link.rel = "noopener noreferrer";
      if (item.imageUrl) {
        const image = document.createElement("img");
        image.className = "source-result-image";
        image.alt = "";
        image.loading = "lazy";
        image.decoding = "async";
        image.referrerPolicy = "no-referrer";
        image.addEventListener("error", () => {
          image.remove();
          link.classList.add("no-image");
        }, { once: true });
        link.append(image);
        image.src = item.imageUrl;
      } else {
        link.classList.add("no-image");
      }
      const content = document.createElement("div");
      content.className = "source-result-content";
      const title = document.createElement("span");
      title.className = "source-result-title";
      title.textContent = item.title;
      content.append(title);
      if (item.code && !item.title.toLowerCase().includes(item.code.toLowerCase())) {
        const code = document.createElement("span");
        code.className = "source-result-code";
        code.textContent = `番号：${item.code}`;
        content.append(code);
      }
      link.append(content);
      card.list.append(link);
    });
    if (result.items.length > MAX_VISIBLE_RESULTS) {
      const more = document.createElement("p");
      more.className = "source-result-more";
      more.textContent = `另有 ${result.items.length - MAX_VISIBLE_RESULTS} 条结果未显示。`;
      card.list.append(more);
    }
    if (result.actionUrl && allowsUrl(result.actionUrl, site)) {
      const openSource = document.createElement("a");
      openSource.className = "source-open-link";
      openSource.href = result.actionUrl;
      openSource.target = "_blank";
      openSource.rel = "noopener";
      openSource.textContent = result.actionLabel || "在新标签打开来源搜索页";
      card.list.append(openSource);
    }
    updateSummary();
  }

  function textOf(element, selector) {
    return element.querySelector(selector)?.textContent?.trim() || "";
  }

  function imageUrlOf(card, anchor, baseUrl) {
    const image = anchor.querySelector("img") || card.querySelector("img");
    if (!image) return "";
    const srcset = image.getAttribute("data-srcset") || image.getAttribute("srcset") || "";
    const srcsetCandidate = srcset.split(",").map(part => part.trim().split(/\s+/)[0]).filter(Boolean).pop() || "";
    const candidates = [
      image.getAttribute("data-src"),
      image.getAttribute("data-lazy-src"),
      image.getAttribute("data-original"),
      image.getAttribute("data-original-src"),
      srcsetCandidate,
      image.getAttribute("src")
    ];
    for (const candidate of candidates) {
      if (!candidate) continue;
      try {
        const url = new URL(candidate.trim(), baseUrl);
        if (url.protocol !== "https:" || url.username || url.password || (url.port && url.port !== "443")) continue;
        url.hash = "";
        return url.href;
      } catch (_) {}
    }
    return "";
  }

  function insideChrome(element) {
    let current = element;
    while (current && !["body", "html"].includes(current.tagName.toLowerCase())) {
      if (["nav", "header", "footer"].includes(current.tagName.toLowerCase()) || current.classList.contains("advertisement")) return true;
      const style = (current.getAttribute("style") || "").toLowerCase().replace(/\s/g, "");
      if (style.includes("display:none") || style.includes("visibility:hidden")) return true;
      current = current.parentElement;
    }
    return false;
  }

  function parsePage(html, baseUrl, query, site) {
    const documentPage = new DOMParser().parseFromString(html, "text/html");
    const emptyText = Array.from(documentPage.querySelectorAll(site.emptySelector))
      .map(element => element.textContent || "").join(" ").toLowerCase();
    if (emptyText && EMPTY_MARKERS.some(marker => emptyText.includes(marker))) {
      return { status: "EMPTY", items: [], message: "来源提示没有搜索结果。" };
    }
    const javdayResultsGroup = site.id === "javday"
      ? documentPage.querySelector("section.sectionContent .videoGroup")
      : null;
    if (javdayResultsGroup && documentPage.querySelectorAll("section.sectionContent .videoGroup a[href*='/videos/']").length === 0) {
      return { status: "EMPTY", items: [], message: "JAVDAY 当前搜索没有匹配结果。" };
    }
    const queryCode = normalizeCode(query);
    const found = new Map();
    documentPage.querySelectorAll(site.linkSelector).forEach(anchor => {
      let url;
      try { url = new URL(anchor.getAttribute("href") || "", baseUrl); } catch (_) { return; }
      if (!allowsUrl(url.href, site) || !site.detailPath.test(url.pathname) || insideChrome(anchor)) return;
      const card = anchor.closest(site.cardSelector) || anchor;
      const title = [
        anchor.getAttribute("title") || "",
        textOf(card, ".title, .video-title, .video-name, .content-title, h2, h3, h4"),
        anchor.querySelector("img[alt]")?.getAttribute("alt") || "",
        card.querySelector("img[alt]")?.getAttribute("alt") || "",
        anchor.textContent || ""
      ].map(value => value.trim()).find(Boolean) || "";
      if (!title) return;
      const codeEvidence = site.id === "rou_video"
        ? Array.from(card.querySelectorAll("span.truncate")).map(element => element.textContent || "").join(" ")
        : "";
      const code = extractCode(`${title} ${url.href} ${codeEvidence}`);
      if (queryCode && (!code || compactCode(code) !== compactCode(queryCode))) return;
      const imageUrl = imageUrlOf(card, anchor, baseUrl);
      url.hash = "";
      if (!found.has(url.href)) found.set(url.href, { title, url: url.href, code, imageUrl });
    });
    if (found.size === 0) {
      const hadCandidateLinks = documentPage.querySelectorAll(site.linkSelector).length > 0;
      if (queryCode && hadCandidateLinks) {
        return { status: "EMPTY", items: [], message: "页面有结果，但没有符合的精确番号。" };
      }
      return { status: "PARSE_ERROR", items: [], message: "未找到可识别的结果卡片；来源可能要求验证或页面结构已变更。" };
    }
    const items = Array.from(found.values());
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果。` };
  }

  function parsePigAv(payload, query, site) {
    if (!payload || !Array.isArray(payload.data)) {
      return { status: "PARSE_ERROR", items: [], message: "PigAV 搜索接口没有返回可识别的视频数据。" };
    }
    if (payload.data.length === 0) {
      return { status: "EMPTY", items: [], message: "PigAV 当前搜索没有匹配结果。" };
    }
    const queryCode = normalizeCode(query);
    const found = new Map();
    payload.data.forEach(video => {
      if (!video || typeof video !== "object") return;
      const uuid = String(video.uuid || "");
      if (!/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(uuid)) return;
      const title = String(video.name || "").trim();
      if (!title) return;
      const url = new URL(`/w/${uuid}`, `https://${site.host}`);
      if (!allowsUrl(url.href, site) || !site.detailPath.test(url.pathname)) return;
      const code = extractCode(`${title} ${video.url || ""} ${video.originalUrl || ""}`);
      if (queryCode && (!code || compactCode(code) !== compactCode(queryCode))) return;
      let imageUrl = "";
      for (const candidate of [video.thumbnailPath, video.thumbnailUrl]) {
        if (typeof candidate !== "string" || !candidate.trim()) continue;
        try {
          const image = new URL(candidate, `https://${site.host}`);
          if (image.protocol !== "https:" || !allowsUrl(image.href, site)) continue;
          image.hash = "";
          imageUrl = image.href;
          break;
        } catch (_) {}
      }
      if (!found.has(url.href)) found.set(url.href, { title, url: url.href, code, imageUrl });
    });
    if (found.size === 0) {
      return queryCode
        ? { status: "EMPTY", items: [], message: "页面有结果，但没有符合的精确番号。" }
        : { status: "PARSE_ERROR", items: [], message: "PigAV 返回视频数据，但没有可用的标题或安全链接。" };
    }
    const items = Array.from(found.values());
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果。` };
  }

  function cloudflareChallengeResult(site, query, httpStatus = 0) {
    const openUrl = site.makeUrl(query);
    return {
      status: "NETWORK_ERROR",
      items: [],
      message: `来源返回 Cloudflare 浏览器验证页${httpStatus ? `（HTTP ${httpStatus}）` : ""}；先打开搜索页完成验证，再返回重试。`,
      actionUrl: allowsUrl(openUrl, site) ? openUrl : "",
      actionLabel: "在新标签打开来源搜索页"
    };
  }

  async function fetchAndParse(site, query, signal) {
    const normalizedQuery = normalizeCode(query) || query.trim();
    const openUrl = site.makeUrl(normalizedQuery);
    const requestUrl = site.apiUrl ? site.apiUrl(normalizedQuery) : openUrl;
    if (!allowsUrl(requestUrl, site)) {
      return { status: "PARSE_ERROR", items: [], message: "搜索网址不在允许的来源域名。" };
    }
    const response = await fetch(requestUrl, { signal, cache: "no-store", credentials: "include" });
    const finalUrl = response.url || requestUrl;
    if (!allowsUrl(finalUrl, site)) {
      return { status: "NETWORK_ERROR", items: [], message: "来源跳转到其他域名，未显示结果。" };
    }
    if (response.status === 403) {
      const errorPage = await response.clone().text().catch(() => "");
      if (/Just a moment|__cf_chl_|__CF\$cv\$params|challenge-platform|cf-browser-verification/i.test(errorPage)) {
        return cloudflareChallengeResult(site, normalizedQuery, response.status);
      }
    }
    if (response.status === 429) {
      return { status: "NETWORK_ERROR", items: [], message: "来源暂时限制查询，请稍后重试。" };
    }
    if (!response.ok) {
      return { status: "NETWORK_ERROR", items: [], message: `来源返回 HTTP ${response.status}。` };
    }
    const contentType = response.headers.get("content-type") || "";
    if (site.id === "pigav") {
      if (!contentType.toLowerCase().includes("json")) {
        return { status: "PARSE_ERROR", items: [], message: "PigAV 搜索接口未返回 JSON 视频数据。" };
      }
      const jsonText = await response.text();
      if (new TextEncoder().encode(jsonText).byteLength > MAX_HTML_BYTES) {
        return { status: "PARSE_ERROR", items: [], message: "PigAV 搜索数据超过安全解析上限。" };
      }
      let payload;
      try { payload = JSON.parse(jsonText); } catch (_) {
        return { status: "PARSE_ERROR", items: [], message: "PigAV 搜索接口返回了无效 JSON。" };
      }
      return parsePigAv(payload, query, site);
    }
    if (contentType && !contentType.toLowerCase().includes("html")) {
      return { status: "PARSE_ERROR", items: [], message: "来源未返回 HTML 搜索页。" };
    }
    const contentLength = Number(response.headers.get("content-length"));
    if (Number.isFinite(contentLength) && contentLength > MAX_HTML_BYTES) {
      return { status: "PARSE_ERROR", items: [], message: "搜索页超过安全解析上限。" };
    }
    const html = await response.text();
    if (!html.trim()) return { status: "PARSE_ERROR", items: [], message: "来源没有返回页面内容。" };
    if (new TextEncoder().encode(html).byteLength > MAX_HTML_BYTES) {
      return { status: "PARSE_ERROR", items: [], message: "搜索页超过安全解析上限。" };
    }
    if (/<title[^>]*>\s*(?:Just a moment|Attention Required|Checking your browser)/i.test(html) ||
        /id=["'](?:cf-chl-widget|cf-challenge-running|cf-browser-verification)["']/i.test(html)) {
      return cloudflareChallengeResult(site, normalizedQuery);
    }
    return parsePage(html, finalUrl, query, site);
  }

  async function runSource(site, requestGeneration) {
    controllers.get(site.id)?.abort();
    const controller = new AbortController();
    controllers.set(site.id, controller);
    results.delete(site.id);
    const card = cards.get(site.id);
    if (card) {
      card.state.textContent = "正在使用 Gecko 网络查询…";
      card.state.className = "source-result-state running";
      card.retry.disabled = true;
      card.list.replaceChildren();
    }
    updateSummary();
    const timeout = setTimeout(() => controller.abort(), REQUEST_TIMEOUT_MS);
    try {
      const result = await fetchAndParse(site, activeQuery, controller.signal);
      renderResult(site, result, requestGeneration, controller);
    } catch (error) {
      if (requestGeneration !== generation || controllers.get(site.id) !== controller) return;
      const timedOut = error?.name === "AbortError";
      const openUrl = site.id === "avjoy" ? site.makeUrl(normalizeCode(activeQuery) || activeQuery.trim()) : "";
      const result = {
        status: timedOut ? "TIMEOUT" : "NETWORK_ERROR",
        items: [],
        message: timedOut ? "连接超时，可打开 AvJoy 搜索页确认是否可访问，或重试。" : "Gecko 网络访问失败；请检查网络或稍后重试。",
        actionUrl: allowsUrl(openUrl, site) ? openUrl : "",
        actionLabel: "直接打开 AvJoy 搜索页"
      };
      renderResult(site, result, requestGeneration, controller);
    } finally {
      clearTimeout(timeout);
      if (controllers.get(site.id) === controller) controllers.delete(site.id);
    }
  }

  function searchAll(query) {
    const selected = Array.from(sourceControls.querySelectorAll("input[type=checkbox]:checked"))
      .map(checkbox => sites.find(site => site.id === checkbox.dataset.sourceId))
      .filter(Boolean);
    if (selected.length === 0) {
      report("请至少选择一个搜索来源。", true);
      return;
    }
    generation++;
    controllers.forEach(controller => controller.abort());
    controllers.clear();
    results.clear();
    cards.clear();
    activeQuery = query;
    selectedSites = selected;
    const thisGeneration = generation;
    sourceResults.replaceChildren();
    searchHeading.textContent = `综合搜索：${query}`;
    resultsPanel.hidden = false;
    selected.forEach(site => {
      const card = makeCard(site);
      cards.set(site.id, card);
      sourceResults.append(card.card);
    });
    searchSummary.textContent = `正在通过 Gecko 网络查询 ${selected.length} 个来源…`;
    report(`正在从 ${selected.length} 个所选来源搜索…`);
    selected.forEach(site => runSource(site, thisGeneration));
    resultsPanel.scrollIntoView({ behavior: "smooth", block: "start" });
  }

  function closeResults() {
    generation++;
    controllers.forEach(controller => controller.abort());
    controllers.clear();
    resultsPanel.hidden = true;
    report("");
  }

  function selectedCheckboxes() {
    return sourceControls.querySelectorAll("input[type=checkbox]");
  }

  createSourceControls();
  document.getElementById("search-select-all").addEventListener("click", () => {
    selectedCheckboxes().forEach(checkbox => { checkbox.checked = true; });
  });
  document.getElementById("search-select-none").addEventListener("click", () => {
    selectedCheckboxes().forEach(checkbox => { checkbox.checked = false; });
  });
  document.getElementById("search-close-results").addEventListener("click", closeResults);

  form.addEventListener("submit", event => {
    event.preventDefault();
    const query = currentQuery();
    if (query !== null) callClint("search", query);
  });

  document.getElementById("unified-search").addEventListener("click", () => {
    const query = currentQuery();
    if (query !== null) searchAll(query);
  });

  document.querySelectorAll("[data-action]").forEach(button => {
    button.addEventListener("click", () => callClint(button.dataset.action));
  });
})();
