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
      showLog("已生成导出内容（下方文本框）。长按全选复制发回，或用浏览器菜单另存为文件。" +
        "导出的 JSON 不含密码与 Cookie 值。");
    }).catch(function (e) {
      showLog("导出失败：" + errText(e) + "。请截图此弹窗发回。");
    });
  });

  refresh();
})();
