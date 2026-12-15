# 首页与功能来源、许可说明

首页视觉与基础布局改编自 `anglesgirl/JavBrowser` 当前 `main` 分支的 `app/src/main/java/com/example/javbrowser/MainActivity.kt`（`loadLandingPage()` 中的内嵌页面）：

- https://github.com/anglesgirl/JavBrowser/blob/main/app/src/main/java/com/example/javbrowser/MainActivity.kt

按用户最新授权，本测试分支还移植了 JavBrowser 当前的综合搜索、销量榜及近三日新片功能，具体来源包括：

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

已检查的 JavBrowser 源码树没有独立的 `LICENSE`、`NOTICE` 或文件头版权声明；本项目也不在此臆造版权人。按任务约定，本测试分支的衍生内容依 GPL-3.0-only 处理，适用完整许可文本见仓库根目录 `LICENSE`。首页已中文化并针对 Clint 调整；未复制 JavBrowser 主应用外壳、logo 或广告素材。

综合搜索覆盖 JavBrowser 当前的 12 个常规来源及 ROU 影片/影集两个来源。ROU 来源按 JavBrowser 定义的域名家族进行校验，使用当前源码的默认入口 `rouvb1.xyz`；Clint 尚无 JavBrowser 的动态域名偏好与探测逻辑，若默认入口失效，结果页提供“原站”入口交由 Clint 打开。其余移植范围仅包括用户授权的综合搜索、公开销量榜与近三日新片。JavBrowser 的收藏、剪贴板、播放历史、广告及其他媒体功能不在范围内。主页通过受限的 Clint 原生消息桥接调用非导出 Activity；选中的外部链接由 Clint 当前标签页打开。Clint 原有播放器、嗅探、下载、Cookie、书签和标签页功能继续由 Clint 管理。

部分榜单来源发布的是趋势、历史排名或门店榜单，并非全部都提供精确销量；页面保留对应来源说明。Kaitorimax 来源目前为 HTTP，Clint 的明文流量策略不会因本功能而放宽。

更新于 2026-12-15。此版本仅供授权测试分支验证，不代表正式发布。
