/* 2 号 · 账目：月 / 周 / 日三级账目树
 * 仅本页作用域样式注入 <style id="page-ledger-style">；不改动共享文件。
 * 数据一次返回，前端展开 / 收起不再请求；周口径以后端分组为准，前端不重算。
 */
(function () {
  "use strict";

  var C = window.Canteen;
  var API = "/api/v1/admin/workbench/ledger";

  // 佐证类别 → 绿色 pill 文案；只渲染 evidence 中实际已上传的类别，不渲染缺失 ✗。
  var EVIDENCE_LABELS = {
    receipt: "票据✓",
    payment: "付款✓",
    goods: "物品✓",
    scale: "秤面✓" // 复称秤面后端已并入 scale
  };

  var state = {
    q: "",
    months: [],
    open: {},
    loading: false,
    error: null,
    timer: null,
    host: null,
    actionsEl: null,
    rangeEl: null,
    treeEl: null,
    view: "tree",            // tree | stats
    stats: { loading: false, error: "", month: "", data: null }
  };

  var STATS_API = "/api/v1/admin/workbench/monthly-stats";

  // ---------- 工具 ----------

  function esc(v) { return C.ui.esc(v); }

  // fmt.money 不带 ¥；这里统一补前缀，非法值保留 —
  function money(v) {
    var s = C.fmt.money(v);
    return s === "—" ? "—" : "¥" + s;
  }

  function parseDay(iso) {
    if (!iso) return null;
    var m = String(iso).slice(0, 10).match(/^(\d{4})-(\d{2})-(\d{2})$/);
    if (!m) return null;
    return { year: +m[1], month: +m[2], day: +m[3] };
  }

  function fmtDateFull(iso) {
    var d = parseDay(iso);
    if (!d) return "—";
    return d.year + "年" + d.month + "月" + d.day + "日";
  }

  function fmtWeight(item) {
    var w = item.weight;
    if (w === null || w === undefined || w === "") return "—";
    var unit = item.weight_unit || "";
    return unit ? String(w) + " " + unit : String(w);
  }

  function fmtUnitPrice(item) {
    var p = C.fmt.unitPrice(item.unit_price);
    if (p === "—") return "—";
    var unit = item.price_unit || "";
    return "¥" + p + (unit ? "/" + unit : "");
  }

  function monthLabel(m) {
    if (m.label) return m.label;
    var d = parseDay(m.start);
    return d ? d.year + "年" + d.month + "月" : "—";
  }

  function dayTitle(d) {
    var wd = d.weekday || C.fmt.weekday(d.date);
    return C.fmt.dateCN(d.date) + " " + wd;
  }

  function evidencePills(evidence) {
    var list = Array.isArray(evidence) ? evidence : [];
    return list
      .filter(function (cat) { return Object.prototype.hasOwnProperty.call(EVIDENCE_LABELS, cat); })
      .map(function (cat) {
        return '<span class="pill ok">' + esc(EVIDENCE_LABELS[cat]) + "</span>";
      })
      .join("");
  }

  // ---------- 节点 meta ----------

  function metaMonth(m) {
    var n = Number(m.order_count) || 0;
    return esc(n + " 单 · ") + '<b class="amt">' + money(m.total_amount) + "</b>";
  }

  function metaWeek(w) {
    return money(w.total_amount);
  }

  function metaDay(d) {
    var n = Number(d.order_count) || 0;
    if (n > 0) return esc(n + " 单 · ") + money(d.total_amount);
    return money(d.total_amount);
  }

  // ---------- 默认展开 ----------

  function applyDefaultOpen() {
    state.open = {};
    if (!state.months.length) return;

    // 搜索命中：自动展开所有命中节点
    if (state.q.trim()) {
      state.months.forEach(function (m, i) {
        state.open["m" + i] = true;
        (m.weeks || []).forEach(function (w, j) {
          state.open["m" + i + "w" + j] = true;
          (w.days || []).forEach(function (d, k) {
            state.open["m" + i + "w" + j + "d" + k] = true;
          });
        });
      });
      return;
    }

    // 默认：最近一个月 → 其最近一周 → 其中最近一个有物品的日
    var m0 = state.months[0];
    state.open["m0"] = true;
    var w0 = (m0.weeks || [])[0];
    if (!w0) return;
    state.open["m0w0"] = true;
    var dayIdx = -1;
    (w0.days || []).forEach(function (d, k) {
      if (dayIdx < 0 && (d.items || []).length) dayIdx = k;
    });
    if (dayIdx >= 0) state.open["m0w0d" + dayIdx] = true;
  }

  // ---------- 渲染 ----------

  function nodeHTML(kind, key, title, metaHTML, open) {
    return '<div class="tnode ' + kind + (open ? " open" : "") + '" role="button" tabindex="0" aria-expanded="' + open + '" data-node="' + esc(key) + '">' +
      '<span class="caret">' + (open ? "▾" : "▸") + "</span>" +
      '<span class="tnode-title">' + esc(title) + "</span>" +
      '<span class="meta">' + metaHTML + "</span></div>";
  }

  function itemsBlock(d) {
    var rows = (d.items || []).map(function (it) {
      return '<div class="item-row clickable" role="button" tabindex="0" data-order="' + esc(it.order_no || "") + '">' +
        "<span>" + esc(it.name || "—") + "</span>" +
        '<span class="num">' + fmtUnitPrice(it) + "</span>" +
        '<span class="num">' + fmtWeight(it) + "</span>" +
        '<span class="num">' + money(it.amount) + "</span>" +
        '<div class="ev">' + evidencePills(it.evidence) + "</div>" +
        "</div>";
    }).join("");

    return '<div class="items-block"><div class="table-wrap">' +
      '<div class="item-row head">' +
      "<span>物品</span>" +
      '<span class="num">单价</span>' +
      '<span class="num">数量</span>' +
      '<span class="num">总价</span>' +
      '<span class="ev-head" style="text-align:right">佐证材料</span>' +
      "</div>" +
      rows +
      "</div></div>";
  }

  function skeletonHTML() {
    var bars = [];
    for (var i = 0; i < 8; i++) {
      bars.push('<div class="skeleton" style="height:36px;margin:6px 12px"></div>');
    }
    return bars.join("");
  }

  function errorHTML(msg) {
    return '<div class="empty"><span class="empty-title">账目加载失败</span>' +
      "<span>" + esc(msg) + "</span>" +
      '<button type="button" class="btn" id="ledger-retry">重试</button></div>';
  }

  function emptyHTML() {
    return '<div class="empty"><span class="empty-title">该范围暂无账目</span></div>';
  }

  function renderTree() {
    var tree = state.treeEl;
    if (!tree) return;

    if (state.loading) { tree.innerHTML = skeletonHTML(); return; }
    if (state.error) {
      tree.innerHTML = errorHTML(state.error);
      var retry = tree.querySelector("#ledger-retry");
      if (retry) retry.addEventListener("click", load);
      return;
    }
    if (!state.months.length) { tree.innerHTML = emptyHTML(); return; }

    var html = [], detail = [];
    state.months.forEach(function (m, mi) {
      var mKey = "m" + mi;
      html.push(nodeHTML("month", mKey, monthLabel(m), metaMonth(m), !!state.open[mKey]));
      if (!state.open[mKey]) return;
      (m.weeks || []).forEach(function (w, wi) {
        var wKey = mKey + "w" + wi;
        html.push(nodeHTML("week", wKey, w.label || "—", metaWeek(w), !!state.open[wKey]));
        if (!state.open[wKey]) return;
        (w.days || []).forEach(function (d, di) {
          var dKey = wKey + "d" + di;
          var dOpen = !!state.open[dKey];
          html.push(nodeHTML("day", dKey, dayTitle(d), metaDay(d), dOpen));
          if (dOpen) detail.push('<section class="day-detail"><h3>' + esc(d.date) + '　' + metaDay(d) + '</h3>' + itemsBlock(d) + '</section>');
        });
      });
    });
    tree.innerHTML = '<div class="period-tree">' + html.join("") + '</div><div class="day-list">' +
      (detail.join("") || '<div class="empty">选择日期查看明细</div>') + '</div>';
  }

  function updateHeader() {
    var el = state.rangeEl;
    if (!el) return;
    var months = state.months;
    if (!months.length) { el.textContent = "—"; return; }
    var total = months.reduce(function (s, m) { return s + (Number(m.order_count) || 0); }, 0);
    // 后端月份按时间倒序返回，区间取所有月最小 start 与最大 end。
    var starts = months.map(function (m) { return m.start || ""; }).sort();
    var ends = months.map(function (m) { return m.end || ""; }).sort();
    var range = fmtDateFull(starts[0]) + " — " + fmtDateFull(ends[ends.length - 1]);
    el.textContent = range + " · 共 " + total + " 单";
  }

  // ---------- 数据 ----------

  var ledgerSeq = 0;
  function load() {
    var seq = ++ledgerSeq;
    state.loading = true;
    state.error = null;
    renderTree();

    var q = state.q.trim();
    var query = q ? { q: q } : {};
    C.http.get(API, query)
      .then(function (data) {
        if (seq !== ledgerSeq) return;
        state.months = (data && data.months) || [];
        applyDefaultOpen();
        state.loading = false;
        updateHeader();
        renderTree();
        if (state.view === "stats") {
          if (!state.months.some(function (m) { return monthKey(m) === state.stats.month; })) {
            state.stats.month = state.months.length ? monthKey(state.months[0]) : "";
          }
          if (state.stats.month) loadStats(state.stats.month);
          else {
            statsSeq++;
            state.stats.data = null;
            state.stats.loading = false;
            state.stats.error = "";
            renderStats();
          }
        }
      })
      .catch(function (err) {
        if (seq !== ledgerSeq) return;
        state.loading = false;
        state.error = (err && err.message) || "请求失败";
        renderTree();
      });
  }

  // ---------- 顶栏搜索 ----------

  function renderActions() {
    var actions = state.actionsEl;
    if (!actions) return;
    actions.innerHTML =
      '<div class="filter ledger-search">' +
      '<input type="search" id="ledger-search" placeholder="搜索物品 / 商家" ' +
      'value="' + esc(state.q) + '" aria-label="搜索物品 / 商家" />' +
      "</div>" +
      '<button type="button" class="btn small" id="ledger-stats-btn">月度统计</button>';

    var input = document.getElementById("ledger-search");
    if (input) input.addEventListener("input", function () {
      var v = input.value;
      if (state.timer) clearTimeout(state.timer);
      state.timer = setTimeout(function () {
        state.q = v;
        load();
      }, 300);
    });
    var statsBtn = document.getElementById("ledger-stats-btn");
    if (statsBtn) statsBtn.addEventListener("click", function () { openStats(); });
  }

  // ---------- 月度统计视图（契约 v1 §4） ----------

  function monthKey(m) {
    var d = parseDay(m.start);
    return d ? d.year + "-" + String(d.month).padStart(2, "0") : "";
  }

  function openStats() {
    state.view = "stats";
    var month = state.stats.month || (state.months[0] && monthKey(state.months[0])) || "";
    state.stats.month = month;
    renderView();
    if (month) loadStats(month);
  }

  function backToTree() {
    state.view = "tree";
    renderView();
  }

  var statsSeq = 0;
  function loadStats(month) {
    var seq = ++statsSeq;
    var st = state.stats;
    st.loading = true;
    st.error = "";
    st.data = null;
    renderStats();
    C.http.get(STATS_API, { month: month })
      .then(function (data) {
        if (seq !== statsSeq) return;
        st.loading = false;
        st.data = data;
        renderStats();
      })
      .catch(function (err) {
        if (seq !== statsSeq) return;
        st.loading = false;
        st.error = (err && err.message) || "请求失败";
        renderStats();
      });
  }

  function statsMonthLabel(m) {
    var d = parseDay(m.start);
    return d ? d.year + "年" + d.month + "月" : "—";
  }

  function statsGroupRows(groups) {
    return (groups || []).map(function (g) {
      var unverified = !g.spec_verified;
      var spec = unverified
        ? '<span class="badge amber">规格未核实</span>'
        : esc(g.spec || "—");
      var avg = unverified || g.weighted_avg_price == null ? "—" : money(g.weighted_avg_price) + (g.unit ? " / " + esc(g.unit) : "");
      return '<div class="item-row">' +
        "<span>" + esc(g.name || "—") + "</span>" +
        "<span>" + spec + "</span>" +
        '<span class="num">' + esc(g.order_count || 0) + "</span>" +
        '<span class="num">' + esc(C.fmt.qty(g.quantity, g.unit)) + "</span>" +
        '<span class="num">' + money(g.amount) + "</span>" +
        '<span class="num">' + avg + "</span>" +
      "</div>";
    }).join("");
  }

  function renderStats() {
    var box = document.getElementById("ledger-stats");
    if (!box) return;
    var st = state.stats;

    var monthList = state.months.map(function (m, i) {
      var key = monthKey(m);
      var on = key === st.month;
      return '<button type="button" class="stats-month' + (on ? " on" : "") + '" data-month="' + esc(key) + '">' +
        "<span>" + esc(statsMonthLabel(m)) + "</span>" +
        '<span class="meta">' + esc(Number(m.order_count) || 0) + " 单 · 实付 " + money(m.total_amount) + "</span>" +
      "</button>";
    }).join("");

    var body = "";
    if (st.loading) {
      body = '<div class="empty"><span class="empty-title">统计加载中…</span></div>';
    } else if (st.error) {
      body = '<div class="empty"><span class="empty-title">统计加载失败</span><span>' + esc(st.error) + "</span></div>";
    } else if (st.data) {
      var groups = statsGroupRows(st.data.groups);
      var unverified = statsGroupRows(st.data.unverified_spec_groups);
      body =
        '<div class="stats-head"><b>' + esc(st.month || "") + "</b>" +
        '<span class="meta">物品金额合计 ' + money(st.data.item_amount_total) + "</span></div>" +
        '<div class="table-wrap"><div class="item-row head">' +
          "<span>物品</span><span>规格</span><span class=\"num\">单数</span><span class=\"num\">采购量</span>" +
          '<span class="num">物品金额</span><span class="num">加权均价</span>' +
        "</div>" + groups + unverified + "</div>" +
        '<div class="stats-note">同品名、规格和单位分组。均价按物品金额合计 ÷ 采购总量计算；整单实付不参与均价。规格未核实的物品单列。</div>';
    } else {
      body = '<div class="empty"><span class="empty-title">该月份暂无统计</span></div>';
    }

    box.innerHTML =
      '<div class="stats-workspace">' +
        '<div class="stats-side"><div class="list-head"><b>选择月份</b></div><div class="stats-month-list">' + (monthList || '<div class="empty">暂无月份</div>') + "</div></div>" +
        '<div class="stats-main"><div class="list-head"><button type="button" class="btn text small" id="ledger-stats-back">‹ 返回账目</button></div>' + body + "</div>" +
      "</div>";

    Array.prototype.forEach.call(box.querySelectorAll(".stats-month"), function (btn) {
      btn.addEventListener("click", function () {
        var m = btn.getAttribute("data-month");
        if (m) { st.month = m; loadStats(m); }
      });
    });
    var back = box.querySelector("#ledger-stats-back");
    if (back) back.addEventListener("click", backToTree);
  }

  function renderView() {
    var treePanel = document.getElementById("ledger-panel");
    var statsPanel = document.getElementById("ledger-stats");
    if (!treePanel || !statsPanel) return;
    treePanel.hidden = state.view === "stats";
    statsPanel.hidden = state.view !== "stats";
    if (state.view === "stats") renderStats();
    else renderTree();
  }

  // ---------- 作用域样式 ----------

  function injectStyle() {
    if (document.getElementById("page-ledger-style")) return;
    var style = document.createElement("style");
    style.id = "page-ledger-style";
    style.textContent = [
      "#page-ledger #ledger-panel{display:flex;flex-direction:column;min-height:0;flex:1}",
      "#page-ledger .tree{flex:1;overflow-y:auto}",
      "#top-actions .ledger-search input{border:0;outline:0;background:transparent;color:var(--ink);font-size:14px;min-width:200px;}",
      "#top-actions .ledger-search input::placeholder{color:var(--sub)}",
      "#page-ledger .items-block .item-row{grid-template-columns:1.1fr .9fr .8fr .9fr 2.4fr}",
      "#page-ledger .items-block .item-row.clickable{cursor:pointer}",
      "#page-ledger .items-block .item-row.clickable:hover{background:#FAFBFE}",
      "#page-ledger .tnode-title{min-width:0;overflow:hidden;text-overflow:ellipsis}",
      "#page-ledger .meta .amt{color:var(--ink);font-weight:800}",
      "#page-ledger .ledger-range{font-variant-numeric:tabular-nums;white-space:nowrap}",
      "#page-ledger .stats-workspace{display:grid;grid-template-columns:280px 1fr;gap:16px;min-height:0}",
      "#page-ledger .stats-side{display:flex;flex-direction:column;min-height:0;border:1px solid var(--line);border-radius:var(--radius-secondary)}",
      "#page-ledger .stats-month-list{overflow-y:auto;padding:10px;display:flex;flex-direction:column;gap:8px}",
      "#page-ledger .stats-month{display:flex;flex-direction:column;gap:2px;border:1px solid var(--line);background:#fff;border-radius:12px;padding:10px 12px;cursor:pointer;text-align:left;font:inherit}",
      "#page-ledger .stats-month.on{background:var(--blue-bg);border-color:#C9D7FF}",
      "#page-ledger .stats-month .meta{font-size:12px;color:var(--sub)}",
      "#page-ledger .stats-main{display:flex;flex-direction:column;min-height:0;gap:10px}",
      "#page-ledger .stats-head{display:flex;justify-content:space-between;align-items:center;font-size:15px;font-weight:800}",
      "#page-ledger .stats-head .meta{font-size:13px;color:var(--sub);font-weight:600}",
      "#page-ledger .stats-main .item-row{grid-template-columns:1.2fr 1fr .7fr .9fr 1fr 1fr}",
      "#page-ledger .stats-note{font-size:12px;color:var(--sub);margin-top:6px}",
      "@media (max-width:1100px){#page-ledger .stats-workspace{grid-template-columns:1fr}}"
    ].join("\n");
    document.head.appendChild(style);
  }

  // ---------- 事件绑定 ----------

  function bindTreeEvents() {
    var tree = state.treeEl;
    if (!tree) return;
    tree.addEventListener("keydown", function (ev) {
      if (ev.key !== "Enter" && ev.key !== " ") return;
      var target = ev.target.closest("[data-node],[data-order]");
      if (target) { ev.preventDefault(); target.click(); }
    });
    tree.addEventListener("click", function (ev) {
      var node = ev.target.closest("[data-node]");
      if (node) {
        var key = node.getAttribute("data-node");
        var scroll = tree.querySelector(".period-tree").scrollTop;
        state.open[key] = !state.open[key];
        renderTree();
        tree.querySelector(".period-tree").scrollTop = scroll;
        tree.querySelector('[data-node="' + key + '"]').focus({preventScroll:true});
        return;
      }
      var row = ev.target.closest("[data-order]");
      if (row) {
        var orderNo = row.getAttribute("data-order");
        if (orderNo) C.nav.go("review", { order_no: orderNo });
      }
    });
  }

  // ---------- 注册页面 ----------

  C.page("ledger", {
    title: "账目",
    mount: function (host, actionsEl) {
      state.host = host;
      state.actionsEl = actionsEl;
      host.innerHTML =
        '<section class="panel" id="ledger-panel">' +
        '<div class="list-head"><b>账目列表</b><span class="ledger-range" id="ledger-range"></span></div>' +
        '<div class="tree" id="ledger-tree"></div>' +
        '<div class="detail-foot"><div class="foot-tip">点击月 / 周 / 日展开或收起；点击物品行可核对原单。</div></div>' +
        "</section>" +
        '<section class="panel" id="ledger-stats" hidden></section>';
      state.rangeEl = host.querySelector("#ledger-range");
      state.treeEl = host.querySelector("#ledger-tree");
      injectStyle();
      bindTreeEvents();
      renderActions();
      load();
    },
    onShow: function () {
      renderActions();
      load();
    }
  });
})();
