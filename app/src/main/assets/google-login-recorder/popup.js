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
    return browser.runtime.sendMessage(msg);
  }

  function showLog(text) {
    elLog.textContent = text;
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
      elStatus.textContent = "状态读取失败：" + e;
    });
  }

  btnStart.addEventListener("click", function () {
    send({ cmd: "start" }).then(function (r) {
      showLog("已开始记录（" + (r && r.startedAt) + "）。现在去完成谷歌登录。");
      elOut.value = "";
      refresh();
    });
  });

  btnStop.addEventListener("click", function () {
    send({ cmd: "stop" }).then(function (r) {
      showLog("已停止。共 " + (r && r.count) + " 条" +
        (r && r.truncated ? "（已截断，见上限提示）" : "") +
        "。点「导出记录」生成可发送的内容。");
      refresh();
    });
  });

  btnClear.addEventListener("click", function () {
    send({ cmd: "clear" }).then(function () {
      showLog("已清空记录。");
      elOut.value = "";
      refresh();
    });
  });

  btnExport.addEventListener("click", function () {
    send({ cmd: "export" }).then(function (r) {
      if (!r || !r.ok) {
        showLog("导出失败。");
        return;
      }
      elOut.value = r.json;
      elOut.focus();
      elOut.select();
      showLog("已生成导出内容（下方文本框）。长按全选复制发回，或用浏览器菜单另存为文件。" +
        "导出的 JSON 不含密码与 Cookie 值。");
    }).catch(function (e) {
      showLog("导出失败：" + e);
    });
  });

  refresh();
})();
