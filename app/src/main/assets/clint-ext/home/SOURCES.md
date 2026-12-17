# 首页与功能来源、许可说明

首页视觉与基础布局改编自 `anglesgirl/JavBrowser` 当前 `main` 分支的 `app/src/main/java/com/example/javbrowser/MainActivity.kt`（`loadLandingPage()` 中的内嵌页面）：

- https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/MainActivity.kt

按用户最新授权，本测试分支移植了 JavBrowser 当前的综合搜索、销量榜及近三日新片功能。综合搜索的站点、查询 URL、解析选择器和编号过滤规则参考：

- 综合搜索仓库与站点注册表：
  - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/UnifiedSearchRepository.kt
  - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/SearchSiteRegistry.kt
  - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/SearchProvider.kt
  - ROU 影片/影集解析规则与受信域名集合：
    - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/RouSearchProvider.kt
    - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/RouVideoDomains.kt
- 销量榜数据和解析逻辑：
  - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/SalesRankingActivity.kt
- 近三日新片列表与 JavTrailers 页面解析：
  - https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/TodayNewActivity.kt

综合搜索由本地 Gecko 扩展主页直接使用 `fetch()` 请求所选来源，再在主页解析、过滤并渲染结果；请求不会经过 Android 原生搜索仓库或后台 `homeFetch` 桥接。结果卡片会解析来源页面的懒加载图片字段，懒加载显示 HTTPS 缩略图，并对图片请求隐藏 Referer。JAVDAY 使用同域 `/videos/` 详情链接作为备用匹配，并识别空的搜索结果容器；Jable 使用受 host 与路径校验保护的 `/videos/` 备用匹配。PigAV 当前是 PeerTube 单页前端，扩展直接请求同域公开 `/api/v1/search/videos` JSON 接口，在本地整理数据并以 PigAV 的 `/w/<UUID>` 路径构造详情链接。遇到 Cloudflare 验证页时会标明识别到的 HTTP 状态（如有）并提供打开来源搜索页的入口；AvJoy 连接错误也提供直接打开其搜索页的入口。浏览器普通搜索、书签、历史记录和下载仍使用 Clint 既有桥接，销量榜与近三日新片仍使用 Clint 现有首页功能路由。当前测试实现每个来源查询首个搜索页，包含来源勾选、编号精确匹配、来源状态和重试；JavBrowser 的深度自动翻页策略留待后续细化。综合搜索同时最多查询 3 个来源，单来源 12 秒、整轮 30 秒硬封顶，排队/超时状态可见；新搜索会取消旧搜索的排队、请求、响应流和未加载封面，避免多次搜索耗尽 Gecko 连接。

综合搜索覆盖 12 个常规来源及 ROU 影片/影集两个来源。ROU 来源按源码定义的域名家族校验；搜索请求使用官方 `rou.video` 入口，避免 `rouvb1.xyz` 当前跳转到另一 `.xyz` 域名造成连接策略拦截。结果链接仍只允许跳转到对应来源的受信域名。当前测试移植不包含 JavBrowser 的动态域名偏好、缓存和深度自动翻页。

已检查的 JavBrowser 源码树没有独立的 `LICENSE`、`NOTICE` 或文件头版权声明；本项目也不在此臆造版权人。按任务约定，本测试分支的衍生内容依 GPL-3.0-only 处理，适用完整许可文本见仓库根目录 `LICENSE`。首页已中文化并针对 Clint 调整；未复制 JavBrowser 主应用外壳、logo 或广告素材。

部分榜单来源发布的是趋势、历史排名或门店榜单，并非全部都提供精确销量；页面保留对应来源说明。Kaitorimax 来源目前为 HTTP，Clint 的明文流量策略不会因本功能而放宽。Clint 原有播放器、嗅探、下载、Cookie、书签、标签页等浏览器功能保持原有实现。

更新于 2026-12-15。此版本仅供授权测试分支验证，不代表正式发布。
