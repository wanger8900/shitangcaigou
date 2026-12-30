/* ============================================================
 * 3 号 · 导出账目
 * 范围仅按日期；内容三选一（简洁版 / 详情版 / 佐证）；
 * 右侧“最近导出”为真实导出任务列表，支持下载 / 打包中轮询 / 失败重试。
 * ============================================================ */
(function () {
  "use strict";

  var C = window.Canteen;
  var API = "/api/v1/admin/workbench/exports";
  var POLL_INTERVAL = 3000; // 打包中每 3 秒刷新一次列表

  var KIND_LABELS = { simple: "简洁版", detail: "详情版", evidence: "佐证" };

  var KIND_CARDS = [
    {
      kind: "simple",
      title: "简洁版",
      desc: "Excel · 物品、单价、重量、总价、实付统计表，附每日总价合计，用作报销材料。"
    },
    {
      kind: "detail",
      title: "详情版",
      desc: "Excel · 含简洁版全部内容，另加商家店铺名称、各项佐证上传情况、管理复核状态与备注。"
    },
    {
      kind: "evidence",
      title: "佐证",
      desc: "ZIP · 按日期和采购单打包票据、付款、物品、秤面照片。"
    }
  ];

  // 归一状态：后端返回 status_normalized（running/succeeded/failed），旧 status 原样保留兼容。
  var STATUS_META = {
    running: { tone: "amber", text: "打包中" },
    succeeded: { tone: "green", text: "已完成" },
    failed: { tone: "red", text: "失败" }
  };

  function normStatus(item) {
    var raw = item.status_normalized || item.status || "";
    if (raw === "done" || raw === "succeeded") return "succeeded";
    if (raw === "packing" || raw === "pending" || raw === "queued" || raw === "running") return "running";
    return "failed";
  }

  var state = {
    start_date: "",
    end_date: "",
    kind: "simple"
  };

  var listState = {
    loading: true,
    error: "",
    items: []
  };

  var pollTimer = null;

  // ---------- 日期工具（本机日期，跨年按本机日历计算） ----------
  function pad2(n) { return n < 10 ? "0" + n : String(n); }

  function dateKey(d) {
    return d.getFullYear() + "-" + pad2(d.getMonth() + 1) + "-" + pad2(d.getDate());
  }

  function parseKey(k) {
    if (!k) return null;
    var d = new Date(k + "T00:00:00+08:00");
    return isNaN(d.getTime()) ? null : d;
  }

  function todayKey() { return dateKey(new Date()); }

  function currentMonthRange() {
    var now = new Date();
    return {
      start: dateKey(new Date(now.getFullYear(), now.getMonth(), 1)),
      end: todayKey()
    };
  }

  function lastMonthRange() {
    var now = new Date();
    var start = new Date(now.getFullYear(), now.getMonth() - 1, 1);
    var end = new Date(now.getFullYear(), now.getMonth(), 0); // 上月最后一天
    return { start: dateKey(start), end: dateKey(end) };
  }

  // 本周：周一 00:00 至今天（本机日历，周日为一周末尾）
  function thisWeekRange() {
    var now = new Date();
    var day = now.getDay(); // 0=周日
    var diff = day === 0 ? -6 : 1 - day;
    var start = new Date(now.getFullYear(), now.getMonth(), now.getDate() + diff);
    return { start: dateKey(start), end: todayKey() };
  }

  // ---------- 专属样式（#page-export 作用域） ----------
  function injectStyle() {
    if (document.getElementById("page-export-style")) return;
    var style = document.createElement("style");
    style.id = "page-export-style";
    style.textContent = [
      "#page-export .workspace{grid-template-columns:minmax(0,1fr) 460px;}",
      "#page-export .date-filter{flex:1 1 280px;min-width:0;}",
      "#page-export .date-filter input[type=date]{border:0;background:transparent;color:var(--ink);font-size:14px;min-height:32px;padding:0;max-width:130px;}",
      "#page-export .date-filter .date-sep{color:var(--sub);}",
      "#page-export .quick-btn{font:inherit;cursor:pointer;}",
      "#page-export .exp-list{display:flex;flex-direction:column;gap:7px;}",
      "#page-export .exp-actions{display:flex;gap:8px;flex:none;align-items:center;}",
      "#page-export .exp-fail{color:var(--red);font-size:12px;margin-top:4px;line-height:1.5;}",
      "#page-export .exp-empty{padding:38px 18px;text-align:center;color:var(--sub);font-size:14px;}",
      "#page-export .exp-error{padding:26px 18px;display:flex;flex-direction:column;gap:10px;align-items:center;color:var(--sub);font-size:14px;}",
      "@media (max-width:1100px){#page-export .workspace{grid-template-columns:1fr;}}"
    ].join("\n");
    document.head.appendChild(style);
  }

  // ---------- 选择文案 ----------
  function rangeText() {
    var sd = parseKey(state.start_date);
    var ed = parseKey(state.end_date);
    if (!sd || !ed) return "—";
    var sCN = C.fmt.dateCN(state.start_date);
    var eCN = C.fmt.dateCN(state.end_date);
    if (sd.getFullYear() === ed.getFullYear() && sd.getMonth() === ed.getMonth()) {
      return sCN + "—" + pad2(ed.getDate()) + "日";
    }
    return sCN + "—" + eCN;
  }

  var previewSeq = 0, previewTimer;
  function updateSelection() {
    var target = document.getElementById("exp-preview");
    var seq = ++previewSeq;
    clearTimeout(previewTimer);
    if (target) {
      var warning = validateRange();
      target.textContent = warning || "正在核对导出范围…";
      if (!warning) previewTimer = setTimeout(async function () {
        try {
          var data = await C.http.get("/api/v1/admin/workbench/ledger",
            { start_date: state.start_date, end_date: state.end_date });
          if (seq !== previewSeq) return;
          var orders = 0, cents = 0;
          (data.months || []).forEach(function (m) {
            orders += Number(m.order_count);
            cents += Math.round(Number(m.total_amount) * 100);
          });
          target.textContent = "所选日期内共 " + orders + " 单　合计 ¥" + C.fmt.money(cents / 100);
        } catch (_) {
          if (seq === previewSeq) target.textContent = "暂时无法核对合计，请检查日期或稍后重试";
        }
      }, 240);
    }
    var el = document.getElementById("exp-current");
    if (el) el.textContent = "当前选择：" + rangeText() + " · " + (KIND_LABELS[state.kind] || "");
  }

  function syncControls() {
    var startEl = document.getElementById("exp-start");
    var endEl = document.getElementById("exp-end");
    if (startEl) startEl.value = state.start_date;
    if (endEl) endEl.value = state.end_date;
    Array.prototype.forEach.call(
      document.querySelectorAll("#page-export .export-card"),
      function (card) {
        card.classList.toggle("on", card.getAttribute("data-kind") === state.kind);
        var check = card.querySelector(".check");
        if (check) check.textContent = card.classList.contains("on") ? "✓" : "";
      }
    );
    updateSelection();
  }

  // ---------- 文件大小格式化 ----------
  function trim1(v) { return v.toFixed(1).replace(/\.0$/, ""); }

  function formatSize(bytes) {
    if (bytes === null || bytes === undefined || bytes === "") return "—";
    var n = Number(bytes);
    if (isNaN(n)) return "—";
    if (n < 1024) return n + " B";
    if (n < 1024 * 1024) return trim1(n / 1024) + "KB";
    return trim1(n / (1024 * 1024)) + "MB";
  }

  function metaParts(item) {
    var parts = [];
    if (item.range_text) parts.push(C.ui.esc(item.range_text));
    if (item.created_at) {
      var when = C.fmt.datetimeCN(item.created_at);
      if (when && when !== "—") parts.push(when);
    }
    var size = formatSize(item.size_bytes);
    if (size !== "—") parts.push(size);
    return parts.join(" · ") || "—";
  }

  function downloadUrl(item) {
    if (item.download_url) return item.download_url;
    if (item.id) return API + "/" + encodeURIComponent(item.id) + "/download";
    return "";
  }

  // ---------- 列表渲染 ----------
  function itemHTML(item) {
    var status = normStatus(item);
    var st = STATUS_META[status];
    var badge = st
      ? '<span class="badge ' + st.tone + '">' + st.text + "</span>"
      : '<span class="badge gray">未知</span>';

    var actions = "";
    if (status === "succeeded") {
      actions = '<button type="button" class="link" data-act="download">下载</button>';
    } else if (status === "running") {
      actions = '<button type="button" class="link gray" disabled>请稍候</button>';
    } else if (status === "failed") {
      actions = '<button type="button" class="link" data-act="retry">重试</button>';
    }

    var reason = "";
    if (status === "failed") {
      var msg = item.error_message || item.error || item.reason || item.message || "导出失败";
      reason = '<div class="exp-fail">' + C.ui.esc(msg) + "</div>";
    }

    return '<div class="order" data-id="' + C.ui.esc(String(item.id == null ? "" : item.id)) + '">' +
      '<div class="row1"><div class="merchant">' + C.ui.esc(item.filename || "未命名导出文件") + "</div>" + badge + "</div>" +
      '<div class="row2"><div class="items">' + metaParts(item) + '</div><div class="exp-actions">' + actions + "</div></div>" +
      reason +
      "</div>";
  }

  function renderList() {
    var listEl = document.getElementById("exp-list");
    var countEl = document.getElementById("exp-count");
    if (!listEl) return;

    if (listState.loading && !listState.items.length) {
      listEl.innerHTML = '<div class="exp-empty">加载中…</div>';
      if (countEl) countEl.textContent = "";
      return;
    }
    if (listState.error && !listState.items.length) {
      listEl.innerHTML =
        '<div class="exp-error"><span>' + C.ui.esc(listState.error) + "</span>" +
        '<button type="button" class="btn small" data-act="reload">重试</button></div>';
      if (countEl) countEl.textContent = "";
      return;
    }
    if (!listState.items.length) {
      listEl.innerHTML = '<div class="exp-empty">暂无导出记录</div>';
      if (countEl) countEl.textContent = "";
      return;
    }
    listEl.innerHTML = '<div class="exp-list">' + listState.items.map(itemHTML).join("") + "</div>";
    if (countEl) countEl.textContent = "共 " + listState.items.length + " 条";
  }

  // ---------- 轮询 ----------
  function stopPolling() {
    if (pollTimer) { clearTimeout(pollTimer); pollTimer = null; }
  }

  function schedulePolling() {
    stopPolling();
    var hasPacking = listState.items.some(function (it) { return normStatus(it) === "running"; });
    if (hasPacking) {
      pollTimer = setTimeout(function () {
        pollTimer = null;
        loadList();
      }, POLL_INTERVAL);
    }
  }

  var listSeq = 0;
  async function loadList() {
    stopPolling();
    var seq = ++listSeq;
    listState.loading = true;
    listState.error = "";
    renderList();
    try {
      var data = await C.http.get(API);
      if (seq !== listSeq) return;
      var items = Array.isArray(data) ? data : (data && (data.items || data.jobs)) || [];
      listState.items = items;
      listState.error = "";
    } catch (err) {
      if (seq !== listSeq) return;
      listState.error = (err && err.message) || "加载失败，请稍后重试";
    }
    listState.loading = false;
    renderList();
    schedulePolling();
  }

  // ---------- 动作 ----------
  async function downloadItem(item) {
    var url = downloadUrl(item);
    if (!url) { C.ui.toast("下载地址缺失", "err"); return; }
    try {
      await C.http.download(url, item.filename || "导出文件");
    } catch (err) {
      C.ui.toast((err && err.message) || "下载失败", "err");
    }
  }

  async function retryItem(item) {
    var body = {
      start_date: item.start_date || state.start_date,
      end_date: item.end_date || state.end_date,
      kind: item.kind || state.kind
    };
    if (!body.start_date || !body.end_date) {
      C.ui.toast("缺少原日期参数，无法重试", "err");
      return;
    }
    try {
      await C.http.post(API, body);
      await loadList();
    } catch (err) {
      C.ui.toast((err && err.message) || "重试失败", "err");
    }
  }

  function setBusy(busy) {
    var btn = document.getElementById("exp-start-btn");
    if (!btn) return;
    btn.disabled = busy;
    btn.textContent = busy ? "正在生成…" : "开始导出";
  }

  function validateRange() {
    if (!state.start_date || !state.end_date) return "请选择导出日期区间";
    var sd = parseKey(state.start_date);
    var ed = parseKey(state.end_date);
    if (!sd || !ed) return "日期格式不合法";
    if (sd > ed) return "开始日期不能晚于结束日期";
    if (ed > parseKey(todayKey())) return "结束日期不能晚于今天";
    return "";
  }

  async function submitExport(body) {
    setBusy(true);
    try {
      var task = await C.http.post(API, body);
      await loadList();
      task = (task && task.job) || task || {};
      var taskStatus = normStatus(task);
      if (taskStatus === "succeeded") {
        var url = downloadUrl(task);
        if (url) {
          try { await C.http.download(url, task.filename || "导出文件"); }
          catch (err) { C.ui.toast("文件已生成，下载失败。请从最近导出重试。", "err"); return; }
        }
        if (!url) { C.ui.toast("文件已生成，未收到下载地址，请刷新导出列表", "err"); return; }
        C.ui.toast("导出完成", "ok");
      } else if (taskStatus === "running") {
        C.ui.toast("正在后台打包，完成后可在右侧下载", "info");
      } else if (taskStatus === "failed") {
        C.ui.toast(task.error_message || task.error || task.reason || "导出失败", "err");
      }
    } catch (err) {
      C.ui.toast((err && err.message) || "导出失败，请稍后重试", "err");
      await loadList();
    } finally {
      setBusy(false);
    }
  }

  function onStartExport() {
    var msg = validateRange();
    if (msg) { C.ui.toast(msg, "err"); return; }
    submitExport({
      start_date: state.start_date,
      end_date: state.end_date,
      kind: state.kind
    });
  }

  function resetDefaults() {
    var r = currentMonthRange();
    state.start_date = r.start;
    state.end_date = r.end;
    state.kind = "simple";
    syncControls();
  }

  function applyRange(range) {
    state.start_date = range.start;
    state.end_date = range.end;
    syncControls();
  }

  function selectKind(kind) {
    if (!KIND_LABELS[kind]) return;
    state.kind = kind;
    syncControls();
  }

  // ---------- 装配 ----------
  function cardHTML(c) {
    var on = state.kind === c.kind;
    return '<div class="export-card' + (on ? " on" : "") + '" data-kind="' + c.kind +
      '" role="button" tabindex="0">' +
      '<div class="check">' + (on ? "✓" : "") + "</div>" +
      "<b>" + c.title + "</b>" +
      "<p>" + C.ui.esc(c.desc) + "</p>" +
      "</div>";
  }

  function mount(host) {
    injectStyle();

    var r = currentMonthRange();
    state.start_date = r.start;
    state.end_date = r.end;
    state.kind = "simple";

    host.innerHTML =
      '<div class="workspace">' +
        '<div class="panel">' +
          '<div class="panel-pad">' +
            '<div class="section-title"><b>导出范围</b><span>仅按日期</span></div>' +
            '<div class="filter-wrap">' +
              '<label class="filter date-filter">' +
                '<span class="muted">日期</span>' +
                '<input type="date" id="exp-start" aria-label="开始日期">' +
                '<span class="date-sep">—</span>' +
                '<input type="date" id="exp-end" aria-label="结束日期">' +
              "</label>" +
              '<button type="button" class="filter quick-btn" id="exp-week">本周</button>' +
              '<button type="button" class="filter quick-btn" id="exp-month">本月</button>' +
              '<button type="button" class="filter quick-btn" id="exp-last-month">上月</button>' +
            "</div>" +
            '<div class="section-title"><b>导出内容</b><span>文件生成后可在右侧下载</span></div>' +
            '<div class="export-grid">' + KIND_CARDS.map(cardHTML).join("") + "</div>" +
            '<div class="notice">简洁版用于报销；详情版供管理留档核对；佐证为照片包，体积较大时后台打包完成后再下载，期间可离开本页。</div>' +
          "</div>" +
          '<div class="detail-foot">' +
            '<div><div id="exp-preview" role="status"></div><div class="foot-tip" id="exp-current"></div></div>' +
            '<div class="foot-actions">' +
              '<button type="button" class="btn" id="exp-cancel">取消</button>' +
              '<button type="button" class="btn primary" id="exp-start-btn">开始导出</button>' +
            "</div>" +
          "</div>" +
        "</div>" +
        '<div class="panel">' +
          '<div class="list-head"><b>最近导出</b><span id="exp-count"></span></div>' +
          '<div class="list" id="exp-list"></div>' +
        "</div>" +
      "</div>";

    var startEl = document.getElementById("exp-start");
    var endEl = document.getElementById("exp-end");
    if (startEl) startEl.addEventListener("change", function () {
      state.start_date = startEl.value;
      updateSelection();
    });
    if (endEl) endEl.addEventListener("change", function () {
      state.end_date = endEl.value;
      updateSelection();
    });

    document.getElementById("exp-week").addEventListener("click", function () {
      applyRange(thisWeekRange());
    });
    document.getElementById("exp-month").addEventListener("click", function () {
      applyRange(currentMonthRange());
    });
    document.getElementById("exp-last-month").addEventListener("click", function () {
      applyRange(lastMonthRange());
    });

    Array.prototype.forEach.call(
      host.querySelectorAll(".export-card"),
      function (card) {
        var choose = function () { selectKind(card.getAttribute("data-kind")); };
        card.addEventListener("click", choose);
        card.addEventListener("keydown", function (ev) {
          if (ev.key === "Enter" || ev.key === " ") {
            ev.preventDefault();
            choose();
          }
        });
      }
    );

    document.getElementById("exp-cancel").addEventListener("click", resetDefaults);
    document.getElementById("exp-start-btn").addEventListener("click", onStartExport);

    var listEl = document.getElementById("exp-list");
    listEl.addEventListener("click", function (ev) {
      var btn = ev.target.closest("[data-act]");
      if (!btn) return;
      if (btn.getAttribute("data-act") === "reload") { loadList(); return; }
      var row = ev.target.closest(".order");
      var id = row ? row.getAttribute("data-id") : "";
      var item = listState.items.find(function (it) {
        return String(it.id == null ? "" : it.id) === id;
      });
      if (!item) return;
      if (btn.getAttribute("data-act") === "download") downloadItem(item);
      else if (btn.getAttribute("data-act") === "retry") retryItem(item);
    });

    syncControls();
    loadList();
  }

  C.page("export", {
    title: "导出账目",
    mount: mount,
    onShow: function () { updateSelection(); loadList(); }
  });
})();
