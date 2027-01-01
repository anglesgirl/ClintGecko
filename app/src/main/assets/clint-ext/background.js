(function () {
  var NATIVE = "clintBg";
  var cfg = { media: false, dnt: false, ds: null };
  var reg = null;
  var port = null;
  var bundled = false;
  var releaseFirstLoad;
  var firstBundle = new Promise(function (resolve) { releaseFirstLoad = resolve; });
  setTimeout(function () { bundled = true; releaseFirstLoad(); }, 3000);
  var EMPTY_JS = "data:application/javascript;charset=utf-8,";
  var EMPTY_CSS = "data:text/css;charset=utf-8,";
  var EMPTY_HTML = "data:text/html;charset=utf-8,";
  var FRESH_SECONDS = 604800;
  var HOME_PAGE_URL = browser.runtime.getURL("home/index.html");
  var typeMap = {
    main_frame: "document", sub_frame: "sub_frame", stylesheet: "stylesheet", script: "script",
    image: "image", imageset: "image", font: "font", object: "object", object_subrequest: "object",
    xmlhttprequest: "xhr", xhr: "xhr", fetch: "xhr", ping: "xhr", beacon: "xhr", csp_report: "other",
    media: "media", websocket: "websocket", speculative: "other", web_manifest: "other", other: "other"
  };
  var observed = { media: 1, xmlhttprequest: 1, xhr: 1, fetch: 1, other: 1, object: 1, object_subrequest: 1, sub_frame: 1 };
  var directMediaPath = /\.(mp4|m4v|webm|mkv|mov|ogv|3gp|3g2|avi|flv|f4v|wmv|mp3|m4a|aac|wav|flac|ogg|oga|opus|wma|weba|vtt|srt|m3u8|mpd)$/i;
  var segmentPath = /\.(ts|m4s|cmfv|cmfa)$/i;
  var segmentTypes = { "video/mp2t": 1, "video/vnd.dlna.mpeg-tts": 1, "video/iso.segment": 1, "audio/iso.segment": 1 };
  var nonMediaTypes = /^(text\/(html|css|javascript|ecmascript)|application\/(json|[\w.+-]+\+json|javascript|x-javascript|ecmascript|wasm|x-protobuf|grpc|xhtml\+xml)|image\/|font\/|application\/(font|x-font))/;
  var MIN_CAPTURE_BYTES = 24;
  var MAX_PENDING_CAPTURES = 512;
  var pendingCaptures = new Map();
  var pendingHomeFetches = new Map();
  var homeFetchRequests = new Map();
  var activeHomeFetches = new Map();
  var lightTypes = { main_frame: 1, sub_frame: 1, image: 1, imageset: 1, media: 1 };
  var staticTypes = { image: 1, imageset: 1, font: 1 };
  var secondLevel = { co: 1, com: 1, org: 1, net: 1, gov: 1, edu: 1, ac: 1, or: 1, ne: 1, go: 1, gob: 1, mil: 1 };
  var iconFontHints = ["icon", "awesome", "glyph", "symbol", "material", "fa-", "fa5", "fa6", "dashicons", "bootstrap", "ionicons", "feather", "codicon"];
  var audioPath = /\.(mp3|aac|m4a|oga|ogg|opus|wav|flac|weba)$/;
  var videoPath = /\.(mp4|m4v|webm|mkv|mov|ogv|3gp|f4v|m3u8|mpd|m4s|ts)$/;
  var allowedFrameHosts = [
    "hcaptcha.com", "recaptcha.net", "challenges.cloudflare.com", "arkoselabs.com", "funcaptcha.com", "geetest.com",
    "stripe.com", "stripe.network", "paypal.com", "braintreegateway.com", "adyen.com", "checkout.com", "pay.google.com",
    "accounts.google.com", "appleid.apple.com", "login.microsoftonline.com", "login.live.com", "auth0.com", "okta.com",
    "google.com/maps", "openstreetmap.org", "spotify.com", "soundcloud.com", "bandcamp.com"
  ];
  var allowedFramePath = ["/recaptcha/", "/turnstile/", "/maps/embed", "/oauth", "/signin", "/login", "/sso/"];
  var allowedFrameHostPrefix = ["accounts.", "login.", "auth.", "sso.", "signin.", "secure.", "checkout.", "pay."];
  var adFrameHints = [
    "doubleclick", "googlesyndication", "googleadservices", "adservice", "adsystem", "adnxs", "taboola", "outbrain",
    "popads", "popcash", "propeller", "exoclick", "juicyads", "trafficjunky", "adsterra", "clickadu", "hilltopads",
    "revcontent", "mgid", "criteo", "pubmatic", "rubiconproject", "amazon-adsystem", "adform", "smartadserver", "openx"
  ];
  var playerHostHints = [
    "embed", "player", "stream", "vidsrc", "vidplay", "vidcloud", "vidmoly", "vidhide", "vidguard", "vidlink", "vidfast",
    "videasy", "filemoon", "streamwish", "streamtape", "doodstream", "dood.", "mixdrop", "voe.", "upstream", "primesrc",
    "2embed", "multiembed", "autoembed", "superembed", "moviesapi", "rabbitstream", "megacloud", "youtube.com",
    "youtube-nocookie.com", "youtu.be", "vimeo.com", "dailymotion.com", "twitch.tv", "streamable.com", "jwplatform.com",
    "jwpsrv.com", "brightcove", "wistia"
  ];
  var playerPathHints = ["/embed", "/player", "/e/", "/v/", "/play", "/watch", "/stream", "/video", "/iframe", "/tv/", "/movie/"];

  function send(msg) {
    try { return browser.runtime.sendNativeMessage(NATIVE, msg); } catch (e) { return Promise.reject(e); }
  }

  function pageUrlOf(d) {
    if (d.frameAncestors && d.frameAncestors.length) return d.frameAncestors[d.frameAncestors.length - 1].url;
    return d.documentUrl || d.originUrl || "";
  }

  function isHttp(u) {
    return u.indexOf("http://") === 0 || u.indexOf("https://") === 0;
  }

  function isLocalHomepage(u) {
    return typeof u === "string" && u.split(/[?#]/, 1)[0] === HOME_PAGE_URL;
  }

  function isWeb(u) {
    return isHttp(u) || u.indexOf("ws://") === 0 || u.indexOf("wss://") === 0;
  }

  function parse(u) {
    try { return new URL(u); } catch (e) { return null; }
  }

  function requestKey(raw) {
    var u = parse(raw);
    if (!u || !isHttp(u.href)) return "";
    u.hash = "";
    return u.href;
  }

  function homeHostAllowed(host, state) {
    host = (host || "").toLowerCase();
    if (host === state.root || host.endsWith("." + state.root)) return true;
    return !!state.rou && (host === "rou.video" || host.endsWith(".rou.video") || /^rouv[a-z][0-9]+\.xyz$/.test(host));
  }

  function homeUrlAllowed(raw, state) {
    var u = parse(raw);
    if (!u || !isHttp(u.href) || u.username || u.password) return false;
    if ((u.protocol === "https:" && u.port && u.port !== "443") ||
        (u.protocol === "http:" && u.port && u.port !== "80")) return false;
    return homeHostAllowed(u.hostname, state);
  }

  function homeFetchForRequest(d) {
    var state = homeFetchRequests.get(d.requestId);
    if (state || d.tabId >= 0) return state || null;
    var key = requestKey(d.url);
    var queue = key && pendingHomeFetches.get(key);
    if (!queue || !queue.length) return null;
    state = queue.shift();
    if (!queue.length) pendingHomeFetches.delete(key);
    homeFetchRequests.set(d.requestId, state);
    state.requestIds.add(d.requestId);
    return state;
  }

  function guardHomeFetch(d) {
    if (d.tabId >= 0) return {};
    var state = homeFetchForRequest(d);
    if (!state) return {};
    if (!homeUrlAllowed(d.url, state)) {
      state.redirectBlocked = true;
      return { cancel: true };
    }
    if (state.redirects > state.maxRedirects) {
      state.redirectLimit = true;
      return { cancel: true };
    }
    state.seenRequest = true;
    return {};
  }

  function clearHomeFetchRequest(requestId) {
    var state = homeFetchRequests.get(requestId);
    if (!state) return;
    homeFetchRequests.delete(requestId);
    state.requestIds.delete(requestId);
  }

  function hostOf(u) {
    var p = parse(u);
    return p ? p.hostname.toLowerCase() : "";
  }

  function siteOf(h) {
    var p = h.split(".");
    if (p.length <= 2) return h;
    var tld = p[p.length - 1];
    var sld = p[p.length - 2];
    if (tld.length === 2 && secondLevel[sld]) return p.slice(-3).join(".");
    return p.slice(-2).join(".");
  }

  function skipped(ds, host) {
    if (!host || !ds.skip) return false;
    for (var i = 0; i < ds.skip.length; i++) {
      var s = ds.skip[i];
      if (host === s || host.endsWith("." + s)) return true;
    }
    return false;
  }

  function containsAny(text, list) {
    for (var i = 0; i < list.length; i++) {
      if (text.indexOf(list[i]) !== -1) return true;
    }
    return false;
  }

  function adHost(host) {
    var dotted = "." + host;
    for (var i = 0; i < adFrameHints.length; i++) {
      if (dotted.indexOf("." + adFrameHints[i]) !== -1) return true;
    }
    return false;
  }

  function hostAllowed(host, path) {
    for (var i = 0; i < allowedFrameHosts.length; i++) {
      var entry = allowedFrameHosts[i];
      var slash = entry.indexOf("/");
      if (slash === -1) {
        if (host === entry || host.endsWith("." + entry)) return true;
      } else {
        var h = entry.slice(0, slash);
        if ((host === h || host.endsWith("." + h)) && path.indexOf(entry.slice(slash)) === 0) return true;
      }
    }
    for (var j = 0; j < allowedFrameHostPrefix.length; j++) {
      if (host.indexOf(allowedFrameHostPrefix[j]) === 0) return true;
    }
    return containsAny(path, allowedFramePath);
  }

  function frameBlocked(d, url, pageHost) {
    if (d.parentFrameId !== 0 || !pageHost) return false;
    var host = url.hostname.toLowerCase();
    if (siteOf(host) === siteOf(pageHost)) return false;
    var path = url.pathname.toLowerCase();
    if (hostAllowed(host, path)) return false;
    if (containsAny(host, adFrameHints)) return true;
    if (containsAny(host, playerHostHints) || containsAny(path, playerPathHints)) return false;
    return true;
  }

  function fontBlocked(url) {
    var path = url.pathname.toLowerCase();
    return !containsAny(path, iconFontHints);
  }

  function decide(d) {
    // javchu media CDN node rewrite (Han1meViewer Parser.fixAvCdnHost,
    // 2026-12-20): video URLs on t\d+.cdn2020.com (e.g. t37) hit dead
    // nodes; t33.cdn2020.com is the working node. Redirect every such
    // request (media segments included) before anything else.
    var cdn2020 = /^(https?:\/\/)t\d+\.cdn2020\.com(?=[\/:]|$)/i.exec(d.url || "");
    if (cdn2020 && !/^https?:\/\/t33\.cdn2020\.com(?=[\/:]|$)/i.test(d.url)) {
      return { redirectUrl: d.url.replace(cdn2020[0], cdn2020[1] + "t33.cdn2020.com") };
    }
    var homeGuard = guardHomeFetch(d);
    if (homeGuard.cancel) return homeGuard;
    // The local homepage does not depend on Clint's injected page-script bundle.
    if (!bundled && d.type === "main_frame" && !isLocalHomepage(d.url)) return firstBundle.then(function () { return {}; });
    var ds = cfg.ds;
    if (!ds || !ds.on || d.tabId < 0 || d.type === "main_frame" || !isHttp(d.url)) return {};
    var pageHost = hostOf(pageUrlOf(d));
    if (skipped(ds, pageHost)) return {};
    var url = parse(d.url);
    if (!url) return {};
    var path = url.pathname.toLowerCase();
    switch (d.type) {
      case "image":
      case "imageset":
        if (ds.images) return { cancel: true };
        break;
      case "font":
        if (ds.fonts && fontBlocked(url)) return { cancel: true };
        break;
      case "media":
        if (ds.video && !audioPath.test(path)) return { cancel: true };
        break;
      case "xmlhttprequest":
      case "xhr":
      case "fetch":
      case "other":
        if (ds.video && videoPath.test(path)) return { cancel: true };
        break;
      case "script":
        if (ds.scripts) return { redirectUrl: EMPTY_JS };
        break;
      case "stylesheet":
        if (ds.css) return { redirectUrl: EMPTY_CSS };
        break;
      case "sub_frame":
        if (ds.frames && frameBlocked(d, url, pageHost)) return { redirectUrl: EMPTY_HTML };
        break;
    }
    return {};
  }

  function hasHeader(headers, name) {
    var n = name.toLowerCase();
    for (var i = 0; i < headers.length; i++) {
      if (headers[i].name.toLowerCase() === n) return true;
    }
    return false;
  }

  function wantsSaveData(d) {
    var ds = cfg.ds;
    if (!ds || !ds.on || !ds.header || d.tabId < 0 || !lightTypes[d.type] || !isHttp(d.url)) return false;
    var host = d.type === "main_frame" ? hostOf(d.url) : hostOf(pageUrlOf(d));
    return !skipped(ds, host);
  }

  function extendFreshness(d) {
    var ds = cfg.ds;
    if (!ds || !ds.on || !ds.cache || d.tabId < 0 || !staticTypes[d.type] || d.method !== "GET" || d.statusCode !== 200) return {};
    if (skipped(ds, hostOf(pageUrlOf(d)))) return {};
    var headers = d.responseHeaders || [];
    var cc = "";
    var out = [];
    for (var i = 0; i < headers.length; i++) {
      var h = headers[i];
      var n = h.name.toLowerCase();
      var v = h.value || "";
      if (n === "cache-control") { cc += v + ","; continue; }
      if (n === "expires") continue;
      if (n === "pragma" && /no-cache/i.test(v)) return {};
      if (n === "vary" && v.trim() === "*") return {};
      out.push(h);
    }
    if (/no-store|no-cache|private/i.test(cc)) return {};
    var m = /max-age=(\d+)/i.exec(cc);
    if (m && parseInt(m[1], 10) >= FRESH_SECONDS) return {};
    out.push({ name: "Cache-Control", value: "public, max-age=" + FRESH_SECONDS });
    return { responseHeaders: out };
  }

  var regChain = Promise.resolve();
  function registerBundle(code) {
    regChain = regChain.then(function () { return swapBundle(code); });
    return regChain;
  }

  async function swapBundle(code) {
    if (reg) { try { await reg.unregister(); } catch (e) {} reg = null; }
    try {
      reg = await browser.contentScripts.register({
        matches: ["<all_urls>"],
        js: [{ code: code }],
        runAt: "document_start",
        allFrames: true,
        matchAboutBlank: true
      });
    } catch (e) {}
  }

  async function cookiesFor(m) {
    var out = "";
    try {
      var q = { url: m.url };
      if (m.storeId) q.storeId = m.storeId;
      var list = await browser.cookies.getAll(q);
      out = list.map(function (c) { return c.name + "=" + c.value; }).join("; ");
    } catch (e) {}
    port.postMessage({ k: "cookiesRes", id: m.id, cookie: out });
  }

  function removePendingHomeFetch(state) {
    var key = requestKey(state.url);
    var queue = key && pendingHomeFetches.get(key);
    if (!queue) return;
    var index = queue.indexOf(state);
    if (index >= 0) queue.splice(index, 1);
    if (!queue.length) pendingHomeFetches.delete(key);
  }

  function postHomeFetchResult(result) {
    if (!port) return;
    try { port.postMessage(result); } catch (e) {}
  }

  function setHeader(headers, name, value) {
    var lower = name.toLowerCase();
    var found = false;
    for (var i = headers.length - 1; i >= 0; i--) {
      if (headers[i].name.toLowerCase() === lower) {
        if (!found) {
          headers[i].value = value;
          found = true;
        } else headers.splice(i, 1);
      }
    }
    if (!found) headers.push({ name: name, value: value });
  }

  async function homeFetch(m) {
    var id = Number(m.id);
    var url = typeof m.url === "string" ? m.url : "";
    var root = typeof m.root === "string" ? m.root.toLowerCase().replace(/^www\./, "") : "";
    var state = {
      id: id,
      url: url,
      root: root,
      rou: m.rou === true,
      cookie: typeof m.cookie === "string" ? m.cookie : "",
      userAgent: typeof m.userAgent === "string" ? m.userAgent : "",
      maxBytes: Math.max(1024, Math.min(Number(m.maxBytes) || 0, 4 * 1024 * 1024)),
      maxRedirects: Math.max(0, Math.min(Number(m.maxRedirects) || 0, 5)),
      redirects: 0,
      requestIds: new Set(),
      controller: new AbortController(),
      timedOut: false,
      redirectBlocked: false,
      redirectLimit: false,
      tooLarge: false,
      seenRequest: false
    };
    if (!Number.isInteger(id) || id <= 0 || !root || root.length > 253 ||
        !/^[a-z0-9.-]+$/.test(root) || !homeUrlAllowed(url, state) ||
        state.cookie.length > 4096 || /[\r\n\u0000]/.test(state.cookie) ||
        state.userAgent.length > 512 || /[\r\n\u0000]/.test(state.userAgent)) {
      postHomeFetchResult({ k: "homeFetchRes", id: id, ok: false, error: "invalid" });
      return;
    }
    var timeoutMs = Math.max(1000, Math.min(Number(m.timeoutMs) || 20000, 45000));
    var key = requestKey(url);
    if (!key) {
      postHomeFetchResult({ k: "homeFetchRes", id: id, ok: false, error: "invalid" });
      return;
    }
    var queue = pendingHomeFetches.get(key) || [];
    queue.push(state);
    pendingHomeFetches.set(key, queue);
    activeHomeFetches.set(id, state);
    var timer = setTimeout(function () {
      state.timedOut = true;
      try { state.controller.abort(); } catch (e) {}
    }, timeoutMs);
    try {
      var response = await fetch(url, {
        method: "GET",
        headers: { "Accept": "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8" },
        credentials: "omit",
        redirect: "follow",
        cache: "no-store",
        signal: state.controller.signal
      });
      if (!state.seenRequest || !homeUrlAllowed(response.url || url, state)) {
        throw new Error("request-policy");
      }
      var reader = response.body && response.body.getReader ? response.body.getReader() : null;
      var chunks = [];
      var total = 0;
      if (reader) {
        while (true) {
          var part = await reader.read();
          if (part.done) break;
          total += part.value ? part.value.byteLength : 0;
          if (total > state.maxBytes) {
            state.tooLarge = true;
            try { await reader.cancel(); } catch (e) {}
            throw new Error("too-large");
          }
          if (part.value) chunks.push(part.value);
        }
      } else {
        var buffer = await response.arrayBuffer();
        total = buffer.byteLength;
        if (total > state.maxBytes) {
          state.tooLarge = true;
          throw new Error("too-large");
        }
        chunks.push(new Uint8Array(buffer));
      }
      var all = new Uint8Array(total);
      var offset = 0;
      chunks.forEach(function (chunk) { all.set(chunk, offset); offset += chunk.byteLength; });
      var charset = /charset\s*=\s*["']?([^;\s"']+)/i.exec(response.headers.get("content-type") || "");
      var decoder;
      try { decoder = new TextDecoder(charset ? charset[1] : "utf-8"); }
      catch (e) { decoder = new TextDecoder("utf-8"); }
      postHomeFetchResult({
        k: "homeFetchRes", id: id, ok: true, status: response.status,
        url: response.url || url, contentType: response.headers.get("content-type") || "",
        html: decoder.decode(all)
      });
    } catch (e) {
      var error = state.timedOut ? "timeout" : state.redirectBlocked ? "redirect-blocked" :
        state.redirectLimit ? "redirect-limit" : state.tooLarge ? "too-large" :
        e && e.message === "request-policy" ? "request-policy" : "network";
      postHomeFetchResult({ k: "homeFetchRes", id: id, ok: false, error: error });
    } finally {
      clearTimeout(timer);
      removePendingHomeFetch(state);
      activeHomeFetches.delete(id);
      Array.from(state.requestIds).forEach(clearHomeFetchRequest);
    }
  }

  function cancelHomeFetch(m) {
    var state = activeHomeFetches.get(Number(m.id));
    if (!state) return;
    try { state.controller.abort(); } catch (e) {}
  }

  function ckUrl(c) {
    return (c.secure ? "https://" : "http://") + c.domain.replace(/^\./, "") + c.path;
  }

  async function ckGetAll(url, storeId) {
    var q = { url: url };
    if (storeId) q.storeId = storeId;
    try {
      q.partitionKey = {};
      return await browser.cookies.getAll(q);
    } catch (e) {
      delete q.partitionKey;
      return await browser.cookies.getAll(q);
    }
  }

  async function ckList(m) {
    var list = await ckGetAll(m.url, m.storeId);
    return list.map(function (c) {
      return {
        name: c.name,
        value: c.value,
        domain: c.domain,
        hostOnly: !!c.hostOnly,
        path: c.path,
        secure: !!c.secure,
        httpOnly: !!c.httpOnly,
        exp: c.expirationDate || 0
      };
    });
  }

  async function ckRemove(m) {
    var list = await ckGetAll(m.url, m.storeId);
    var removed = 0;
    var failed = 0;
    for (var c of list) {
      try {
        var d = { url: ckUrl(c), name: c.name };
        if (c.storeId) d.storeId = c.storeId;
        if (c.partitionKey) d.partitionKey = c.partitionKey;
        if (c.firstPartyDomain) d.firstPartyDomain = c.firstPartyDomain;
        var r = await browser.cookies.remove(d);
        if (r) removed++; else failed++;
      } catch (e) { failed++; }
    }
    return { removed: removed, failed: failed };
  }

  async function ckSet(m) {
    var ok = 0;
    var failed = 0;
    var items = m.cookies || [];
    for (var c of items) {
      try {
        var d = {
          url: c.url,
          name: c.name,
          value: c.value,
          path: c.path || "/",
          secure: !!c.secure,
          httpOnly: !!c.httpOnly
        };
        if (c.domain) d.domain = c.domain;
        if (c.exp > 0) d.expirationDate = c.exp;
        if (m.storeId) d.storeId = m.storeId;
        var r = await browser.cookies.set(d);
        if (r) ok++; else failed++;
      } catch (e) { failed++; }
    }
    return { ok: ok, failed: failed };
  }

  async function ckSince(m) {
    if (!browser.browsingData) return false;
    var opts = { since: m.since || 0 };
    try {
      if (browser.browsingData.removeCookies) await browser.browsingData.removeCookies(opts);
      else await browser.browsingData.remove(opts, { cookies: true });
      return true;
    } catch (e) {
      return false;
    }
  }

  async function cookieOp(m) {
    var res = null;
    try {
      if (m.op === "list") res = await ckList(m);
      else if (m.op === "remove") res = await ckRemove(m);
      else if (m.op === "set") res = await ckSet(m);
      else if (m.op === "since") res = await ckSince(m);
    } catch (e) {}
    port.postMessage({ k: "ckRes", id: m.id, res: res });
  }

  async function installUnsigned(m) {
    var res = null;
    try {
      if (browser.clintAddons) res = await browser.clintAddons.installUnsigned(m.path);
      else res = { error: "unavailable" };
    } catch (e) {
      res = { error: String((e && e.message) || e) };
    }
    if (port) port.postMessage({ k: "unsignedRes", id: m.id, res: res });
  }

  async function seedUblock(m) {
    var res = null;
    try {
      if (browser.clintAddons && browser.clintAddons.seedFilterLists) {
        res = await browser.clintAddons.seedFilterLists(m.extId, m.lists || [], !!m.write, !!m.merge, !!m.strip);
      } else {
        res = { error: "unavailable" };
      }
    } catch (e) {
      res = { error: String((e && e.message) || e) };
    }
    if (port) port.postMessage({ k: "seedUblockRes", id: m.id, res: res });
  }

  function onNative(m) {
    if (!m) return;
    if (m.k === "bundle") {
      save("clintBundle", m.code);
      registerBundle(m.code).then(function () {
        bundled = true;
        releaseFirstLoad();
        port.postMessage({ k: "bundleOk", seq: m.seq });
      });
    } else if (m.k === "sync") {
      regChain.then(function () { port.postMessage({ k: "syncOk", id: m.id }); });
    } else if (m.k === "cfg") {
      if (m.cfg) {
        cfg = m.cfg;
        save("clintCfg", JSON.stringify(m.cfg));
      }
    } else if (m.k === "cookies") {
      cookiesFor(m);
    } else if (m.k === "homeFetch") {
      homeFetch(m);
    } else if (m.k === "homeFetchCancel") {
      cancelHomeFetch(m);
    } else if (m.k === "ck") {
      cookieOp(m);
    } else if (m.k === "unsigned") {
      installUnsigned(m);
    } else if (m.k === "seedUblock") {
      seedUblock(m);
    }
  }

  function save(key, value) {
    try { localStorage.setItem(key, value); } catch (e) {}
  }

  try {
    var cachedCfg = localStorage.getItem("clintCfg");
    if (cachedCfg) cfg = JSON.parse(cachedCfg);
    var cachedBundle = localStorage.getItem("clintBundle");
    if (cachedBundle) registerBundle(cachedBundle).then(function () { bundled = true; releaseFirstLoad(); });
  } catch (e) {}

  var attempts = 0;
  function connect() {
    try {
      var p = browser.runtime.connectNative(NATIVE);
      port = p;
      p.onMessage.addListener(onNative);
      p.onDisconnect.addListener(function () {
        if (port === p) port = null;
        if (attempts++ < 40) setTimeout(connect, 500);
      });
      p.postMessage({ k: "ready" });
    } catch (e) {
      if (attempts++ < 40) setTimeout(connect, 500);
    }
  }
  connect();

  browser.runtime.onMessage.addListener(function (msg, sender) {
    if (msg && msg.k === "who" && sender && sender.tab) {
      send({ k: "tab", n: msg.n, tabId: sender.tab.id, storeId: sender.tab.cookieStoreId || "" });
    }
  });

  browser.webRequest.onBeforeRequest.addListener(decide, { urls: ["<all_urls>"] }, ["blocking"]);

  browser.webRequest.onBeforeSendHeaders.addListener(function (d) {
    var dnt = cfg.dnt && isWeb(d.url);
    var save = wantsSaveData(d);
    var homeFetchState = homeFetchForRequest(d);
    var addHomeHeaders = !!(homeFetchState && (homeFetchState.cookie || homeFetchState.userAgent));
    // LIBVIO WAF 403s extension-origin search fetches (device 2026-12-20);
    // present a same-site Referer like in-site navigation does.
    var libvio = /^https:\/\/(?:www\.)?libvio\.(?:to|io|my|pw)\//i.test(d.url || "");
    // Hanime.tv search API rejects extension-origin POSTs
    // (NetworkError on device 2026-12-20); present site Origin/Referer.
    var hanimeSearch = /^https:\/\/search\.htv-services\.com\//i.test(d.url || "");
    // Audio-drama sources (2027-01-01): 网易云 api needs same-site
    // Referer or program lists come back empty; B站 api/CDN likewise.
    var neteaseApi = /^https:\/\/music\.163\.com\/api\//i.test(d.url || "");
    var biliApi = /^https:\/\/api\.bilibili\.com\//i.test(d.url || "");
    var biliCdn = /^https:\/\/[^/]*\.bilivideo\.com\//i.test(d.url || "");
    if (!dnt && !save && !addHomeHeaders && !libvio && !hanimeSearch &&
        !neteaseApi && !biliApi && !biliCdn) return {};
    var headers = d.requestHeaders || [];
    var changed = false;
    if (homeFetchState && homeFetchState.userAgent) {
      setHeader(headers, "User-Agent", homeFetchState.userAgent);
      changed = true;
    }
    if (homeFetchState && homeFetchState.cookie) {
      setHeader(headers, "Cookie", homeFetchState.cookie);
      changed = true;
    }
    if (libvio) { setHeader(headers, "Referer", "https://www.libvio.to/"); changed = true; }
    if (hanimeSearch) {
      setHeader(headers, "Origin", "https://hanime.tv");
      setHeader(headers, "Referer", "https://hanime.tv/");
      changed = true;
    }
    if (neteaseApi) { setHeader(headers, "Referer", "https://music.163.com/"); changed = true; }
    if (biliApi || biliCdn) { setHeader(headers, "Referer", "https://www.bilibili.com/"); changed = true; }
    if (dnt && !hasHeader(headers, "DNT")) { headers.push({ name: "DNT", value: "1" }); changed = true; }
    if (save && !hasHeader(headers, "Save-Data")) { headers.push({ name: "Save-Data", value: "on" }); changed = true; }
    return changed ? { requestHeaders: headers } : {};
  }, { urls: ["<all_urls>"] }, ["blocking", "requestHeaders"]);

  browser.webRequest.onHeadersReceived.addListener(extendFreshness, { urls: ["<all_urls>"] }, ["blocking", "responseHeaders"]);

  function observe(d, headers, contentType) {
    send({
      k: "obs", u: d.url, mt: d.method, t: typeMap[d.type] || "other", tab: d.tabId,
      h: headers, page: pageUrlOf(d), ct: contentType
    }).catch(function () {});
  }

  function responseInfo(headers) {
    var info = { type: "", length: -1 };
    (headers || []).forEach(function (h) {
      var n = h.name.toLowerCase();
      if (n === "content-type") info.type = (h.value || "").split(";")[0].trim().toLowerCase();
      else if (n === "content-length") info.length = parseInt(h.value, 10);
    });
    return info;
  }

  function settleCapture(d) {
    var headers = pendingCaptures.get(d.requestId);
    if (!headers) return;
    pendingCaptures.delete(d.requestId);
    if (!cfg.media || d.statusCode < 200 || d.statusCode >= 300) return;
    var info = responseInfo(d.responseHeaders);
    if (segmentTypes[info.type] || nonMediaTypes.test(info.type)) return;
    if (info.length >= 0 && info.length < MIN_CAPTURE_BYTES) return;
    observe(d, headers, info.type);
  }

  browser.webRequest.onSendHeaders.addListener(function (d) {
    if (!cfg.media || d.method !== "GET" || !observed[d.type] || !isHttp(d.url)) return;
    var url = parse(d.url);
    if (!url || segmentPath.test(url.pathname) || adHost(url.hostname.toLowerCase())) return;
    var headers = {};
    (d.requestHeaders || []).forEach(function (h) {
      var n = h.name.toLowerCase();
      if (n !== "cookie") headers[h.name] = h.value;
    });
    if (d.type === "media" || directMediaPath.test(url.pathname)) {
      pendingCaptures.delete(d.requestId);
      observe(d, headers, "");
      return;
    }
    pendingCaptures.delete(d.requestId);
    if (pendingCaptures.size >= MAX_PENDING_CAPTURES) pendingCaptures.delete(pendingCaptures.keys().next().value);
    pendingCaptures.set(d.requestId, headers);
  }, { urls: ["<all_urls>"] }, ["requestHeaders"]);

  browser.webRequest.onHeadersReceived.addListener(settleCapture, { urls: ["<all_urls>"] }, ["responseHeaders"]);
  browser.webRequest.onCompleted.addListener(function (d) {
    clearHomeFetchRequest(d.requestId);
    settleCapture(d);
  }, { urls: ["<all_urls>"] }, ["responseHeaders"]);
  browser.webRequest.onErrorOccurred.addListener(function (d) {
    pendingCaptures.delete(d.requestId);
    clearHomeFetchRequest(d.requestId);
  }, { urls: ["<all_urls>"] });

  browser.webRequest.onBeforeRedirect.addListener(function (d) {
    var state = homeFetchRequests.get(d.requestId);
    if (state && d.tabId < 0) state.redirects++;
  }, { urls: ["<all_urls>"] });
})();
