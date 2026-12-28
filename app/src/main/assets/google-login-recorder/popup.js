/* 谷歌登录记录器 popup：启停 / 状态 / 导出（简体中文）。 */
(function () {
  "use strict";
  var elStatus = document.getElementById("status");
  var elLog = document.getElementById("log");
  var elOut = document.getElementById("out");
  var elCap = document.getElementById("capHint");
  var btnStart = document.getElementById("btnStart");
  var btnStop = document.getElementById("btnStop");
  var btnClear = document.getElementById("btnClear");
  var btnExport = document.getElementById("btnExport");
  var btnDownload = document.getElementById("btnDownload");
  var btnCopy = document.getElementById("btnCopy");
  var btnShare = document.getElementById("btnShare");

  function send(msg) {
    try {
      return Promise.resolve(browser.runtime.sendMessage(msg));
    } catch (e) {
      return Promise.reject(e);
    }
  }

  function showLog(text) {
    elLog.textContent = text;
  }

  function errText(e) {
    return String(e && e.message || e || "未知错误");
  }

  function pad2(n) {
    return (n < 10 ? "0" : "") + n;
  }

  function exportFilename() {
    var d = new Date();
    return "google-login-recorder-" +
      d.getFullYear() + pad2(d.getMonth() + 1) + pad2(d.getDate()) + "-" +
      pad2(d.getHours()) + pad2(d.getMinutes()) + pad2(d.getSeconds()) +
      ".json";
  }

  /* 取导出 JSON：文本框里已有就直接用，避免重复生成；
     没有则向后台要一次并填入文本框。 */
  function ensureExportJson() {
    var existing = (elOut.value || "").trim();
    if (existing) return Promise.resolve(existing);
    showLog("正在生成导出内容…");
    return send({ cmd: "export" }).then(function (r) {
      if (!r || !r.ok || !r.json) {
        throw new Error((r && r.error) || "未知错误");
      }
      elOut.value = r.json;
      return r.json;
    });
  }

  function downloadJson(json) {
    if (typeof browser === "undefined" || !browser.downloads ||
        typeof browser.downloads.download !== "function") {
      return Promise.reject(new Error("当前浏览器不支持 downloads API，请改用复制"));
    }
    var filename = exportFilename();
    var blob = new Blob([json], { type: "application/json" });
    var url = URL.createObjectURL(blob);
    var revokeLater = function () {
      setTimeout(function () {
        try { URL.revokeObjectURL(url); } catch (e) { /* 忽略 */ }
      }, 60000);
    };
    return Promise.resolve(
      browser.downloads.download({
        url: url,
        filename: filename,
        saveAs: false,
      })
    ).then(function () {
      revokeLater();
      return filename;
    }).catch(function (e) {
      try { URL.revokeObjectURL(url); } catch (ignored) { /* 忽略 */ }
      throw e;
    });
  }

  function copyText(text) {
    if (navigator.clipboard && navigator.clipboard.writeText) {
      return navigator.clipboard.writeText(text).catch(function () {
        return legacyCopy(text);
      });
    }
    return legacyCopy(text);
  }

  function legacyCopy(text) {
    elOut.value = text;
    elOut.focus();
    elOut.select();
    var ok = false;
    try {
      ok = document.execCommand("copy");
    } catch (e) {
      ok = false;
    }
    if (!ok) throw new Error("复制命令未被浏览器接受，请长按文本框全选手动复制");
  }

  /* 分享：优先分享文件，失败或不支持文件分享时退回纯文本；
     navigator.share 整体不可用时隐藏按钮，避免假按钮。 */
  if (!navigator.share) {
    if (btnShare) btnShare.style.display = "none";
  }

  function setRecordingUi(recording, startedAt) {
    btnStart.disabled = recording;
    btnStop.disabled = !recording;
    elStatus.textContent = recording
      ? "正在记录… 已记录 0 条（开始于 " + (startedAt || "-") + "）"
      : elStatus.textContent;
  }

  function refresh() {
    return send({ cmd: "status" }).then(function (st) {
      if (!st) return;
      elStatus.textContent = st.recording
        ? "正在记录… 已记录 " + st.count + " 条（开始于 " + (st.startedAt || "-") + "）"
        : "未记录。已有 " + st.count + " 条记录，可直接导出，或重新开始。";
      btnStart.disabled = st.recording;
      btnStop.disabled = !st.recording;
      elCap.textContent =
        "记录上限 " + st.maxRecords + " 条" +
        (st.truncated ? "（已达上限，后续请求不再记录，导出中已标注）" : "") +
        "，足够覆盖一次完整登录流程。";
    }).catch(function (e) {
      elStatus.textContent = "状态读取失败：" + errText(e);
    });
  }

  btnStart.addEventListener("click", function () {
    var startedAt = new Date().toISOString();
    setRecordingUi(true, startedAt);
    showLog("正在开始记录…");
    send({ cmd: "start" }).then(function (r) {
      if (r && r.ok === false) {
        setRecordingUi(false, null);
        showLog("开始记录失败：" + (r.error || "未知错误") + "。请截图此弹窗发回。");
        refresh();
        return;
      }
      showLog("已开始记录（" + (r && r.startedAt || startedAt) + "）。现在去完成谷歌登录。");
      elOut.value = "";
      setRecordingUi(true, r && r.startedAt || startedAt);
      refresh();
    }).catch(function (e) {
      setRecordingUi(false, null);
      showLog("开始记录失败：" + errText(e) + "。请截图此弹窗发回。");
      refresh();
    });
  });

  btnStop.addEventListener("click", function () {
    btnStart.disabled = false;
    btnStop.disabled = true;
    showLog("正在停止记录…");
    send({ cmd: "stop" }).then(function (r) {
      if (r && r.ok === false) {
        showLog("停止记录时出错：" + (r.error || "未知错误") +
          "。已录条数见状态行，可点导出记录。");
        refresh();
        return;
      }
      showLog("已停止。共 " + (r && r.count) + " 条" +
        (r && r.truncated ? "（已截断，见上限提示）" : "") +
        "。点「导出记录」生成可发送的内容。");
      refresh();
    }).catch(function (e) {
      showLog("停止记录失败：" + errText(e) + "。请截图此弹窗发回。");
      refresh();
    });
  });

  btnClear.addEventListener("click", function () {
    showLog("正在清空记录…");
    send({ cmd: "clear" }).then(function () {
      showLog("已清空记录。");
      elOut.value = "";
      refresh();
    }).catch(function (e) {
      showLog("清空记录失败：" + errText(e) + "。请截图此弹窗发回。");
      refresh();
    });
  });

  btnExport.addEventListener("click", function () {
    showLog("正在生成导出内容…");
    send({ cmd: "export" }).then(function (r) {
      if (!r || !r.ok) {
        showLog("导出失败：" + ((r && r.error) || "未知错误") + "。请截图此弹窗发回。");
        return;
      }
      elOut.value = r.json;
      elOut.focus();
      elOut.select();
      showLog("已生成导出内容（下方文本框）。可点「下载记录」保存文件，" +
        "或点「复制记录」粘贴发回。导出的 JSON 不含密码与 Cookie 值。");
    }).catch(function (e) {
      showLog("导出失败：" + errText(e) + "。请截图此弹窗发回。");
    });
  });

  if (btnDownload) {
    btnDownload.addEventListener("click", function () {
      showLog("正在准备下载…");
      ensureExportJson().then(function (json) {
        return downloadJson(json);
      }).then(function (filename) {
        showLog("下载已开始：" + filename +
          "。文件在浏览器下载目录里，可在文件管理器中找到并发回。" +
          "若未出现，请再点一次或改用复制。");
      }).catch(function (e) {
        showLog("下载失败：" + errText(e) +
          "。请改用「复制记录」粘贴发回，或截图此弹窗发回。");
      });
    });
  }

  if (btnCopy) {
    btnCopy.addEventListener("click", function () {
      showLog("正在复制记录…");
      ensureExportJson().then(function (json) {
        return copyText(json);
      }).then(function () {
        showLog("已复制，可粘贴发送。内容不含密码与 Cookie 值。");
      }).catch(function (e) {
        showLog("复制失败：" + errText(e) +
          "。文本框已全选，请长按手动复制发回。");
      });
    });
  }

  if (btnShare) {
    btnShare.addEventListener("click", function () {
      if (!navigator.share) {
        showLog("当前浏览器不支持分享，请改用下载或复制。");
        return;
      }
      showLog("正在准备分享…");
      ensureExportJson().then(function (json) {
        var filename = exportFilename();
        var file = null;
        try {
          file = new File([json], filename, { type: "application/json" });
        } catch (e) {
          file = null;
        }
        if (file && navigator.canShare &&
            navigator.canShare({ files: [file] })) {
          return navigator.share({ files: [file], title: "谷歌登录记录" });
        }
        return navigator.share({
          title: "谷歌登录记录",
          text: json,
        });
      }).then(function () {
        showLog("已调起分享。");
      }).catch(function (e) {
        if (e && e.name === "AbortError") {
          showLog("已取消分享。");
          return;
        }
        showLog("分享失败：" + errText(e) + "。请改用下载或复制发回。");
      });
    });
  }

  refresh();
})();
