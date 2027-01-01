(() => {
  "use strict";

  const NATIVE_HOST = "clintBg";
  const input = document.getElementById("search-input");
  const status = document.getElementById("status");
  const resultsPanel = document.getElementById("search-results");
  const sourceControls = document.getElementById("search-source-controls");
  const sourceResults = document.getElementById("search-source-results");
  const searchSummary = document.getElementById("search-summary");
  const searchHeading = document.getElementById("search-results-heading");

  const MAX_HTML_BYTES = 3 * 1024 * 1024;
  const MAX_ERROR_BYTES = 256 * 1024;
  const MAX_VISIBLE_RESULTS = 20;
  // Fourteen simultaneous Gecko fetches (plus hundreds of thumbnails) can
  // exhaust the extension page's connection pool; after a few searches the
  // page then looks "offline" while ordinary tabs still work. Keep the
  // fan-out small, give every source a hard deadline, and cap the whole
  // search so queued work always reaches a visible terminal state.
  const MAX_CONCURRENT_SOURCES = 3;
  const SOURCE_TIMEOUT_MS = 12000;
  const SEARCH_BUDGET_MS = 30000;
  // Clicking a result navigates this tab away from the home page, and
  // coming back reloads it; without persistence the whole search is gone
  // and must be re-run (2026-12-17). Persist query/results/scroll so the
  // return trip re-renders locally with zero new requests. A new search
  // overwrites it, closing the panel clears it, and it expires after
  // 30 minutes so stale results never greet a fresh session.
  const SEARCH_STATE_KEYS = {
    av: "clint-home-search-state-v1",
    movie: "clint-movie-search-state-v1",
    anime: "clint-anime-search-state-v1",
    audio: "clint-audio-search-state-v3"
  };
  const SEARCH_STATE_TTL_MS = 30 * 60 * 1000;
  // Repeat searches within 30 minutes return cached per-source results
  // (2026-12-18 user request), keyed by page + normalized query + source
  // so a changed source selection still hits for the overlapping sources.
  // Only SUCCESS/EMPTY are cached: a failed source must never be pinned
  // by cache, and the per-source retry button always bypasses/evicts.
  const SEARCH_CACHE_KEYS = {
    av: "clint-home-search-cache-v1",
    movie: "clint-movie-search-cache-v1",
    anime: "clint-anime-search-cache-v1",
    audio: "clint-audio-search-cache-v3"
  };
  const SEARCH_CACHE_TTL_MS = 30 * 60 * 1000;
  const SEARCH_CACHE_MAX_ENTRIES = 60;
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
    { id: "rou_series", name: "ROU · 影集", host: "rou.video", rou: true, makeUrl: q => `https://rou.video/search?q=${encodeParam(q)}&tab=series`, linkSelector: "main a.group[href^='/s/']", cardSelector: "a.group", detailPath: /^\/s\/[A-Za-z0-9_-]+\/?$/, emptySelector: "main h2" },
    // javchu.com is an independent site (2026-12-20 user correction,
    // not a Hanime1 mirror) with the same page structure: server-
    // rendered /search?query=, horizontal-card -> /watch?v=<code>.
    // Detail page serves current video addresses; old cached video
    // URLs no longer play, so always open the live detail page.
    // Media host rewrite t\d+.cdn2020.com -> t33.cdn2020.com lives in
    // clint-ext/background.js decide() (fixAvCdnHost rule).
    { id: "javchu", name: "JavChu", host: "javchu.com", makeUrl: q => `https://javchu.com/search?query=${encodeParam(q)}`, linkSelector: ".content-padding-new a[href*='/watch'], .home-rows-videos-wrapper a[href*='/watch']", cardSelector: "div[class^='horizontal-card']", detailPath: /^\/watch\/?$/, emptySelector: ".no-results, .no-result" }
  ];

  // Anime page (2026-12-20 user request): 里番 sources live on their
  // own page (anime.html), not mixed into AV. Hanime1 search is
  // server-rendered: GET /search?query=, cards div[class^=horizontal-card]
  // linking /watch?v=<code> (same structure Han1meViewer parses).
  // Iwara is a SPA; JSON API is apiq.iwara.tv/search?type=videos
  // (api.iwara.tv + type=video returned HTTP 500 on device 2026-12-20;
  // gallery-dl uses apiq host and plural type).
  // hanime.tv (English site) search is a POST JSON API at
  // search.htv-services.com; hits come back as a JSON string.
  // LIBVIO is a general site (movies + anime), so it appears on
  // both the anime and movie pages (2026-12-20 user note).
  const LIBVIO_SITE = { id: "libvio", name: "LIBVIO", host: "libvio.to", fallbackHosts: ["www.libvio.io", "www.libvio.my", "www.libvio.pw"], makeUrl: q => `https://www.libvio.to/search/-------------.html?wd=${encodeParam(q)}`, linkSelector: "div > div > h4 > a[href]", cardSelector: ".stui-vodlist__box, .module-card-item, li, .card", detailPath: /^\/(?!search\/)[^?#]+$/, emptySelector: ".no-results, .no-result" };
  const animeSites = [
    { id: "hanime1", name: "Hanime1", host: "hanime1.me", makeUrl: q => `https://hanime1.me/search?query=${encodeParam(q)}`, linkSelector: ".content-padding-new a[href*='/watch'], .home-rows-videos-wrapper a[href*='/watch']", cardSelector: "div[class^='horizontal-card']", detailPath: /^\/watch\/?$/, emptySelector: ".no-results, .no-result" },
    { id: "iwara", name: "Iwara", host: "iwara.tv", makeUrl: q => `https://www.iwara.tv/search?query=${encodeParam(q)}&type=videos`, apiUrl: q => `https://apiq.iwara.tv/search?type=videos&query=${encodeParam(q)}&page=0`, linkSelector: "a[href*='/video/']", cardSelector: ".video-item, .card", detailPath: /^\/video\/[A-Za-z0-9]+(?:\/[^/]+)?\/?$/, emptySelector: ".no-results, .no-result" },
    { id: "hanime_tv", name: "Hanime.tv", host: "hanime.tv", extraHosts: ["search.htv-services.com"], makeUrl: q => `https://hanime.tv/search?query=${encodeParam(q)}`, apiUrl: () => "https://search.htv-services.com/", linkSelector: "a[href*='/videos/hentai/']", cardSelector: ".card, .video-item", detailPath: /^\/videos\/hentai\/[A-Za-z0-9-]+\/?$/, emptySelector: ".no-results, .no-result" },
    // Regular anime sources from Kazumi/animeko-source list
    // (2026-12-20 user reference), selectors from online.json.
    // Domain rotation (2026-12-20 device verdict: libvio.site moved,
    // dilidili.online + agedm.org dead): LIBVIO official suspension
    // page lists www.libvio.to as new address (sandbox 403 WAF,
    // device verify); dilidili.io search verified in sandbox
    // (.anime_list dl, detail /anime/<slug>/); agedm.io search
    // verified in sandbox (.card-title > a, detail /detail/<id>).
    LIBVIO_SITE,
    { id: "dilidili", name: "嘀哩嘀哩", host: "dilidili.io", makeUrl: q => `https://dilidili.io/search?q=${encodeParam(q)}`, linkSelector: ".anime_list dl dd h3 > a[href]", cardSelector: ".anime_list dl", detailPath: /^\/anime\/[^?#]+$/, emptySelector: ".no-results, .no-result" },
    { id: "agedm", name: "AGE动漫", host: "agedm.io", makeUrl: q => `https://www.agedm.io/search?query=${encodeParam(q)}&page=1`, linkSelector: ".card-title > a[href]", cardSelector: ".card, .card-body", detailPath: /^\/detail\/[^?#]+$/, emptySelector: ".no-results, .no-result" },
    // 2026-12-20 expansion: probed all 63 animeko-source entries in
    // sandbox; these five are behind Cloudflare and returned search
    // hits. Selectors from online.json, detail paths sandbox-checked.
    { id: "akianime", name: "秋之动漫", host: "akianime.cc", makeUrl: q => `https://www.akianime.cc/bgmsearch/-------------.html?wd=${encodeParam(q)}`, linkSelector: ".detail-info.rel.flex-auto.lightSpeedIn > a[href]", cardSelector: ".detail-info, li, .card", detailPath: /^\/bgmdetail\/[^?#]+$/, emptySelector: ".no-results, .no-result" },
    { id: "milimili", name: "米粒动漫", host: "milimili.nl", makeUrl: q => `https://milimili.nl/search?q=${encodeParam(q)}`, linkSelector: "#search_list > ul > li > h6 > a[href]", cardSelector: "#search_list li, li", detailPath: /^\/anime\/\d+\.html$/, emptySelector: ".no-results, .no-result" },
    { id: "dmmiku", name: "异世界动漫", host: "dmmiku.com", makeUrl: q => `https://www.dmmiku.com/index.php/vod/search.html?wd=${encodeParam(q)}&submit=`, linkSelector: "ul.vodlist > li > div.searchlist_img > a[href]", cardSelector: "ul.vodlist > li, li", detailPath: /^\/index\.php\/vod\/detail\/[^?#]+$/, emptySelector: ".no-results, .no-result" },
    { id: "wedm", name: "wedm", host: "vdm5.com", makeUrl: q => `https://www.vdm5.com/search_-------------.html?wd=${encodeParam(q)}`, linkSelector: "div.detail > h3 > a[href]", cardSelector: "div.detail, li, .card", detailPath: /^\/vodetail_[^?#]+\.html$/, emptySelector: ".no-results, .no-result" },
    { id: "mifun", name: "MiFun", host: "mifun.org", makeUrl: q => `https://ios.mifun.org/vodsearch/?wd=${encodeParam(q)}`, linkSelector: ".hl-item-content > .hl-item-title > a[href]", cardSelector: ".hl-item, li, .card", detailPath: /^\/(?!vodsearch\/|vodtype\/)[^?#]+$/, emptySelector: ".no-results, .no-result" },
    // girigirilove is a SPA; search via its JSON API on the m3u8
    // subdomain (Vod/get_list?vod_name=), detail /detail/<vod_id>.
    { id: "girigiri", name: "GiriGiri爱", host: "girigirilove.com", extraHosts: ["m3u8.girigirilove.com"], makeUrl: q => `https://ani.girigirilove.com/search?q=${encodeParam(q)}`, apiUrl: q => `https://m3u8.girigirilove.com/api.php/Vod/get_list?offset=0&limit=24&vod_name=${encodeParam(q)}`, linkSelector: "a[href*='/detail/']", cardSelector: ".card", detailPath: /^\/detail\/\d+$/, emptySelector: ".no-results, .no-result" }
  ];

  // Audio-drama page (2027-01-01 user request): own tab, not mixed
  // into movie/anime/AV. Sources collected first: MacCMS movie
  // sources have no audio category (checked ac=list on all 17), so
  // only dedicated platforms with login-free JSON search qualify.
  // 猫耳FM dramaapi/search (param is s=) and 喜马拉雅 revision/search
  // both verified in sandbox; detail pages open on the site.
  // User 2027-01-01: paid content unwanted, free results only, so
  // parsers drop paid items and paid-only 漫播/饭角 get no direct link.
  // 2027-01-01 user verdict: 猫耳/喜马 detail pages "没一个能用的"
  // (猫耳 audio is DRM HLS, 喜马 web player pushes the app). GitHub
  // source sweep (musicdl / NeteaseCloudMusicApi / MusicFree plugins)
  // found login-free direct-stream routes, so playback now happens
  // in-page: 网易云播客 (djradio search -> programs -> outer mp3),
  // B站视频区 (search -> pagelist -> dash audio), 喜马免费专辑 RSS
  // enclosures. 猫耳 stays last as directory-only (DRM, detail page).
  const audioSites = [
    { id: "netease", name: "网易云播客", kind: "netease", host: "163.com" },
    { id: "bilibili", name: "B站广播剧", kind: "bilibili", host: "bilibili.com" },
    { id: "ximalaya", name: "喜马拉雅", kind: "ximalaya", host: "ximalaya.com" },
    { id: "missevan", name: "猫耳FM", kind: "missevan", host: "missevan.com" }
  ];

  // Movie mode (2026-12-17): collection-site JSON APIs (MacCMS
  // api.php/provide/vod) return title/cover/episode m3u8 directly, no
  // HTML parsing, no verification wall. Domains rotate often, so the
  // source list and the direct site links are server-driven:
  // Update/HomeCatalog.json on the release branch is fetched (developer
  // mirror first, GitHub raw as fallback), cached in localStorage,
  // and revalidated at most once per 6h. When every fetch fails the
  // built-in lists below are used, so the page keeps working offline.
  // A manual override via localStorage "clint-movie-sources-v1"
  // ([{"id":"lz","name":"量子","api":"https://…/api.php/provide/vod/"}])
  // still wins over the server list for sources. New source hosts
  // must also be allowed by CSP connect-src in the home HTML files.
  const MOVIE_SOURCES_KEY = "clint-movie-sources-v1";
  const HOME_CATALOG_KEY = "clint-home-catalog-v1";
  const HOME_CATALOG_URLS = [
    "https://gh.anglesya.win/anglesgirl/ClintGecko/raw/fix/ublock-official-builtin/Update/HomeCatalog.json",
    "https://raw.githubusercontent.com/anglesgirl/ClintGecko/fix/ublock-official-builtin/Update/HomeCatalog.json"
  ];
  const HOME_CATALOG_TTL_MS = 6 * 60 * 60 * 1000;
  const HOME_CATALOG_TIMEOUT_MS = 8000;
  const HOME_CATALOG_MAX_BYTES = 256 * 1024;
  // Built-in fallback for the movie-page direct site links, used
  // until the server catalog arrives (and when it never does).
  const DEFAULT_HOME_SITES = [
    { name: "华人直播", url: "https://huaren.live/" },
    { name: "LIBVIO", url: "https://www.libvio.io/" },
    { name: "华视界", url: "https://huashijie.tv/" },
    { name: "优视频", url: "https://www.uvod.tv/" },
    { name: "农民影视", url: "https://www.nmys.cc/" },
    { name: "66影视", url: "https://www.66ys.cc/" },
    { name: "电影天堂", url: "https://www.dytt8.net/" },
    { name: "欧乐影院", url: "https://www.olevod.com/" },
    { name: "555电影", url: "https://www.555dy.tv/" },
    { name: "独播库", url: "https://duboku.one/" },
    { name: "电影港", url: "https://www.dygang.net/" },
    { name: "新视觉影视", url: "https://www.xsxs.cc/" },
    { name: "MiFun", url: "https://ios.mifun.org/" },
    { name: "非凡影视", url: "https://www.ffzy.tv/" },
    { name: "最大影视", url: "https://www.zuidazy.me/" }
  ];
  const DEFAULT_MOVIE_SOURCES = [
    { id: "lz", name: "量子", kind: "vod", host: "cj.lziapi.com", api: "https://cj.lziapi.com/api.php/provide/vod/" },
    { id: "bf", name: "暴风", kind: "vod", host: "bfzyapi.com", api: "https://bfzyapi.com/api.php/provide/vod/" },
    { id: "ff", name: "非凡", kind: "vod", host: "cj.ffzyapi.com", api: "https://cj.ffzyapi.com/api.php/provide/vod/" },
    { id: "360zy", name: "360zy", kind: "vod", host: "360zy.com", api: "https://360zy.com/api.php/provide/vod/" },
    { id: "modu", name: "魔都", kind: "vod", host: "caiji.moduapi.cc", api: "http://caiji.moduapi.cc/api.php/provide/vod/" },
    { id: "ikun", name: "ikun", kind: "vod", host: "ikunzyapi.com", api: "http://ikunzyapi.com/api.php/provide/vod/" },
    { id: "ry", name: "如意", kind: "vod", host: "ryzy1.tv", api: "https://ryzy1.tv/api.php/provide/vod/" },
    { id: "hongniu", name: "红牛", kind: "vod", host: "hongniuzy2.com", api: "https://hongniuzy2.com/api.php/provide/vod/" },
    { id: "uku", name: "U酷", kind: "vod", host: "api.ukuapi88.com", api: "https://api.ukuapi88.com/api.php/provide/vod/" },
    // Added 2026-12-20 (only 3 movie sources worked on device):
    // CF-backed collection APIs verified returning m3u8 groups
    // (dbm3u8/hhm3u8/gsm3u8/hym3u8) from sandbox.
    { id: "bdzy", name: "百度", kind: "vod", host: "api.apibdzy.com", api: "https://api.apibdzy.com/api.php/provide/vod/" },
    { id: "hhzy", name: "豪华", kind: "vod", host: "hhzyapi.com", api: "https://hhzyapi.com/api.php/provide/vod/" },
    { id: "guangsu", name: "光速", kind: "vod", host: "api.guangsuapi.com", api: "https://api.guangsuapi.com/api.php/provide/vod/" },
    { id: "huya", name: "虎牙", kind: "vod", host: "www.huyaapi.com", api: "https://www.huyaapi.com/api.php/provide/vod/" },
    { id: "huaren", name: "华人直播", kind: "huaren", host: "huaren.live", api: "https://huaren.live/index.php/ajax/suggest" },
    // Added 2026-12-20 (movie sources still too few on device):
    // huashijie.tv （华视界） has no provide/vod API (closed), search
    // goes through its site JSON API /api.php/search/index (same
    // template family as girigiri); detail opens the site page.
    // 金鹰/墨斗/新浪 are well-known collection APIs sandbox-verified
    // returning filtered results with m3u8 groups (jinyingm3u8 /
    // modum3u8 / xlm3u8). 优质 yzzy and 最大 zuidazy skipped:
    // wd does not filter (returns latest unrelated titles).
    { id: "huashijie", name: "华视界", kind: "huashijie", host: "huashijie.tv", api: "https://huashijie.tv/api.php/search/index" },
    { id: "jyzy", name: "金鹰", kind: "vod", host: "jyzyapi.com", api: "https://jyzyapi.com/provide/vod/at/json/" },
    { id: "mdzy", name: "墨斗", kind: "vod", host: "www.mdzyapi.com", api: "https://www.mdzyapi.com/api.php/provide/vod/" },
    { id: "xinlang", name: "新浪", kind: "vod", host: "api.xinlangapi.com", api: "https://api.xinlangapi.com/xinlangapi.php/provide/vod/" },
    // 极速 jszyapi verified 2026-12-27: keyword-filtered list with a
    // jsm3u8 group in the detail payload (jsyun$$$jsm3u8).
    { id: "jszy", name: "极速", kind: "vod", host: "jszyapi.com", api: "https://jszyapi.com/api.php/provide/vod/" }
  ];

  function sanitizeCatalogSources(list) {
    if (!Array.isArray(list)) return [];
    const seen = new Set();
    const valid = [];
    for (const entry of list) {
      if (!entry || typeof entry.id !== "string" ||
          !/^[a-z0-9_-]{1,32}$/i.test(entry.id) ||
          typeof entry.name !== "string" || !entry.name.trim() ||
          typeof entry.api !== "string" ||
          !/^https?:\/\/[a-z0-9.-]+(?::\d+)?\//i.test(entry.api)) {
        continue;
      }
      const id = entry.id.toLowerCase();
      if (seen.has(id)) continue;
      seen.add(id);
      let host = "";
      try { host = new URL(entry.api).hostname.toLowerCase(); } catch (_) { continue; }
      if (!host) continue;
      valid.push({
        id,
        name: entry.name.trim().slice(0, 32),
        kind: ["huaren", "huashijie"].includes(entry.kind) ? entry.kind : "vod",
        host,
        api: entry.api
      });
    }
    return valid;
  }

  function sanitizeCatalogSites(list) {
    if (!Array.isArray(list)) return [];
    const seen = new Set();
    const valid = [];
    for (const entry of list) {
      if (!entry || typeof entry.name !== "string" || !entry.name.trim() ||
          typeof entry.url !== "string") {
        continue;
      }
      let parsed;
      try { parsed = new URL(entry.url); } catch (_) { continue; }
      if (!/^https?:$/.test(parsed.protocol) || parsed.username || parsed.password ||
          (parsed.protocol === "https:" && parsed.port && parsed.port !== "443") ||
          (parsed.protocol === "http:" && parsed.port && parsed.port !== "80")) {
        continue;
      }
      const name = entry.name.trim().slice(0, 32);
      const url = parsed.href;
      if (seen.has(url)) continue;
      seen.add(url);
      valid.push({ name, url });
    }
    return valid.slice(0, 60);
  }

  function migrateMovieSources(valid) {
    // v1.1.8: 最大 zuidazy wd does not filter; swap stored entry for
    // 新浪 so existing installs get the fix too.
    let migrated = false;
    const swapped = valid.map(entry => {
      if (entry.host === "zuidazy.me") {
        migrated = true;
        return { id: "xinlang", name: "新浪", kind: "vod",
          host: "api.xinlangapi.com",
          api: "https://api.xinlangapi.com/xinlangapi.php/provide/vod/" };
      }
      return entry;
    }).filter((entry, i, arr) => arr.findIndex(e => e.id === entry.id) === i);
    return { swapped, migrated };
  }

  function loadCachedCatalog() {
    try {
      const raw = localStorage.getItem(HOME_CATALOG_KEY);
      if (!raw) return null;
      const cached = JSON.parse(raw);
      if (!cached || typeof cached !== "object") return null;
      const sites = sanitizeCatalogSites(cached.sites);
      const sources = sanitizeCatalogSources(cached.sources);
      if (sites.length === 0 && sources.length === 0) return null;
      return {
        version: Number.isFinite(Number(cached.version)) ? Number(cached.version) : 0,
        fetchedAt: Number.isFinite(Number(cached.fetchedAt)) ? Number(cached.fetchedAt) : 0,
        sites: sites.length > 0 ? sites : null,
        sources: sources.length > 0 ? sources : null
      };
    } catch (_) { return null; }
  }

  function saveCachedCatalog(catalog) {
    try {
      localStorage.setItem(HOME_CATALOG_KEY, JSON.stringify(catalog));
    } catch (_) {}
  }

  function loadManualMovieSources() {
    try {
      const raw = localStorage.getItem(MOVIE_SOURCES_KEY);
      if (!raw) return null;
      const valid = sanitizeCatalogSources(JSON.parse(raw));
      if (valid.length === 0) return null;
      const { swapped, migrated } = migrateMovieSources(valid);
      if (migrated) {
        try { localStorage.setItem(MOVIE_SOURCES_KEY, JSON.stringify(swapped)); } catch (_) {}
      }
      return swapped.length > 0 ? swapped : null;
    } catch (_) {}
    return null;
  }

  // Priority: manual localStorage override > cached server catalog >
  // built-in defaults. The cache is only replaced by a successfully
  // fetched, sanitized catalog with a not-older version, so a bad or
  // stale response can never shrink the working list.
  let cachedCatalog = loadCachedCatalog();
  const manualSources = loadManualMovieSources();
  let movieSources = manualSources ||
    (cachedCatalog && cachedCatalog.sources) || DEFAULT_MOVIE_SOURCES;
  let homeSites = (cachedCatalog && cachedCatalog.sites) || DEFAULT_HOME_SITES;

  function applyCatalog(catalog) {
    if (!catalog) return;
    if (catalog.sites && catalog.sites.length > 0) {
      homeSites = catalog.sites;
      renderHomeSites();
    }
    if (!manualSources && catalog.sources && catalog.sources.length > 0) {
      const idsChanged = catalog.sources.map(s => s.id).join(",") !==
        movieSources.map(s => s.id).join(",");
      movieSources = catalog.sources;
      if (idsChanged) {
        movieSites = movieSources.concat([LIBVIO_SITE]);
        createSourceControls();
      }
    }
  }

  async function refreshHomeCatalog() {
    if (cachedCatalog && Date.now() - cachedCatalog.fetchedAt < HOME_CATALOG_TTL_MS) return;
    for (const url of HOME_CATALOG_URLS) {
      try {
        const controller = new AbortController();
        const timer = setTimeout(() => controller.abort(), HOME_CATALOG_TIMEOUT_MS);
        let response;
        try {
          response = await fetch(url, { signal: controller.signal, cache: "no-store", credentials: "omit" });
        } finally {
          clearTimeout(timer);
        }
        if (!response.ok) continue;
        const body = await readResponseText(response, HOME_CATALOG_MAX_BYTES);
        if (body.tooLarge) continue;
        let payload;
        try { payload = JSON.parse(body.text); } catch (_) { continue; }
        const sites = sanitizeCatalogSites(payload && payload.sites);
        const sources = sanitizeCatalogSources(payload && payload.sources);
        if (sites.length === 0 && sources.length === 0) continue;
        const version = Number.isFinite(Number(payload.version)) ? Number(payload.version) : 0;
        if (cachedCatalog && version > 0 && version < cachedCatalog.version) continue;
        cachedCatalog = {
          version,
          fetchedAt: Date.now(),
          sites: sites.length > 0 ? sites : null,
          sources: sources.length > 0 ? sources : null
        };
        saveCachedCatalog(cachedCatalog);
        applyCatalog(cachedCatalog);
        return;
      } catch (_) { /* try the next mirror URL */ }
    }
  }

  function renderHomeSites() {
    const grid = document.getElementById("home-site-grid");
    if (!grid) return;
    const fragment = document.createDocumentFragment();
    homeSites.forEach(site => {
      const link = document.createElement("a");
      link.href = site.url;
      link.textContent = site.name;
      fragment.append(link);
    });
    grid.replaceChildren(fragment);
  }

  let movieSites = movieSources.concat([LIBVIO_SITE]);
  let mode = ["movie", "anime", "audio"].includes(document.body.dataset.mode)
    ? document.body.dataset.mode : "av";
  function activeSites() {
    if (mode === "movie") return movieSites;
    if (mode === "anime") return animeSites;
    if (mode === "audio") return audioSites;
    return sites;
  }
  function modeHeading() {
    if (mode === "movie") return "电影搜索";
    if (mode === "anime") return "动漫搜索";
    if (mode === "audio") return "广播剧搜索";
    return "综合搜索";
  }
  function searchStateKey() {
    return SEARCH_STATE_KEYS[mode];
  }

  // Cold start: the search box must accept taps/IME immediately.
  // Non-essential work (catalog refresh, recommendations, restoring
  // a previous result set) runs in idle time after first paint
  // instead of competing with Gecko startup + first input.
  function whenIdle(fn, timeout = 1500) {
    if (typeof requestIdleCallback === "function") {
      requestIdleCallback(fn, { timeout });
    } else {
      setTimeout(fn, 350);
    }
  }

  let generation = 0;
  let activeQuery = "";
  let selectedSites = [];
  let searchDeadline = 0;
  let budgetTimer = null;
  let imageObserver = null;
  let restoringSearch = false;
  let scrollSaveTimer = null;
  const controllers = new Map();
  const cards = new Map();
  const results = new Map();
  const queuedTasks = [];
  const activeTasks = new Set();
  const pendingImages = new Set();

  function persistSearchState() {
    if (restoringSearch || !activeQuery || resultsPanel.hidden) return;
    try {
      const savedResults = {};
      results.forEach((result, siteId) => {
        savedResults[siteId] = serializeResult(result);
      });
      localStorage.setItem(searchStateKey(), JSON.stringify({
        v: 1,
        savedAt: Date.now(),
        query: activeQuery,
        selectedIds: selectedSites.map(site => site.id),
        results: savedResults,
        scrollY: Math.round(window.scrollY)
      }));
    } catch (_) {
      // Storage full/blocked: search still works, it just will not
      // survive navigation. Never let persistence break searching.
    }
  }

  function clearPersistedSearchState() {
    try { localStorage.removeItem(searchStateKey()); } catch (_) {}
  }

  function serializeResult(result) {
    return {
      status: result.status,
      // Never persist the cache-age suffix; it would go stale on restore.
      message: String(result.message || "").replace(/（缓存结果，\d+ 分钟前；点重试可重新查询）$/, ""),
      actionUrl: result.actionUrl || "",
      actionLabel: result.actionLabel || "",
      items: result.items.slice(0, 60).map(item => ({
        title: item.title,
        url: item.url,
        code: item.code || null,
        imageUrl: item.imageUrl || "",
        meta: item.meta || "",
        audio: item.audio && typeof item.audio === "object"
          ? { kind: String(item.audio.kind || ""), id: String(item.audio.id || "") }
          : null,
        episodes: Array.isArray(item.episodes)
          ? item.episodes.slice(0, 300).map(ep => ({ name: ep.name, url: ep.url }))
          : []
      }))
    };
  }

  function searchCacheKey(query, siteId) {
    return `${query.trim().toLowerCase()}\n${siteId}`;
  }

  function loadSearchCache() {
    let cache = {};
    try {
      const parsed = JSON.parse(localStorage.getItem(SEARCH_CACHE_KEYS[mode]) || "{}");
      if (parsed && typeof parsed === "object" && !Array.isArray(parsed)) cache = parsed;
    } catch (_) {}
    const now = Date.now();
    let pruned = false;
    for (const key of Object.keys(cache)) {
      const entry = cache[key];
      if (!entry || typeof entry.savedAt !== "number" ||
          now - entry.savedAt < 0 || now - entry.savedAt > SEARCH_CACHE_TTL_MS) {
        delete cache[key];
        pruned = true;
      }
    }
    if (pruned) saveSearchCache(cache);
    return cache;
  }

  function saveSearchCache(cache) {
    try {
      const keys = Object.keys(cache)
        .sort((a, b) => (cache[a].savedAt || 0) - (cache[b].savedAt || 0));
      while (keys.length > SEARCH_CACHE_MAX_ENTRIES) delete cache[keys.shift()];
      localStorage.setItem(SEARCH_CACHE_KEYS[mode], JSON.stringify(cache));
    } catch (_) {
      // Quota: drop the oldest half and retry once; cache is best-effort.
      try {
        const keys = Object.keys(cache)
          .sort((a, b) => (cache[a].savedAt || 0) - (cache[b].savedAt || 0));
        keys.slice(0, Math.ceil(keys.length / 2)).forEach(key => delete cache[key]);
        localStorage.setItem(SEARCH_CACHE_KEYS[mode], JSON.stringify(cache));
      } catch (_) {}
    }
  }

  function cachedResult(site, query) {
    const entry = loadSearchCache()[searchCacheKey(query, site.id)];
    if (!entry) return null;
    const result = sanitizeSavedResult(site, entry.result);
    if (!result || (result.status !== "SUCCESS" && result.status !== "EMPTY")) return null;
    const minutes = Math.max(0, Math.round((Date.now() - entry.savedAt) / 60000));
    result.message = `${result.message}（缓存结果，${minutes} 分钟前；点重试可重新查询）`;
    result.fromCache = true;
    return result;
  }

  function storeCachedResult(site, query, result) {
    if (result.fromCache || (result.status !== "SUCCESS" && result.status !== "EMPTY")) return;
    const cache = loadSearchCache();
    cache[searchCacheKey(query, site.id)] = { savedAt: Date.now(), result: serializeResult(result) };
    saveSearchCache(cache);
  }

  function evictCachedResult(site, query) {
    const cache = loadSearchCache();
    if (delete cache[searchCacheKey(query, site.id)]) saveSearchCache(cache);
  }

  function sanitizeSavedResult(site, raw) {
    if (!raw || typeof raw !== "object" || !Array.isArray(raw.items)) return null;
    const statuses = ["SUCCESS", "EMPTY", "PARSE_ERROR", "NETWORK_ERROR", "TIMEOUT"];
    const items = [];
    for (const item of raw.items.slice(0, 60)) {
      if (!item || typeof item.title !== "string" || typeof item.url !== "string") continue;
      const episodes = Array.isArray(item.episodes)
        ? item.episodes.slice(0, 300)
            .filter(ep => ep && typeof ep.name === "string" && isEpisodeUrl(ep.url))
            .map(ep => ({ name: ep.name.slice(0, 64), url: ep.url }))
        : [];
      // Movie items open the in-page detail/episode view; their url is
      // just the first episode on an arbitrary CDN host. AV items must
      // stay on the source host as before.
      if (episodes.length === 0 && !allowsUrl(item.url, site)) continue;
      let imageUrl = "";
      if (typeof item.imageUrl === "string" && /^https?:\/\//.test(item.imageUrl)) {
        imageUrl = item.imageUrl;
      }
      items.push({
        title: item.title.slice(0, 300),
        url: episodes.length > 0 ? episodes[0].url : item.url,
        code: typeof item.code === "string" ? item.code.slice(0, 64) : null,
        imageUrl,
        meta: typeof item.meta === "string" ? item.meta.slice(0, 200) : "",
        audio: item.audio && ["netease", "bilibili", "ximalaya"].includes(item.audio.kind) &&
            /^[A-Za-z0-9]{1,32}$/.test(String(item.audio.id || ""))
          ? { kind: item.audio.kind, id: String(item.audio.id) } : null,
        episodes
      });
    }
    return {
      status: statuses.includes(raw.status) ? raw.status : "SUCCESS",
      message: typeof raw.message === "string" ? raw.message.slice(0, 300) : "",
      actionUrl: typeof raw.actionUrl === "string" && allowsUrl(raw.actionUrl, site)
        ? raw.actionUrl : "",
      actionLabel: typeof raw.actionLabel === "string" ? raw.actionLabel.slice(0, 64) : "",
      items
    };
  }

  function loadPersistedSearchState() {
    let raw = null;
    try { raw = localStorage.getItem(searchStateKey()); } catch (_) {}
    if (!raw) return null;
    let state = null;
    try { state = JSON.parse(raw); } catch (_) {}
    const age = state && typeof state.savedAt === "number" ? Date.now() - state.savedAt : -1;
    if (!state || state.v !== 1 || age < 0 || age > SEARCH_STATE_TTL_MS ||
        typeof state.query !== "string" || !state.query.trim() ||
        state.query.length > 256 || !Array.isArray(state.selectedIds)) {
      clearPersistedSearchState();
      return null;
    }
    return state;
  }

  // Re-render the previous search from storage only: no fetch, no queue,
  // so the bounded-concurrency machinery is untouched. Sources that had
  // not finished when the user tapped away come back as retryable.
  function restoreSearchState() {
    const state = loadPersistedSearchState();
    if (!state) return;
    const selected = state.selectedIds
      .map(id => activeSites().find(site => site.id === id))
      .filter(Boolean);
    if (selected.length === 0) {
      clearPersistedSearchState();
      return;
    }
    restoringSearch = true;
    try {
      generation++;
      activeQuery = state.query;
      selectedSites = selected;
      searchDeadline = Date.now() + SOURCE_TIMEOUT_MS;
      input.value = state.query;
      selectedCheckboxes().forEach(checkbox => {
        checkbox.checked = selected.some(site => site.id === checkbox.dataset.sourceId);
      });
      searchHeading.textContent = `${modeHeading()}：${state.query}`;
      resultsPanel.hidden = false;
      selected.forEach(site => {
        const card = makeCard(site);
        cards.set(site.id, card);
        sourceResults.append(card.card);
        const saved = state.results ? sanitizeSavedResult(site, state.results[site.id]) : null;
        if (saved) {
          renderResult(site, saved, { generation, rendered: false });
        } else {
          card.state.textContent = "上次搜索未完成，可点重试单独查询这个来源。";
          card.state.className = "source-result-state timeout";
          card.retry.disabled = false;
        }
      });
      updateSummary();
      report("已恢复上次搜索结果，未重新请求；重新搜索将覆盖。");
      const scrollY = Number.isFinite(state.scrollY) ? state.scrollY : 0;
      if (scrollY > 0) {
        requestAnimationFrame(() => requestAnimationFrame(() => window.scrollTo(0, scrollY)));
      }
    } finally {
      restoringSearch = false;
    }
  }

  function report(message, isError = false) {
    status.textContent = message;
    status.classList.toggle("error", isError);
  }

  async function callClint(action) {
    try {
      if (!globalThis.browser?.runtime?.sendNativeMessage) {
        throw new Error("浏览器首页桥接暂不可用，请返回后重试。");
      }
      const message = { k: "home", action };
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
    if (Array.isArray(site.extraHosts) && site.extraHosts.includes(host)) return true;
    return host === root || host.endsWith(`.${root}`);
  }

  function isEpisodeUrl(raw) {
    if (typeof raw !== "string") return false;
    let url;
    try { url = new URL(raw); } catch (_) { return false; }
    if (!(url.protocol === "https:" || url.protocol === "http:") || url.username || url.password) return false;
    return /\.m3u8$/i.test(url.pathname);
  }

  // MacCMS collection API: vod_play_from / vod_play_url hold parallel
  // source groups separated by "$$$"; episodes inside a group are
  // "name$url" joined by "#". Quantum/Feifan put a share-page group
  // first and the direct m3u8 group (lzm3u8/ffm3u8) second, so pick
  // the group whose episodes are actually .m3u8 links.
  function parseVodApi(payload, site) {
    if (!payload || !Array.isArray(payload.list)) {
      return { status: "PARSE_ERROR", items: [], message: "采集接口没有返回可识别的数据。" };
    }
    if (payload.list.length === 0) {
      return { status: "EMPTY", items: [], message: "该来源没有匹配结果。" };
    }
    const items = [];
    for (const vod of payload.list.slice(0, 20)) {
      if (!vod || typeof vod !== "object") continue;
      const title = String(vod.vod_name || "").trim();
      if (!title) continue;
      const fromGroups = String(vod.vod_play_from || "").split("$$$");
      const urlGroups = String(vod.vod_play_url || "").split("$$$");
      let episodes = [];
      let bestScore = -1;
      urlGroups.forEach((group, index) => {
        const eps = group.split("#").map(part => {
          const cut = part.indexOf("$");
          if (cut < 0) return null;
          const name = part.slice(0, cut).trim() || "正片";
          const url = part.slice(cut + 1).trim();
          return isEpisodeUrl(url) ? { name: name.slice(0, 64), url } : null;
        }).filter(Boolean);
        const from = (fromGroups[index] || "").toLowerCase();
        const score = eps.length === 0 ? -1 : (from.includes("m3u8") ? 1000 : 0) + eps.length;
        if (score > bestScore) {
          bestScore = score;
          episodes = eps;
        }
      });
      if (episodes.length === 0) continue;
      let imageUrl = "";
      const pic = String(vod.vod_pic || "").trim();
      if (/^https?:\/\//.test(pic)) imageUrl = pic;
      const meta = [vod.vod_year, vod.type_name, vod.vod_remarks]
        .map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      items.push({
        title: title.slice(0, 300),
        url: episodes[0].url,
        code: null,
        imageUrl,
        meta: meta.slice(0, 200),
        episodes: episodes.slice(0, 300)
      });
    }
    if (items.length === 0) {
      return { status: "PARSE_ERROR", items: [], message: "接口有数据，但没有可直链播放的 m3u8 分集。" };
    }
    const total = Number(payload.total);
    return {
      status: "SUCCESS",
      items,
      message: `找到 ${items.length} 条结果${Number.isFinite(total) && total > items.length ? `（共 ${total} 条，仅显示前 ${items.length} 条）` : ""}。点标题看分集。`
    };
  }

  function parseHuarenSuggest(payload, site) {
    if (!payload || !Array.isArray(payload.list)) {
      return { status: "PARSE_ERROR", items: [], message: "华人直播建议接口没有返回可识别的数据。" };
    }
    if (payload.list.length === 0) {
      return { status: "EMPTY", items: [], message: "华人直播没有匹配结果。" };
    }
    const items = [];
    for (const entry of payload.list.slice(0, 20)) {
      const id = Number(entry?.id);
      const title = String(entry?.name || "").trim();
      if (!title || !Number.isInteger(id) || id <= 0) continue;
      const url = `https://${site.host}/voddetail/${id}.html`;
      if (!allowsUrl(url, site)) continue;
      items.push({ title: title.slice(0, 300), url, code: null, imageUrl: "", meta: "点进详情页选集播放", episodes: [] });
    }
    if (items.length === 0) {
      return { status: "PARSE_ERROR", items: [], message: "华人直播返回数据，但没有可用条目。" };
    }
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果。` };
  }

  function createSourceControls() {
    const fragment = document.createDocumentFragment();
    activeSites().forEach(site => {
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
    retry.addEventListener("click", () => enqueueSource(site, generation, true));
    return { card, retry, state, list };
  }

  function updateSummary() {
    const completed = results.size;
    const total = selectedSites.length;
    const count = Array.from(results.values()).reduce((sum, result) => sum + result.items.length, 0);
    const running = activeTasks.size;
    const queued = queuedTasks.length;
    const unfinished = completed < total;
    if (total === 0) {
      searchSummary.textContent = "尚未开始搜索。";
      return;
    }
    if (!unfinished) {
      searchSummary.textContent = `已完成 ${completed} / ${total} 个来源 · 找到 ${count} 条`;
      report(`综合搜索完成：${count} 条结果，${total} 个来源已返回。`);
      return;
    }
    if (running === 0 && queued === 0) {
      // Should be unreachable with the budget watchdog; if it ever happens,
      // say so and re-enable retry instead of leaving a silent "no network".
      searchSummary.textContent = `已完成 ${completed} / ${total} 个来源 · 找到 ${count} 条 · 其余来源已停止，可逐个重试`;
      report("综合搜索已停止：未完成来源可点重试，或重新搜索。", true);
      selectedSites.forEach(site => {
        if (!results.has(site.id)) {
          const card = cards.get(site.id);
          if (card) card.retry.disabled = false;
        }
      });
      return;
    }
    searchSummary.textContent =
      `已完成 ${completed} / ${total} 个来源 · 找到 ${count} 条 · 正在查询 ${running} 个 · 排队 ${queued} 个`;
  }

  function cancelImagesIn(container) {
    if (!container) return;
    container.querySelectorAll("img").forEach(image => {
      imageObserver?.unobserve(image);
      pendingImages.delete(image);
      image.removeAttribute("src");
      delete image.dataset.src;
    });
  }

  function cancelPendingImages() {
    imageObserver?.disconnect();
    imageObserver = null;
    pendingImages.forEach(image => {
      image.removeAttribute("src");
      delete image.dataset.src;
    });
    pendingImages.clear();
  }

  function observeImage(image, url) {
    image.dataset.src = url;
    pendingImages.add(image);
    if (!("IntersectionObserver" in globalThis)) {
      pendingImages.delete(image);
      image.src = url;
      return;
    }
    if (!imageObserver) {
      imageObserver = new IntersectionObserver(entries => {
        entries.forEach(entry => {
          if (!entry.isIntersecting) return;
          const target = entry.target;
          imageObserver?.unobserve(target);
          pendingImages.delete(target);
          if (target.dataset.src) target.src = target.dataset.src;
        });
      }, { rootMargin: "200px" });
    }
    imageObserver.observe(image);
  }

  function renderResult(site, result, task) {
    if (!task || task.generation !== generation || task.rendered) return;
    const card = cards.get(site.id);
    if (!card) return;
    task.rendered = true;
    results.set(site.id, result);
    card.retry.disabled = false;
    card.state.textContent = result.message;
    card.state.className = `source-result-state ${result.status.toLowerCase()}`;
    cancelImagesIn(card.list);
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
        if ("fetchPriority" in image) image.fetchPriority = "low";
        image.addEventListener("error", () => {
          imageObserver?.unobserve(image);
          pendingImages.delete(image);
          image.remove();
          link.classList.add("no-image");
        }, { once: true });
        link.append(image);
        // Do not assign src yet: 14 sources x 20 cards would otherwise
        // start hundreds of thumbnail requests and starve later searches.
        // observeImage loads only near-viewport covers and a new search
        // cancels every still-pending one.
        image.dataset.pendingUrl = item.imageUrl;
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
      if (item.meta) {
        const meta = document.createElement("span");
        meta.className = "source-result-code";
        meta.textContent = item.episodes?.length > 1
          ? `${item.meta} · 共 ${item.episodes.length} 集`
          : item.meta;
        content.append(meta);
      }
      if (item.episodes?.length > 0) {
        link.href = "#";
        link.addEventListener("click", event => {
          event.preventDefault();
          persistSearchState();
          openPlayPage(site, item);
        });
      } else if (item.audio) {
        // Lazy episode list: fetch direct-stream episodes on click,
        // then play in-page instead of dumping the user on the
        // platform detail page (2027-01-01 user verdict).
        link.addEventListener("click", async event => {
          event.preventDefault();
          if (link.dataset.loading) return;
          link.dataset.loading = "1";
          const oldState = card.state.textContent;
          card.state.textContent = `正在拉取《${item.title}》集列表…`;
          try {
            const episodes = await fetchAudioEpisodes(item);
            if (!episodes.length) throw new Error("empty");
            persistSearchState();
            openPlayPage(site, { ...item, episodes });
          } catch (_) {
            delete link.dataset.loading;
            card.state.textContent =
              `《${item.title}》集列表拉取失败，点标题可去原站，或换个源试试。`;
            card.state.className = "source-result-state network_error";
            link.removeAttribute("data-loading");
            setTimeout(() => { card.state.textContent = oldState; }, 6000);
          }
        });
      }
      link.append(content);
      card.list.append(link);
      const image = link.querySelector("img[data-pending-url]");
      if (image) {
        const url = image.dataset.pendingUrl;
        delete image.dataset.pendingUrl;
        observeImage(image, url);
      }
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
    if (!restoringSearch && activeQuery) storeCachedResult(site, activeQuery, result);
    persistSearchState();
    updateSummary();
  }

  function textOf(element, selector) {
    return element.querySelector(selector)?.textContent?.trim() || "";
  }

  function imageUrlOf(card, anchor, baseUrl, site) {
    // Covers are often NOT inside the title card: MacCMS themes put
    // the thumb in a sibling (a.lazyload[data-original], .video_cover
    // img, .detail-pic img[data-src], background-image style), so
    // climb ancestors while they still hold only this result's link.
    const scopes = [anchor, card];
    let scope = card;
    for (let depth = 0; depth < 5 && scope?.parentElement; depth++) {
      scope = scope.parentElement;
      if (site && scope.querySelectorAll(site.linkSelector).length > 1) break;
      scopes.push(scope);
      if (scope.tagName === "LI") break;
    }
    const candidates = [];
    for (const root of scopes) {
      root.querySelectorAll?.("img").forEach(image => {
        candidates.push(image.getAttribute("data-src"), image.getAttribute("data-lazy-src"),
          image.getAttribute("data-original"), image.getAttribute("data-original-src"));
        const srcset = image.getAttribute("data-srcset") || image.getAttribute("srcset") || "";
        candidates.push(srcset.split(",").map(part => part.trim().split(/\s+/)[0]).filter(Boolean).pop());
        candidates.push(image.getAttribute("src"));
      });
      root.querySelectorAll?.("a[data-original], [data-original]").forEach(el => {
        candidates.push(el.getAttribute("data-original"));
      });
      const styled = [root, ...(root.querySelectorAll?.("[style*='background']") || [])];
      for (const el of styled) {
        const style = el.getAttribute?.("style") || "";
        const match = style.match(/url\(["']?([^"')]+)["']?\)/i);
        if (match) candidates.push(match[1]);
      }
      if (candidates.some(Boolean)) break;
    }
    for (const candidate of candidates) {
      if (!candidate || /^data:/i.test(candidate.trim())) continue;
      try {
        const url = new URL(candidate.trim(), baseUrl);
        if (url.protocol === "http:") url.protocol = "https:";
        if (url.protocol !== "https:" || url.username || url.password || (url.port && url.port !== "443")) continue;
        url.hash = "";
        if (url.hostname.toLowerCase() === "vdownload.hembed.com") {
          url.hostname = "1497203185.rsc.cdn77.org";
        }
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
      const imageUrl = imageUrlOf(card, anchor, baseUrl, site);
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

  function parseIwara(payload, query, site) {
    if (!payload || !Array.isArray(payload.results)) {
      return { status: "PARSE_ERROR", items: [], message: "Iwara 搜索接口没有返回可识别的视频数据。" };
    }
    if (payload.results.length === 0) {
      return { status: "EMPTY", items: [], message: "Iwara 当前搜索没有匹配结果。" };
    }
    const queryCode = normalizeCode(query);
    const found = new Map();
    payload.results.forEach(video => {
      if (!video || typeof video !== "object") return;
      const id = String(video.id || "");
      if (!/^[A-Za-z0-9]{8,32}$/.test(id)) return;
      const title = String(video.title || "").trim();
      if (!title) return;
      const slug = String(video.slug || "").trim();
      const url = new URL(`/video/${id}${slug ? `/${encodeURIComponent(slug)}` : ""}`, "https://www.iwara.tv");
      if (!allowsUrl(url.href, site) || !site.detailPath.test(url.pathname)) return;
      const code = extractCode(title);
      if (queryCode && (!code || compactCode(code) !== compactCode(queryCode))) return;
      let imageUrl = "";
      const fileId = String(video.file?.id || video.thumbnail?.id || "");
      if (/^[0-9a-f]{8}(?:-[0-9a-f]{4}){3}-[0-9a-f]{12}$/i.test(fileId)) {
        imageUrl = `https://i.iwara.tv/image/thumbnail/${fileId}/thumbnail-00.jpg`;
      }
      const meta = [video.user?.name || video.user?.username,
        Number.isFinite(video.numViews) ? `${video.numViews} 次观看` : ""]
        .map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      if (!found.has(url.href)) found.set(url.href, { title, url: url.href, code, imageUrl, meta });
    });
    if (found.size === 0) {
      return queryCode
        ? { status: "EMPTY", items: [], message: "页面有结果，但没有符合的精确番号。" }
        : { status: "PARSE_ERROR", items: [], message: "Iwara 返回视频数据，但没有可用的标题或安全链接。" };
    }
    const items = Array.from(found.values());
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果。` };
  }

  function parseHanimeTv(payload, query, site) {
    let hits = payload?.hits;
    if (typeof hits === "string") {
      try { hits = JSON.parse(hits); } catch (_) { hits = null; }
    }
    if (!Array.isArray(hits)) {
      return { status: "PARSE_ERROR", items: [], message: "Hanime.tv 搜索接口没有返回可识别的视频数据。" };
    }
    if (hits.length === 0) {
      return { status: "EMPTY", items: [], message: "Hanime.tv 当前搜索没有匹配结果。" };
    }
    const found = new Map();
    hits.forEach(video => {
      if (!video || typeof video !== "object") return;
      const slug = String(video.slug || "").trim();
      if (!/^[A-Za-z0-9-]+$/.test(slug)) return;
      const title = String(video.name || "").trim();
      if (!title) return;
      const url = new URL(`/videos/hentai/${slug}`, "https://hanime.tv");
      if (!allowsUrl(url.href, site) || !site.detailPath.test(url.pathname)) return;
      let imageUrl = "";
      for (const candidate of [video.cover_url, video.poster_url]) {
        if (typeof candidate !== "string" || !/^https:\/\//i.test(candidate)) continue;
        imageUrl = candidate;
        break;
      }
      const meta = [video.brand,
        Number.isFinite(video.views) ? `${video.views} 次观看` : ""]
        .map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      if (!found.has(url.href)) found.set(url.href, { title, url: url.href, code: null, imageUrl, meta });
    });
    if (found.size === 0) {
      return { status: "PARSE_ERROR", items: [], message: "Hanime.tv 返回视频数据，但没有可用的标题或安全链接。" };
    }
    const items = Array.from(found.values());
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果。` };
  }

  function parseGirigiri(payload, query, site) {
    const rows = payload?.info?.rows;
    if (!Array.isArray(rows)) {
      return { status: "PARSE_ERROR", items: [], message: "GiriGiri爱 搜索接口没有返回可识别的视频数据。" };
    }
    if (rows.length === 0) {
      return { status: "EMPTY", items: [], message: "GiriGiri爱 当前搜索没有匹配结果。" };
    }
    const found = new Map();
    rows.forEach(video => {
      if (!video || typeof video !== "object") return;
      const id = String(video.vod_id || "");
      if (!/^\d+$/.test(id)) return;
      const title = String(video.vod_name || "").trim();
      if (!title) return;
      const url = new URL(`/detail/${id}`, "https://ani.girigirilove.com");
      if (!allowsUrl(url.href, site) || !site.detailPath.test(url.pathname)) return;
      const imageUrl = /^https:\/\//i.test(video.vod_pic || "") ? video.vod_pic : "";
      const meta = [video.vod_year, video.vod_remarks,
        video.vod_score ? `评分 ${video.vod_score}` : ""]
        .map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      if (!found.has(url.href)) found.set(url.href, { title, url: url.href, code: null, imageUrl, meta });
    });
    if (found.size === 0) {
      return { status: "PARSE_ERROR", items: [], message: "GiriGiri爱 返回视频数据，但没有可用的标题或安全链接。" };
    }
    const items = Array.from(found.values());
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果。` };
  }

  function parseHuashijie(payload, query, site) {
    const rows = payload?.info?.vod?.list;
    if (!Array.isArray(rows)) {
      return { status: "PARSE_ERROR", items: [], message: "华视界搜索接口没有返回可识别的视频数据。" };
    }
    if (rows.length === 0) {
      return { status: "EMPTY", items: [], message: "华视界当前搜索没有匹配结果。" };
    }
    const found = new Map();
    rows.forEach(video => {
      if (!video || typeof video !== "object") return;
      const title = String(video.name || "").trim();
      const link = String(video.link || "");
      if (!title || !/^\/index\.php\/vod\/detail\/id\/\d+\.html$/.test(link)) return;
      const url = new URL(link, "https://huashijie.tv");
      if (!allowsUrl(url.href, site)) return;
      const imageUrl = /^https:\/\//i.test(video.pic || "") ? video.pic : "";
      const meta = [video.year, video.remarks, video.area]
        .map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      if (!found.has(url.href)) found.set(url.href, { title, url: url.href, code: null, imageUrl, meta });
    });
    if (found.size === 0) {
      return { status: "PARSE_ERROR", items: [], message: "华视界返回视频数据，但没有可用的标题或安全链接。" };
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

  async function cancelResponseBody(response) {
    if (!response?.body || response.bodyUsed) return;
    try {
      // Never let body cleanup itself hang the scheduler slot.
      await Promise.race([
        response.body.cancel(),
        new Promise(resolve => setTimeout(resolve, 250))
      ]);
    } catch (_) {}
  }

  async function readResponseText(response, maxBytes) {
    if (!response.body) {
      const text = await response.text();
      return { text, tooLarge: new TextEncoder().encode(text).byteLength > maxBytes };
    }
    const reader = response.body.getReader();
    const decoder = new TextDecoder();
    let text = "";
    let total = 0;
    try {
      while (true) {
        const { done, value } = await reader.read();
        if (done) break;
        total += value.byteLength;
        if (total > maxBytes) {
          // Stop the download instead of buffering an unbounded page;
          // cancelling also frees the Gecko connection for reuse.
          try { await reader.cancel(); } catch (_) {}
          return { text, tooLarge: true };
        }
        text += decoder.decode(value, { stream: true });
      }
      text += decoder.decode();
      return { text, tooLarge: false };
    } catch (error) {
      try { await reader.cancel(); } catch (_) {}
      throw error;
    } finally {
      try { reader.releaseLock(); } catch (_) {}
    }
  }

  function throwIfAborted(signal) {
    if (signal.aborted) {
      const error = new Error("Search request aborted");
      error.name = "AbortError";
      throw error;
    }
  }

  // Independent play page (2026-12-18, modelled on 2BTV): clicking a
  // movie result used to stack the detail/player under the result list.
  // Now the payload (this item plus same-title items from other sources,
  // for source switching) goes to localStorage and we navigate to
  // play.html; returning restores results/scroll from persisted state.
  const PLAY_KEY = "clint-movie-play-v1";
  function normalizeTitle(title) {
    return String(title || "").toLowerCase().replace(/[\s\u3000·・:：\-—_()（）\[\]]+/g, "");
  }
  function openPlayPage(site, item) {
    const wanted = normalizeTitle(item.title);
    const variants = [];
    let current = 0;
    activeSites().forEach(other => {
      const result = results.get(other.id);
      if (!result || !Array.isArray(result.items)) return;
      result.items.forEach(candidate => {
        if (!candidate.episodes?.length) return;
        if (normalizeTitle(candidate.title) !== wanted) return;
        if (candidate === item) current = variants.length;
        variants.push({
          sourceName: other.name,
          meta: candidate.meta || "",
          episodes: candidate.episodes.slice(0, 300)
            .map(ep => ({ name: ep.name, url: ep.url }))
        });
      });
    });
    if (!variants.some(v => v.episodes[0]?.url === item.episodes[0]?.url)) {
      variants.unshift({
        sourceName: site.name,
        meta: item.meta || "",
        episodes: item.episodes.slice(0, 300).map(ep => ({ name: ep.name, url: ep.url }))
      });
      current = 0;
    }
    try {
      localStorage.setItem(PLAY_KEY, JSON.stringify({
        title: item.title, current, variants, savedAt: Date.now(),
        back: mode === "audio" ? "audio.html" : "movie.html"
      }));
    } catch (_) {}
    persistSearchState();
    window.location.href = "play.html";
  }

  // Collection APIs send no CORS headers and several are http-only;
  // the extension page's <all_urls> host permission covers the fetch,
  // and index.html CSP connect-src lists each API host. Content-Type
  // is often text/html even for JSON, so parse the body regardless.
  async function fetchMovieSource(site, query, signal) {
    const requestUrl = site.kind === "huaren"
      ? `${site.api}?mid=1&wd=${encodeParam(query)}&limit=20`
      : site.kind === "huashijie"
        ? `${site.api}?module=all&limit=24&page=1&wd=${encodeParam(query)}`
        : `${site.api}?ac=videolist&wd=${encodeParam(query)}`;
    if (!allowsUrl(requestUrl, site)) {
      return { status: "PARSE_ERROR", items: [], message: "接口网址不在允许的来源域名。" };
    }
    let response = null;
    try {
      try {
        response = await fetch(requestUrl, { signal, cache: "no-store", credentials: "omit" });
      } catch (firstError) {
        // Some collection APIs answer on only one scheme from mainland
        // networks (or redirect http->https to a host CSP rejects);
        // retry once on the other scheme before giving up.
        if (signal.aborted) throw firstError;
        const altUrl = requestUrl.startsWith("https://")
          ? "http://" + requestUrl.slice(8) : "https://" + requestUrl.slice(7);
        response = await fetch(altUrl, { signal, cache: "no-store", credentials: "omit" });
      }
      throwIfAborted(signal);
      if (response.status === 429) {
        await cancelResponseBody(response);
        return { status: "NETWORK_ERROR", items: [], message: "来源暂时限制查询，请稍后重试。" };
      }
      if (!response.ok) {
        await cancelResponseBody(response);
        return { status: "NETWORK_ERROR", items: [], message: `来源返回 HTTP ${response.status}。` };
      }
      const body = await readResponseText(response, MAX_HTML_BYTES);
      if (body.tooLarge) {
        return { status: "PARSE_ERROR", items: [], message: "接口数据超过安全解析上限。" };
      }
      let payload;
      try { payload = JSON.parse(body.text); } catch (_) {
        return { status: "PARSE_ERROR", items: [], message: "接口未返回 JSON 数据（可能被验证页拦截）。" };
      }
      throwIfAborted(signal);
      return site.kind === "huaren" ? parseHuarenSuggest(payload, site)
        : site.kind === "huashijie" ? parseHuashijie(payload, query, site) : parseVodApi(payload, site);
    } catch (error) {
      await cancelResponseBody(response);
      throw error;
    }
  }

  function parseMissevan(payload, site) {
    const datas = payload?.info?.Datas;
    if (!payload?.success || !Array.isArray(datas)) {
      return { status: "PARSE_ERROR", items: [], message: "猫耳FM 搜索接口没有返回可识别的数据。" };
    }
    if (datas.length === 0) {
      return { status: "EMPTY", items: [], message: "猫耳FM 没有匹配结果。" };
    }
    const items = [];
    for (const drama of datas) {
      if (items.length >= 30) break;
      // Free only: pay_type 2 is paid (钻石); any other non-zero
      // pay_type or a positive price is not proven free, drop it.
      if (Number(drama?.pay_type || 0) !== 0 || Number(drama?.price || 0) > 0) continue;
      const id = Number(drama?.id);
      const title = String(drama?.name || "").trim();
      if (!title || !Number.isInteger(id) || id <= 0) continue;
      const url = `https://www.missevan.com/mdrama/drama/${id}`;
      if (!allowsUrl(url, site)) continue;
      const cover = String(drama.cover || "").trim();
      const meta = [drama.type_name, drama.author, drama.newest ? `最新：${drama.newest}` : "", "免费"]
        .map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      items.push({
        title: title.slice(0, 300), url, code: null,
        imageUrl: /^https?:\/\//.test(cover) ? cover : "",
        meta: meta.slice(0, 200), episodes: []
      });
    }
    if (items.length === 0) {
      return { status: "EMPTY", items: [], message: "猫耳FM 没有免费结果（付费已过滤）。" };
    }
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条免费结果，点标题进猫耳FM详情页收听。` };
  }

  function parseXimalaya(payload, site) {
    const docs = payload?.data?.result?.response?.docs;
    if (!Array.isArray(docs)) {
      return { status: "PARSE_ERROR", items: [], message: "喜马拉雅搜索接口没有返回可识别的数据。" };
    }
    if (docs.length === 0) {
      return { status: "EMPTY", items: [], message: "喜马拉雅没有匹配结果。" };
    }
    const items = [];
    for (const doc of docs) {
      if (items.length >= 30) break;
      if (doc?.is_paid) continue; // free only (user 2027-01-01)
      const id = Number(doc?.id);
      const title = String(doc?.title || "").replace(/<[^>]*>/g, "").trim();
      if (!title || !Number.isInteger(id) || id <= 0) continue;
      const url = `https://www.ximalaya.com/album/${id}`;
      if (!allowsUrl(url, site)) continue;
      let cover = String(doc.cover_path || "").trim();
      if (cover.startsWith("//")) cover = `https:${cover}`;
      const meta = [
        doc.category_title,
        Number(doc.tracks) > 0 ? `共 ${doc.tracks} 集` : "",
        doc.is_finished ? "已完结" : "",
        "免费",
        doc.nickname
      ].map(value => String(value || "").trim()).filter(Boolean).join(" · ");
      items.push({
        title: title.slice(0, 300), url, code: null,
        imageUrl: /^https?:\/\//.test(cover) ? cover : "",
        meta: meta.slice(0, 200), episodes: [], audio: { kind: "ximalaya", id: String(id) }
      });
    }
    if (items.length === 0) {
      return { status: "EMPTY", items: [], message: "喜马拉雅没有免费结果（付费已过滤）。" };
    }
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条免费结果，点标题拉集列表页内播放。` };
  }


  function parseNetease(payload, site) {
    const radios = payload?.result?.djRadios;
    if (!Array.isArray(radios)) {
      return { status: "PARSE_ERROR", items: [], message: "网易云播客搜索接口没有返回可识别的数据。" };
    }
    const items = [];
    for (const radio of radios) {
      if (items.length >= 30) break;
      if (Number(radio?.radioFeeType || 0) !== 0) continue; // free only
      const id = Number(radio?.id);
      const title = String(radio?.name || "").trim();
      if (!title || !Number.isInteger(id) || id <= 0) continue;
      const url = `https://music.163.com/#/djradio?id=${id}`;
      const cover = String(radio.picUrl || "").trim().replace(/^http:/, "https:");
      const meta = [
        Number(radio.programCount) > 0 ? `共 ${radio.programCount} 集` : "",
        "免费", radio.dj?.nickname
      ].map(v => String(v || "").trim()).filter(Boolean).join(" · ");
      items.push({
        title: title.slice(0, 300), url, code: null,
        imageUrl: /^https:\/\//.test(cover) ? cover : "",
        meta: meta.slice(0, 200), episodes: [],
        audio: { kind: "netease", id: String(id) }
      });
    }
    if (items.length === 0) {
      return { status: radios.length ? "EMPTY" : "EMPTY", items: [],
        message: radios.length ? "网易云播客没有免费结果（付费已过滤）。" : "网易云播客没有匹配结果。" };
    }
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条免费结果，点标题拉集列表页内播放。` };
  }

  function parseBilibili(payload, site) {
    const groups = payload?.data?.result;
    if (!Array.isArray(groups)) {
      return { status: "PARSE_ERROR", items: [], message: "B站搜索接口没有返回可识别的数据（可能被风控）。" };
    }
    const videos = groups.find(g => g?.result_type === "video")?.data;
    if (!Array.isArray(videos) || videos.length === 0) {
      return { status: "EMPTY", items: [], message: "B站没有匹配结果。" };
    }
    const items = [];
    for (const video of videos) {
      if (items.length >= 30) break;
      const bvid = String(video?.bvid || "").trim();
      const title = String(video?.title || "").replace(/<[^>]*>/g, "").trim();
      if (!title || !/^BV[0-9A-Za-z]{10}$/.test(bvid)) continue;
      // Drop obvious non-drama noise (讲解/点播/无声) when present.
      if (video.is_pay || video.badgepay) continue; // free only
      if (/讲解|点播|无声版|reaction/i.test(title)) continue;
      let cover = String(video.pic || "").trim();
      if (cover.startsWith("//")) cover = `https:${cover}`;
      cover = cover.replace(/^http:/, "https:");
      const meta = [video.duration ? `时长 ${video.duration}` : "", "免费", video.author]
        .map(v => String(v || "").trim()).filter(Boolean).join(" · ");
      items.push({
        title: title.slice(0, 300),
        url: `https://www.bilibili.com/video/${bvid}`, code: null,
        imageUrl: /^https:\/\//.test(cover) ? cover : "",
        meta: meta.slice(0, 200), episodes: [],
        audio: { kind: "bilibili", id: bvid }
      });
    }
    if (items.length === 0) {
      return { status: "EMPTY", items: [], message: "B站没有可用结果。" };
    }
    return { status: "SUCCESS", items, message: `找到 ${items.length} 条结果，点标题拉分P页内播放（只放音频）。` };
  }

  async function fetchJson(url, timeoutMs) {
    const resp = await fetch(url, {
      signal: AbortSignal.timeout(timeoutMs || 12000),
      cache: "no-store", credentials: "omit"
    });
    if (!resp.ok) throw new Error(`http ${resp.status}`);
    return resp.json();
  }

  // Direct-stream episode lists, fetched on click (stream URLs for
  // B站 expire, so never cache them in search results).
  async function fetchAudioEpisodes(item) {
    const kind = item.audio?.kind;
    const id = String(item.audio?.id || "");
    if (kind === "netease") {
      const episodes = [];
      for (let offset = 0; offset < 300; offset += 100) {
        const payload = await fetchJson(
          `https://music.163.com/api/dj/program/byradio?radioId=${id}&limit=100&offset=${offset}&asc=true`);
        const programs = Array.isArray(payload?.programs) ? payload.programs : [];
        for (const program of programs) {
          const song = program?.mainSong;
          if (!song || Number(song.fee || 0) !== 0) continue;
          const songId = Number(song.id);
          if (!Number.isInteger(songId) || songId <= 0) continue;
          episodes.push({
            name: String(program.name || song.name || `第${episodes.length + 1}集`).slice(0, 64),
            url: `https://music.163.com/song/media/outer/url?id=${songId}.mp3`
          });
        }
        if (programs.length < 100) break;
      }
      return episodes;
    }
    if (kind === "bilibili") {
      const payload = await fetchJson(
        `https://api.bilibili.com/x/player/pagelist?bvid=${id}`);
      const pages = (Array.isArray(payload?.data) ? payload.data : []).slice(0, 60);
      const episodes = new Array(pages.length);
      let next = 0;
      async function worker() {
        while (next < pages.length) {
          const index = next++;
          const page = pages[index];
          try {
            const play = await fetchJson(
              `https://api.bilibili.com/x/player/playurl?bvid=${id}&cid=${page.cid}&fnval=16`);
            const audios = play?.data?.dash?.audio;
            if (Array.isArray(audios) && audios.length) {
              const best = audios.slice().sort((a, b) => Number(b.id) - Number(a.id))[0];
              const url = String(best.baseUrl || best.base_url || "");
              if (/^https:\/\//.test(url)) {
                episodes[index] = {
                  name: String(page.part || `P${index + 1}`).slice(0, 64), url
                };
              }
            }
          } catch (_) {}
        }
      }
      await Promise.all([worker(), worker(), worker(), worker(), worker(), worker()]);
      return episodes.filter(Boolean);
    }
    if (kind === "ximalaya") {
      // Free albums expose a podcast RSS with enclosure direct links;
      // paid albums were already filtered out at search time.
      const resp = await fetch(`https://www.ximalaya.com/album/${id}.xml`, {
        signal: AbortSignal.timeout(20000), cache: "no-store", credentials: "omit"
      });
      if (!resp.ok) throw new Error(`http ${resp.status}`);
      const text = await resp.text();
      const doc = new DOMParser().parseFromString(text, "text/xml");
      const episodes = [];
      doc.querySelectorAll("item").forEach(node => {
        const url = node.querySelector("enclosure")?.getAttribute("url") || "";
        const name = node.querySelector("title")?.textContent?.trim() || "";
        if (/^https:\/\//.test(url)) {
          episodes.push({ name: (name || `第${episodes.length + 1}集`).slice(0, 64), url });
        }
      });
      // RSS is newest-first; play oldest-first like a drama series.
      return episodes.reverse().slice(0, 300);
    }
    return [];
  }

  async function fetchAudioSource(site, query, signal) {
    const requestUrl = site.kind === "missevan"
      ? `https://www.missevan.com/dramaapi/search?s=${encodeParam(query)}&p=1&page_size=50`
      : site.kind === "netease"
        ? `https://music.163.com/api/search/get?s=${encodeParam(query)}&type=1009`
        : site.kind === "bilibili"
          ? `https://api.bilibili.com/x/web-interface/search/all/v2?keyword=${encodeParam(query)}`
          : `https://www.ximalaya.com/revision/search?kw=${encodeParam(query)}&core=album&page=1&rows=50&spellchecker=true&condition=relation&device=web`;
    if (!allowsUrl(requestUrl, site)) {
      return { status: "PARSE_ERROR", items: [], message: "接口网址不在允许的来源域名。" };
    }
    let response = null;
    try {
      response = await fetch(requestUrl, { signal, cache: "no-store", credentials: "omit" });
      throwIfAborted(signal);
      if (response.status === 429) {
        await cancelResponseBody(response);
        return { status: "NETWORK_ERROR", items: [], message: "来源暂时限制查询，请稍后重试。" };
      }
      if (!response.ok) {
        await cancelResponseBody(response);
        return { status: "NETWORK_ERROR", items: [], message: `来源返回 HTTP ${response.status}。` };
      }
      const body = await readResponseText(response, MAX_HTML_BYTES);
      if (body.tooLarge) {
        return { status: "PARSE_ERROR", items: [], message: "接口数据超过安全解析上限。" };
      }
      let payload;
      try { payload = JSON.parse(body.text); } catch (_) {
        return { status: "PARSE_ERROR", items: [], message: "接口未返回 JSON 数据（可能被验证页拦截）。" };
      }
      throwIfAborted(signal);
      return site.kind === "missevan" ? parseMissevan(payload, site)
        : site.kind === "netease" ? parseNetease(payload, site)
        : site.kind === "bilibili" ? parseBilibili(payload, site)
        : parseXimalaya(payload, site);
    } catch (error) {
      await cancelResponseBody(response);
      throw error;
    }
  }

  async function fetchAndParse(site, query, signal) {
    if (site.kind === "vod" || site.kind === "huaren" || site.kind === "huashijie") {
      return fetchMovieSource(site, query, signal);
    }
    if (["missevan", "ximalaya", "netease", "bilibili"].includes(site.kind)) {
      return fetchAudioSource(site, query, signal);
    }
    const normalizedQuery = normalizeCode(query) || query.trim();
    const openUrl = site.makeUrl(normalizedQuery);
    const requestUrl = site.apiUrl ? site.apiUrl(normalizedQuery) : openUrl;
    if (!allowsUrl(requestUrl, site)) {
      return { status: "PARSE_ERROR", items: [], message: "搜索网址不在允许的来源域名。" };
    }
    let response = null;
    try {
      if (site.id === "hanime_tv") {
        // Origin/Referer rewritten to hanime.tv in background.js;
        // JSON first (what the site sends), text/plain retry avoids
        // CORS preflight if the JSON attempt dies at network level.
        const hanimeBody = JSON.stringify({
          search_text: normalizedQuery, tags: [], tags_mode: "AND",
          brands: [], blacklist: [], order_by: "created_at_unix",
          ordering: "desc", page: 0
        });
        try {
          response = await fetch(requestUrl, {
            method: "POST", signal, cache: "no-store", credentials: "omit",
            headers: { "Content-Type": "application/json" }, body: hanimeBody
          });
        } catch (firstError) {
          if (signal.aborted) throw firstError;
          response = await fetch(requestUrl, {
            method: "POST", signal, cache: "no-store", credentials: "omit",
            headers: { "Content-Type": "text/plain;charset=UTF-8" }, body: hanimeBody
          });
        }
      } else {
        response = await fetch(requestUrl, { signal, cache: "no-store", credentials: "include" });
        // LIBVIO geo/WAF 403s some domains (device 2026-12-20 even
        // with same-site Referer); walk its official mirror domains.
        if (response.status === 403 && Array.isArray(site.fallbackHosts)) {
          for (const fallbackHost of site.fallbackHosts) {
            await cancelResponseBody(response);
            const altUrl = new URL(requestUrl);
            altUrl.hostname = fallbackHost;
            response = await fetch(altUrl.href, { signal, cache: "no-store", credentials: "include" });
            if (response.status !== 403) break;
          }
        }
      }
      throwIfAborted(signal);
      const finalUrl = response.url || requestUrl;
      let effectiveSite = site;
      if (!allowsUrl(finalUrl, site)) {
        let finalHost = "";
        try {
          const parsedFinal = new URL(finalUrl);
          if (parsedFinal.protocol === "https:" && !parsedFinal.username && !parsedFinal.password) {
            finalHost = parsedFinal.hostname.toLowerCase();
          }
        } catch (_) {}
        if (!finalHost || site.apiUrl) {
          await cancelResponseBody(response);
          return { status: "NETWORK_ERROR", items: [], message: "来源跳转到其他域名，未显示结果。" };
        }
        // Whole-site mirror jump: adopt final domain as base/Referer
        // origin for result links; never pin the old domain.
        effectiveSite = { ...site, host: finalHost };
      }
      if (response.status === 403) {
        // Read the original body with a cap. Cloning the response left
        // the original stream unread, pinning the connection.
        const errorPage = await readResponseText(response, MAX_ERROR_BYTES)
          .then(result => result.text).catch(() => "");
        if (/Just a moment|__cf_chl_|__CF\$cv\$params|challenge-platform|cf-browser-verification/i.test(errorPage)) {
          return cloudflareChallengeResult(site, normalizedQuery, response.status);
        }
        return { status: "NETWORK_ERROR", items: [], message: "来源返回 HTTP 403。" };
      }
      if (response.status === 429) {
        await cancelResponseBody(response);
        return { status: "NETWORK_ERROR", items: [], message: "来源暂时限制查询，请稍后重试。" };
      }
      if (!response.ok) {
        await cancelResponseBody(response);
        return { status: "NETWORK_ERROR", items: [], message: `来源返回 HTTP ${response.status}。` };
      }
      const contentType = response.headers.get("content-type") || "";
      if (site.id === "pigav" || site.id === "iwara" || site.id === "hanime_tv" || site.id === "girigiri") {
        if (!contentType.toLowerCase().includes("json")) {
          await cancelResponseBody(response);
          return { status: "PARSE_ERROR", items: [], message: `${site.name} 搜索接口未返回 JSON 视频数据。` };
        }
        const body = await readResponseText(response, MAX_HTML_BYTES);
        if (body.tooLarge) {
          return { status: "PARSE_ERROR", items: [], message: `${site.name} 搜索数据超过安全解析上限。` };
        }
        let payload;
        try { payload = JSON.parse(body.text); } catch (_) {
          return { status: "PARSE_ERROR", items: [], message: `${site.name} 搜索接口返回了无效 JSON。` };
        }
        throwIfAborted(signal);
        if (site.id === "iwara") return parseIwara(payload, query, site);
        if (site.id === "hanime_tv") return parseHanimeTv(payload, query, site);
        if (site.id === "girigiri") return parseGirigiri(payload, query, site);
        return parsePigAv(payload, query, site);
      }
      if (contentType && !contentType.toLowerCase().includes("html")) {
        await cancelResponseBody(response);
        return { status: "PARSE_ERROR", items: [], message: "来源未返回 HTML 搜索页。" };
      }
      const contentLength = Number(response.headers.get("content-length"));
      if (Number.isFinite(contentLength) && contentLength > MAX_HTML_BYTES) {
        await cancelResponseBody(response);
        return { status: "PARSE_ERROR", items: [], message: "搜索页超过安全解析上限。" };
      }
      const body = await readResponseText(response, MAX_HTML_BYTES);
      if (body.tooLarge) {
        return { status: "PARSE_ERROR", items: [], message: "搜索页超过安全解析上限。" };
      }
      const html = body.text;
      if (!html.trim()) return { status: "PARSE_ERROR", items: [], message: "来源没有返回页面内容。" };
      if (/<title[^>]*>\s*(?:Just a moment|Attention Required|Checking your browser)/i.test(html) ||
          /id=["'](?:cf-chl-widget|cf-challenge-running|cf-browser-verification)["']/i.test(html)) {
        return cloudflareChallengeResult(site, normalizedQuery);
      }
      // DOMParser on up to 3 MB is main-thread work; yield first so input
      // and scrolling stay alive, and do not parse work already cancelled.
      await new Promise(resolve => setTimeout(resolve, 0));
      throwIfAborted(signal);
      return parsePage(html, finalUrl, query, effectiveSite);
    } catch (error) {
      await cancelResponseBody(response);
      throw error;
    }
  }

  function timeoutResult(site, queued) {
    const openUrl = site.id === "avjoy" ? site.makeUrl(normalizeCode(activeQuery) || activeQuery.trim()) : "";
    return {
      status: "TIMEOUT",
      items: [],
      message: queued
        ? "排队等待超过本轮搜索时限，已停止查询；可点重试单独查询这个来源。"
        : site.id === "avjoy"
          ? "连接超时，可打开 AvJoy 搜索页确认是否可访问，或重试。"
          : "连接超时，已释放本次查询；可点重试。",
      actionUrl: allowsUrl(openUrl, site) ? openUrl : "",
      actionLabel: "直接打开 AvJoy 搜索页"
    };
  }

  function scheduleBudgetTimer() {
    if (budgetTimer !== null) clearTimeout(budgetTimer);
    const requestGeneration = generation;
    const earliestQueued = queuedTasks.reduce(
      (earliest, task) => Math.min(earliest, task.deadline), searchDeadline);
    const delay = Math.max(0, Math.min(searchDeadline, earliestQueued) - Date.now());
    budgetTimer = setTimeout(() => {
      budgetTimer = null;
      if (requestGeneration !== generation) return;
      // Hard cap: queued sources become visible timeouts instead of
      // waiting forever; active sources have their own deadline timers
      // clamped to the same instant and abort then.
      const now = Date.now();
      const expired = [];
      for (let index = queuedTasks.length - 1; index >= 0; index--) {
        if (queuedTasks[index].deadline <= now) expired.unshift(queuedTasks.splice(index, 1)[0]);
      }
      expired.forEach(task => renderResult(task.site, timeoutResult(task.site, true), task));
      if (queuedTasks.length > 0) scheduleBudgetTimer();
      updateSummary();
    }, delay);
  }

  function cancelSearchWork() {
    if (budgetTimer !== null) {
      clearTimeout(budgetTimer);
      budgetTimer = null;
    }
    queuedTasks.length = 0;
    controllers.forEach(controller => controller.abort());
    controllers.clear();
    activeTasks.forEach(task => { task.cancelled = true; });
    activeTasks.clear();
    cancelPendingImages();
  }

  function enqueueSource(site, requestGeneration, retry = false) {
    if (requestGeneration !== generation || !activeQuery) return;
    if (retry) evictCachedResult(site, activeQuery);
    const alreadyQueued = queuedTasks.some(task => task.site.id === site.id);
    const alreadyActive = Array.from(activeTasks).some(task => task.site.id === site.id);
    if (alreadyQueued || alreadyActive) return;
    results.delete(site.id);
    const card = cards.get(site.id);
    if (card) {
      cancelImagesIn(card.list);
      card.list.replaceChildren();
      card.state.textContent = `排队等待查询（同时最多 ${MAX_CONCURRENT_SOURCES} 个来源）…`;
      card.state.className = "source-result-state running";
      card.retry.disabled = true;
    }
    const task = {
      site,
      generation: requestGeneration,
      controller: null,
      cancelled: false,
      rendered: false,
      deadline: retry ? Date.now() + SOURCE_TIMEOUT_MS : searchDeadline
    };
    if (retry) {
      searchDeadline = Math.max(searchDeadline, task.deadline);
      scheduleBudgetTimer();
      queuedTasks.unshift(task);
    } else {
      queuedTasks.push(task);
    }
    persistSearchState();
    updateSummary();
    pumpQueue();
  }

  function pumpQueue() {
    while (activeTasks.size < MAX_CONCURRENT_SOURCES && queuedTasks.length > 0) {
      const task = queuedTasks.shift();
      if (task.generation !== generation || task.cancelled) continue;
      if (Date.now() >= task.deadline) {
        renderResult(task.site, timeoutResult(task.site, true), task);
        continue;
      }
      activeTasks.add(task);
      void runSource(task);
    }
    updateSummary();
  }

  async function runSource(task) {
    const site = task.site;
    const controller = new AbortController();
    task.controller = controller;
    controllers.set(site.id, controller);
    const card = cards.get(site.id);
    if (card) {
      card.state.textContent = "正在使用 Gecko 网络查询…";
      card.state.className = "source-result-state running";
      card.retry.disabled = true;
    }
    updateSummary();
    const timeoutMs = Math.max(1, Math.min(SOURCE_TIMEOUT_MS, task.deadline - Date.now()));
    let timedOut = false;
    let timeoutTimer = null;
    const work = fetchAndParse(site, activeQuery, controller.signal);
    // If the deadline race wins, the underlying fetch is aborted; keep a
    // handler attached so its late rejection is never unhandled.
    work.catch(() => {});
    const deadline = new Promise((_, reject) => {
      timeoutTimer = setTimeout(() => {
        timedOut = true;
        controller.abort();
        const error = new Error("Search source timed out");
        error.name = "SearchTimeout";
        reject(error);
      }, timeoutMs);
    });
    try {
      const result = await Promise.race([work, deadline]);
      renderResult(site, result, task);
    } catch (error) {
      if (task.generation !== generation || task.cancelled) return;
      if (timedOut || error?.name === "SearchTimeout" || error?.name === "AbortError") {
        renderResult(site, timeoutResult(site, false), task);
      } else {
        const openUrl = site.id === "avjoy" ? site.makeUrl(normalizeCode(activeQuery) || activeQuery.trim()) : "";
        renderResult(site, {
          status: "NETWORK_ERROR",
          items: [],
          message: `Gecko 网络访问失败（${error?.name || "Error"}: ${String(error?.message || error).slice(0, 120)}），已释放本次查询；请检查网络或点重试。`,
          actionUrl: allowsUrl(openUrl, site) ? openUrl : "",
          actionLabel: "直接打开 AvJoy 搜索页"
        }, task);
      }
    } finally {
      if (timeoutTimer !== null) clearTimeout(timeoutTimer);
      if (controllers.get(site.id) === controller) controllers.delete(site.id);
      if (task.generation === generation) {
        activeTasks.delete(task);
        pumpQueue();
      }
    }
  }

  function searchAll(query) {
    const selected = Array.from(sourceControls.querySelectorAll("input[type=checkbox]:checked"))
      .map(checkbox => activeSites().find(site => site.id === checkbox.dataset.sourceId))
      .filter(Boolean);
    if (selected.length === 0) {
      report("请至少选择一个搜索来源。", true);
      return;
    }
    generation++;
    cancelSearchWork();
    results.clear();
    cards.clear();
    activeQuery = query;
    selectedSites = selected;
    searchDeadline = Date.now() + SEARCH_BUDGET_MS;
    const thisGeneration = generation;
    sourceResults.replaceChildren();
    searchHeading.textContent = `${modeHeading()}：${query}`;
    resultsPanel.hidden = false;
    selected.forEach(site => {
      const card = makeCard(site);
      cards.set(site.id, card);
      sourceResults.append(card.card);
    });
    persistSearchState();
    scheduleBudgetTimer();
    const toFetch = [];
    let cacheHits = 0;
    selected.forEach(site => {
      const hit = cachedResult(site, query);
      if (hit) {
        cacheHits++;
        renderResult(site, hit, { generation: thisGeneration, rendered: false });
      } else {
        toFetch.push(site);
      }
    });
    if (toFetch.length === 0) {
      report(`全部 ${selected.length} 个来源命中 30 分钟内缓存，未重新请求；点各来源重试可刷新。`);
    } else {
      report(`正在从 ${toFetch.length} 个来源搜索${cacheHits ? `（另 ${cacheHits} 个命中缓存）` : ""}（同时 ${MAX_CONCURRENT_SOURCES} 个，${SEARCH_BUDGET_MS / 1000} 秒内结束）…`);
      toFetch.forEach(site => enqueueSource(site, thisGeneration));
    }
    resultsPanel.scrollIntoView({ behavior: "smooth", block: "start" });
  }

  function closeResults() {
    generation++;
    cancelSearchWork();
    resultsPanel.hidden = true;
    // Manual close is the user's "clear": do not resurrect it on return.
    clearPersistedSearchState();
    report("");
  }

  function selectedCheckboxes() {
    return sourceControls.querySelectorAll("input[type=checkbox]");
  }

  // AV, movie and anime are separate pages (index/movie/anime.html) with
  // their own search box, sources and results; tabs just navigate.
  input.addEventListener("keydown", event => {
    if (event.key !== "Enter") return;
    const query = currentQuery();
    if (query !== null) searchAll(query);
  });

  createSourceControls();
  renderHomeSites();
  whenIdle(() => { void refreshHomeCatalog(); });
  document.getElementById("search-select-all").addEventListener("click", () => {
    selectedCheckboxes().forEach(checkbox => { checkbox.checked = true; });
  });
  document.getElementById("search-select-none").addEventListener("click", () => {
    selectedCheckboxes().forEach(checkbox => { checkbox.checked = false; });
  });
  document.getElementById("search-close-results").addEventListener("click", closeResults);

  // 剧集推荐 (movie page): latest 国产剧 from a collection API
  // (t=13), click fills the box and runs unified search. Tries a
  // few vod sources in turn; failure just hides the section.
  async function loadRecommendations() {
    const grid = document.getElementById("recommend-grid");
    if (!grid || mode !== "movie") return;
    const apis = movieSites.filter(site => site.kind === "vod").slice(0, 4);
    for (const site of apis) {
      try {
        const sep = site.api.includes("?") ? "&" : "?";
        const resp = await fetch(`${site.api}${sep}ac=videolist&t=13&pg=1`,
          { signal: AbortSignal.timeout(8000) });
        if (!resp.ok) continue;
        const data = await resp.json();
        const list = (data.list || []).filter(item => item.vod_name).slice(0, 9);
        if (!list.length) continue;
        grid.textContent = "";
        list.forEach(item => {
          const card = document.createElement("button");
          card.type = "button";
          card.className = "recommend-card";
          if (item.vod_pic) {
            const img = document.createElement("img");
            img.src = item.vod_pic;
            img.alt = "";
            img.loading = "lazy";
            img.referrerPolicy = "no-referrer";
            card.appendChild(img);
          }
          const name = document.createElement("span");
          name.className = "recommend-name";
          name.textContent = item.vod_name;
          card.appendChild(name);
          if (item.vod_remarks) {
            const remarks = document.createElement("span");
            remarks.className = "recommend-remarks";
            remarks.textContent = item.vod_remarks;
            card.appendChild(remarks);
          }
          card.addEventListener("click", () => {
            input.value = item.vod_name;
            searchAll(item.vod_name);
          });
          grid.appendChild(card);
        });
        return;
      } catch (_) { /* try next source */ }
    }
    const section = document.getElementById("movie-recommend");
    if (section) section.hidden = true;
  }
  whenIdle(() => { void loadRecommendations(); });

  // 广播剧推荐 (audio page): free 网易云播客 dramas, click fetches
  // episodes and plays in-page. Failure hides the section.
  async function loadAudioRecommendations() {
    const grid = document.getElementById("audio-recommend-grid");
    if (!grid || mode !== "audio") return;
    try {
      const resp = await fetch(
        "https://music.163.com/api/search/get?s=" +
          encodeParam("广播剧") + "&type=1009",
        { signal: AbortSignal.timeout(8000), credentials: "omit" });
      if (!resp.ok) throw new Error("http");
      const site = audioSites[0];
      const parsed = parseNetease(await resp.json(), site);
      const list = parsed.items.slice(0, 12);
      if (!list.length) throw new Error("empty");
      grid.textContent = "";
      list.forEach(item => {
        const card = document.createElement("button");
        card.type = "button";
        card.className = "recommend-card";
        if (item.imageUrl) {
          const img = document.createElement("img");
          img.src = item.imageUrl;
          img.alt = "";
          img.loading = "lazy";
          img.referrerPolicy = "no-referrer";
          card.appendChild(img);
        }
        const name = document.createElement("span");
        name.className = "recommend-name";
        name.textContent = item.title;
        card.appendChild(name);
        const remarks = document.createElement("span");
        remarks.className = "recommend-remarks";
        remarks.textContent = "免费 · 网易云播客 · 点开播放";
        card.appendChild(remarks);
        card.addEventListener("click", async () => {
          if (card.dataset.loading) return;
          card.dataset.loading = "1";
          remarks.textContent = "正在拉集列表…";
          try {
            const episodes = await fetchAudioEpisodes(item);
            if (!episodes.length) throw new Error("empty");
            openPlayPage(site, { ...item, episodes });
          } catch (_) {
            delete card.dataset.loading;
            remarks.textContent = "拉取失败，点标题去搜索试试";
          }
        });
        grid.appendChild(card);
      });
    } catch (_) {
      const section = document.getElementById("audio-recommend");
      if (section) section.hidden = true;
    }
  }
  whenIdle(() => { void loadAudioRecommendations(); });

  document.getElementById("unified-search").addEventListener("click", () => {
    const query = currentQuery();
    if (query !== null) searchAll(query);
  });

  document.querySelectorAll("[data-action]").forEach(button => {
    button.addEventListener("click", () => callClint(button.dataset.action));
  });

  // Keep the saved scroll position fresh (throttled), and save
  // synchronously on the tap that navigates away and on pagehide,
  // since the throttled timer may not fire before unload.
  window.addEventListener("scroll", () => {
    // persistSearchState serializes every result to localStorage;
    // doing it mid-scroll every 250ms janks scrolling. Save once
    // scrolling settles (pagehide/visibility still save at once).
    if (scrollSaveTimer !== null) clearTimeout(scrollSaveTimer);
    scrollSaveTimer = setTimeout(() => {
      scrollSaveTimer = null;
      persistSearchState();
    }, 2000);
  }, { passive: true });
  sourceResults.addEventListener("click", event => {
    if (event.target.closest("a")) persistSearchState();
  }, true);
  window.addEventListener("pagehide", persistSearchState);
  document.addEventListener("visibilitychange", () => {
    if (document.visibilityState === "hidden") persistSearchState();
  });

  // Restore in idle time: re-rendering a full saved result set on
  // cold start used to block the main thread (search box would not
  // take input until a manual refresh on a warm process).
  whenIdle(restoreSearchState, 2000);
})();
