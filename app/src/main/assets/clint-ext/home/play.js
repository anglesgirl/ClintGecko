(() => {
  "use strict";

  // Independent play page (2026-12-18, modelled on 2BTV's play page):
  // player pinned at top, title/meta, source switch, episode grid.
  // movie.html writes the payload before navigating here; going back
  // restores search results from persisted state with zero requests.
  const PLAY_KEY = "clint-movie-play-v1";
  const player = document.getElementById("play-player");
  const titleEl = document.getElementById("play-title");
  const metaEl = document.getElementById("play-meta");
  const statusEl = document.getElementById("play-status");
  const openLink = document.getElementById("play-open");
  const sourcesSection = document.getElementById("play-sources-section");
  const sourcesEl = document.getElementById("play-sources");
  const episodesEl = document.getElementById("play-episodes");
  const episodeCountEl = document.getElementById("play-episode-count");

  function report(message, isError) {
    statusEl.textContent = message || "";
    statusEl.className = isError ? "status error" : "status";
  }

  let payload = null;
  try {
    payload = JSON.parse(localStorage.getItem(PLAY_KEY) || "null");
  } catch (_) {}
  const variants = Array.isArray(payload?.variants)
    ? payload.variants.filter(v => v && Array.isArray(v.episodes) && v.episodes.length > 0)
    : [];
  if (!payload || variants.length === 0) {
    titleEl.textContent = "没有可播放的内容";
    metaEl.textContent = "请返回电影搜索，点一条结果进来播放。";
    return;
  }

  if (payload.back === "audio.html") {
    const back = document.querySelector(".play-back");
    if (back) { back.href = "audio.html"; back.textContent = "← 返回广播剧"; }
    const badge = document.querySelector(".engine-badge");
    if (badge) badge.textContent = "广播剧播放";
  }
  titleEl.textContent = payload.title || "—";
  document.title = payload.title || "播放";
  let currentVariant = Math.min(Math.max(payload.current || 0, 0), variants.length - 1);
  let currentEpisode = 0;

  function playEpisode(index, autoplay) {
    const variant = variants[currentVariant];
    currentEpisode = Math.min(Math.max(index, 0), variant.episodes.length - 1);
    const episode = variant.episodes[currentEpisode];
    episodesEl.querySelectorAll(".episode-button").forEach((button, i) => {
      button.classList.toggle("active", i === currentEpisode);
    });
    openLink.href = episode.url;
    report(`正在播放：${variant.sourceName} · ${episode.name}`);
    player.src = episode.url;
    if (autoplay) {
      player.play().catch(() => {
        report("页内播放未启动，点播放器播放键，或用下方链接在新标签打开。", true);
      });
    }
  }

  function renderVariant(autoplay) {
    const variant = variants[currentVariant];
    metaEl.textContent =
      `${variant.sourceName}${variant.meta ? ` · ${variant.meta}` : ""} · 共 ${variant.episodes.length} 集`;
    episodeCountEl.textContent = `共 ${variant.episodes.length} 集`;
    sourcesEl.querySelectorAll(".source-switch-button").forEach((button, i) => {
      button.classList.toggle("active", i === currentVariant);
    });
    episodesEl.replaceChildren();
    variant.episodes.forEach((episode, index) => {
      const button = document.createElement("button");
      button.type = "button";
      button.className = "episode-button";
      button.textContent = episode.name;
      button.addEventListener("click", () => playEpisode(index, true));
      episodesEl.append(button);
    });
    playEpisode(Math.min(currentEpisode, variant.episodes.length - 1), autoplay);
  }

  if (variants.length > 1) {
    sourcesSection.hidden = false;
    variants.forEach((variant, index) => {
      const button = document.createElement("button");
      button.type = "button";
      button.className = "source-switch-button";
      button.textContent = `${variant.sourceName}（${variant.episodes.length}集）`;
      button.addEventListener("click", () => {
        if (index === currentVariant) return;
        currentVariant = index;
        renderVariant(true);
      });
      sourcesEl.append(button);
    });
  }

  player.addEventListener("error", () => {
    report("这一集加载失败，换一集或换个源试试。", true);
  }, true);
  player.addEventListener("ended", () => {
    const variant = variants[currentVariant];
    if (currentEpisode + 1 < variant.episodes.length) {
      playEpisode(currentEpisode + 1, true);
    }
  });

  renderVariant(true);
})();
