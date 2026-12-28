/* 谷歌登录记录器（诊断专用，默认关闭）。
 *
 * 用途：用户在 Clint 里亲自完成一次谷歌登录，扩展记录全过程的网络请求，
 * 供 Han1meViewer 登录转发实现对照真实域名/跳转链/Cookie 名单。
 *
 * 隐私规则（硬性）：
 * - 只记：时间、method、host、脱敏路径、资源类型、状态码、重定向来源→目标
 *   （host+路径）、发起方 host（originUrl 能拿到时）、是否主框架、Cookie 名单。
 * - 绝不记：密码、表单输入值、Cookie 值、Authorization、OAuth code/token 值。
 * - URL 的 query 只保留参数名（值一律抹掉），路径里看起来像邮箱/长随机串的
 *   段落做脱敏；fragment 直接丢弃。
 * - Set-Cookie 只能拿到响应头里的完整头——本扩展只取每条的 cookie 名，
 *   值与属性细节（Path/SameSite 等）只记属性名集合，不记值。
 * - 默认关闭：storage 里的 recording 标志为 false 时所有监听直接返回；
 *   记录上限 5000 条，超出后停止追加并在导出中标注 truncated。
 */
(function () {
  "use strict";

  var MAX_RECORDS = 5000;
  var STORAGE_KEY = "glr_state_v1";

  var state = {
    recording: false,
    startedAt: null,
    records: [],
    truncated: false,
  };

  function loadState() {
    return browser.storage.local.get(STORAGE_KEY).then(function (saved) {
      var s = saved && saved[STORAGE_KEY];
      if (s && typeof s.recording === "boolean") {
        state.recording = s.recording;
        state.startedAt = s.startedAt || null;
        state.records = Array.isArray(s.records) ? s.records : [];
        state.truncated = !!s.truncated;
      }
      return state;
    });
  }

  function saveState() {
    var payload = {};
    payload[STORAGE_KEY] = {
      recording: state.recording,
      startedAt: state.startedAt,
      records: state.records,
      truncated: state.truncated,
    };
    return browser.storage.local.set(payload);
  }

  // ---- 脱敏 ----
  var EMAIL_RE = /[^/\s"'<>]+@[^/\s"'<>]+\.[^/\s"'<>]+/g;
  var LONG_TOKEN_RE = /[A-Za-z0-9_\-]{32,}/g;

  function redactSegment(seg) {
    return seg
      .replace(EMAIL_RE, "[邮箱]")
      .replace(LONG_TOKEN_RE, "[长串]");
  }

  function redactPath(rawPath) {
    if (!rawPath) return "/";
    var parts = rawPath.split("/");
    for (var i = 0; i < parts.length; i++) {
      parts[i] = redactSegment(parts[i]);
    }
    return parts.join("/");
  }

  /* 返回 {host, path, queryNames}：query 只留参数名列表，值全部抹掉。 */
  function parseUrl(url) {
    try {
      var u = new URL(url);
      var queryNames = [];
      u.searchParams.forEach(function (_v, k) { queryNames.push(k); });
      return {
        host: u.hostname || "",
        path: redactPath(u.pathname || "/"),
        queryNames: queryNames,
      };
    } catch (e) {
      return { host: "", path: "[无法解析]", queryNames: [] };
    }
  }

  function hostOf(url) {
    if (!url) return null;
    try {
      return new URL(url).hostname || null;
    } catch (e) {
      return null;
    }
  }

  /* 只取 cookie 名单：从请求 Cookie 头 / 响应 Set-Cookie 头提取名称，
     值一律丢弃。 */
  function cookieNamesFromHeader(value, isSetCookie) {
    if (!value) return [];
    var names = [];
    var chunks = isSetCookie ? value.split(/,(?=\s*[^;,=\s]+?=)/) : [value];
    chunks.forEach(function (chunk) {
      var first = chunk.split(";")[0];
      var eq = first.indexOf("=");
      var name = (eq >= 0 ? first.substring(0, eq) : first).trim();
      if (name) names.push(name);
    });
    return names;
  }

  function headerValue(headers, name) {
    if (!headers) return null;
    var lower = name.toLowerCase();
    for (var i = 0; i < headers.length; i++) {
      if ((headers[i].name || "").toLowerCase() === lower) {
        return headers[i].value || "";
      }
    }
    return null;
  }

  function setCookieNames(headers) {
    if (!headers) return [];
    var names = [];
    headers.forEach(function (h) {
      if ((h.name || "").toLowerCase() === "set-cookie") {
        names = names.concat(cookieNamesFromHeader(h.value || "", true));
      }
    });
    return names;
  }

  /* Set-Cookie 属性名集合（只记属性名如 Path/Secure/SameSite，不记值），
     用于判断 __Host-/__Secure- 前缀等拒收条件是否成立。 */
  function setCookieAttrNames(headers) {
    if (!headers) return [];
    var attrs = [];
    headers.forEach(function (h) {
      if ((h.name || "").toLowerCase() !== "set-cookie") return;
      var parts = (h.value || "").split(";");
      for (var i = 1; i < parts.length; i++) {
        var attr = parts[i].split("=")[0].trim();
        if (attr) attrs.push(attr);
      }
    });
    return attrs;
  }

  // ---- 记录 ----
  var byRequestId = {};

  function pushRecord(rec) {
    if (!state.recording) return;
    if (state.records.length >= MAX_RECORDS) {
      if (!state.truncated) {
        state.truncated = true;
        saveState();
      }
      return;
    }
    state.records.push(rec);
    // 轻量落盘：批量小、频率低（登录页请求量小），直接存。
    saveState();
  }

  function onBeforeRequest(details) {
    if (!state.recording) return;
    var parsed = parseUrl(details.url);
    var rec = {
      t: new Date(details.timeStamp).toISOString(),
      phase: "request",
      method: details.method,
      host: parsed.host,
      path: parsed.path,
      queryNames: parsed.queryNames,
      type: details.type,
      mainFrame: details.type === "main_frame",
      initiatorHost: hostOf(details.originUrl),
      tabId: details.tabId,
    };
    byRequestId[details.requestId] = rec;
    pushRecord(rec);
  }

  function onHeadersReceived(details) {
    if (!state.recording) return;
    var parsed = parseUrl(details.url);
    var rec = byRequestId[details.requestId] || {
      t: new Date(details.timeStamp).toISOString(),
      phase: "response",
      method: details.method,
      host: parsed.host,
      path: parsed.path,
      queryNames: parsed.queryNames,
      type: details.type,
      mainFrame: details.type === "main_frame",
      initiatorHost: hostOf(details.originUrl),
      tabId: details.tabId,
    };
    rec.phase = "response";
    rec.statusCode = details.statusCode;
    var location = headerValue(details.responseHeaders, "location");
    if (location) {
      var target = parseUrl(new URL(location, details.url).toString());
      rec.redirectTo = target.host + target.path;
    }
    rec.setCookieNames = setCookieNames(details.responseHeaders);
    rec.setCookieAttrs = setCookieAttrNames(details.responseHeaders);
    rec.upCookieNames = cookieNamesFromHeader(
      headerValue(details.requestHeaders, "cookie"), false);
    if (!byRequestId[details.requestId]) {
      byRequestId[details.requestId] = rec;
      pushRecord(rec);
    } else {
      saveState();
    }
  }

  function onCompleted(details) {
    if (!state.recording) return;
    var rec = byRequestId[details.requestId];
    if (rec) {
      rec.phase = "completed";
      if (typeof details.statusCode === "number") rec.statusCode = details.statusCode;
      rec.error = details.error || null;
      saveState();
    }
    delete byRequestId[details.requestId];
  }

  function onErrorOccurred(details) {
    if (!state.recording) return;
    var rec = byRequestId[details.requestId];
    if (rec) {
      rec.phase = "error";
      rec.error = details.error || null;
      saveState();
    } else {
      var parsed = parseUrl(details.url);
      pushRecord({
        t: new Date(details.timeStamp).toISOString(),
        phase: "error",
        method: details.method,
        host: parsed.host,
        path: parsed.path,
        queryNames: parsed.queryNames,
        type: details.type,
        mainFrame: details.type === "main_frame",
        initiatorHost: hostOf(details.originUrl),
        tabId: details.tabId,
        error: details.error || null,
      });
    }
    delete byRequestId[details.requestId];
  }

  // cookies API 侧名单（只名）：记录开始时快照 google 相关域的 cookie 名，
  // 结束时再快照一次，用导出时的快照对比登录前后变化。
  function snapshotCookies() {
    var domains = [
      "accounts.google.com", ".google.com", "google.com",
      ".googleapis.com", ".gstatic.com", ".googleusercontent.com",
    ];
    var seen = {};
    var jobs = domains.map(function (d) {
      return browser.cookies.getAll({ domain: d }).catch(function () { return []; });
    });
    return Promise.all(jobs).then(function (lists) {
      var out = [];
      lists.forEach(function (list) {
        (list || []).forEach(function (c) {
          var key = c.domain + "|" + c.name;
          if (!seen[key]) {
            seen[key] = true;
            out.push({
              domain: c.domain,
              name: c.name,
              hostOnly: !!c.hostOnly,
              secure: !!c.secure,
              httpOnly: !!c.httpOnly,
              path: c.path || "/",
            });
          }
        });
      });
      out.sort(function (a, b) {
        return (a.domain + a.name) < (b.domain + b.name) ? -1 : 1;
      });
      return out;
    });
  }

  // ---- 消息（popup 控制） ----
  browser.runtime.onMessage.addListener(function (msg) {
    if (!msg || typeof msg !== "object") return undefined;
    switch (msg.cmd) {
      case "start":
        state.records = [];
        state.truncated = false;
        state.recording = true;
        state.startedAt = new Date().toISOString();
        byRequestId = {};
        return saveState().then(function () {
          return snapshotCookies().then(function (snap) {
            state.startCookies = snap;
            return saveState();
          });
        }).then(function () {
          return { ok: true, startedAt: state.startedAt };
        });
      case "stop":
        state.recording = false;
        return saveState().then(function () {
          return snapshotCookies().then(function (snap) {
            state.endCookies = snap;
            return saveState();
          });
        }).then(function () {
          return {
            ok: true,
            count: state.records.length,
            truncated: state.truncated,
          };
        });
      case "clear":
        state.records = [];
        state.truncated = false;
        state.startCookies = null;
        state.endCookies = null;
        return saveState().then(function () { return { ok: true }; });
      case "status":
        return Promise.resolve({
          recording: state.recording,
          startedAt: state.startedAt,
          count: state.records.length,
          truncated: state.truncated,
          maxRecords: MAX_RECORDS,
        });
      case "export":
        return snapshotCookies().then(function (snap) {
          if (!state.endCookies) state.endCookies = snap;
          var payload = {
            exportedAt: new Date().toISOString(),
            startedAt: state.startedAt,
            truncated: state.truncated,
            maxRecords: MAX_RECORDS,
            note: "脱敏记录：无密码/无Cookie值/无token值；query 只保留参数名；" +
              "路径中邮箱与长随机串已脱敏。",
            startCookies: state.startCookies || [],
            endCookies: state.endCookies || [],
            records: state.records,
          };
          return { ok: true, json: JSON.stringify(payload, null, 1) };
        });
      default:
        return Promise.resolve({ ok: false, error: "unknown cmd" });
    }
  });

  var filter = { urls: ["<all_urls>"] };
  browser.webRequest.onBeforeRequest.addListener(onBeforeRequest, filter);
  browser.webRequest.onHeadersReceived.addListener(
    onHeadersReceived, filter, ["blocking", "requestHeaders"]);
  browser.webRequest.onCompleted.addListener(onCompleted, filter);
  browser.webRequest.onErrorOccurred.addListener(onErrorOccurred, filter);

  loadState();
})();
