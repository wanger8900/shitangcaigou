/* ============================================================
 * 1 号 · 核对单据（管理后台）
 * 仅通过 window.Canteen 暴露的能力与后端 / DOM 交互。
 * 范围：单据列表（筛选/搜索/只看异常）、单据详情、复核结论与备注照片。
 * 管理员只读采购原始记录，不可改单、不可传采购凭证。
 * ============================================================ */
(function () {
  "use strict";

  var C = window.Canteen;
  var API = "/api/v1/admin/workbench";

  // ---------- 页面状态（DOM 保留不销毁，刷新后仍在内存） ----------
  var S = {
    filters: { start_date: "", end_date: "", q: "", abnormal: 0, issue_type: "" },
    list: [],
    listLoading: false,
    listError: "",
    selected: null,
    detail: null,
    detailLoading: false,
    detailError: "",
    pendingPhotos: [],   // [{file, photoId, name}] 本次待上传的备注照片（仅本地预览）
    failedPhotos: [],    // [{file, photoId, name, reason, attempts}] 上传失败待重试
    submitting: false,
    listSeq: 0,
    detailSeq: 0,
    priceSeq: 0,
    recentPrices: null, // 最近价格面板：{ key, prices: [] }
  };

  var fileInput = null; // 隐藏的多图选择器

  // ---------- 基础工具 ----------
  function esc(s) { return C.ui.esc(s); }
  function money(v) { return "¥" + C.fmt.money(v); }
  function el(id) { return document.getElementById(id); }
  function pad2(n) { return String(n).padStart(2, "0"); }
  function dateStr(d) { return d.getFullYear() + "-" + pad2(d.getMonth() + 1) + "-" + pad2(d.getDate()); }

  // 财务支付口径关键字：命中后该支付方式字段不在核对单据详情展示（仅展示层裁剪，不动数据）
  var FINANCIAL_PAYMENT_RE = /垫付|报销|退款|借款|欠款|结余|余额/;

  function defaultRange() {
    var now = new Date();
    var first = new Date(now.getFullYear(), now.getMonth(), 1);
    return { start: dateStr(first), end: dateStr(now) };
  }

  function buildFilters() {
    return {
      start_date: S.filters.start_date || "",
      end_date: S.filters.end_date || "",
      q: S.filters.q || "",
      abnormal_only: S.filters.abnormal ? "true" : "false",
      issue_type: S.filters.issue_type || "",
    };
  }

  function reweighBadge(state) {
    if (state === "done") return { tone: "green", text: "已复称" };
    if (state === "partial") return { tone: "green", text: "部分复称" };
    return { tone: "gray", text: "未复称" };
  }

  // 异常分类页签（与后端 issue_type 对齐）
  var ISSUE_TABS = [
    { key: "", label: "全部" },
    { key: "reweigh_diff", label: "复称差异" },
    { key: "pending_reweigh", label: "待复称" },
    { key: "missing_evidence", label: "待补凭证" }
  ];

  function issueReasonText(it) {
    if (!it) return "";
    if (it.reasons && it.reasons.length) return it.reasons[0];
    var types = it.issue_types || [];
    if (types.indexOf("pending_reweigh") >= 0) return "待复称";
    if (types.indexOf("reweigh_diff") >= 0) return "复称差异";
    if (types.indexOf("missing_evidence") >= 0) return "待补凭证";
    return "";
  }

  // ---------- 备注照片：本地幂等键 ----------
  // photo_id 在文件首次加入时生成，重试期间保持稳定，避免“响应丢失但服务端已成功”后重复入库。
  function genPhotoId() {
    var rand = "";
    if (window.crypto && typeof crypto.randomUUID === "function") {
      rand = crypto.randomUUID().replace(/-/g, "");
    } else {
      rand = Math.random().toString(36).slice(2, 10) + Date.now().toString(36);
    }
    return "review-P" + rand.slice(0, 20);
  }

  // 上传失败原因归类：网络/超时/5xx 归为可重试的连接类错误；4xx 给对应简短中文，不堆英文堆栈。
  function classifyUploadError(err) {
    var status = err && err.status;
    var raw = err && err.message ? String(err.message) : "";
    var transient = "连接中断或服务器暂时不可用，可重试；已保存结论和已成功照片不会丢";
    if (status === 413) return "图片过大，请压缩后重试";
    if (status === 415) return "图片格式不支持，请更换照片";
    if (status === 404) return "复核记录不存在，请重新进入单据后再上传";
    if (status === 403) return "没有上传权限，请重新登录后重试";
    if (status === 401) return "登录已失效，请重新登录后重试";
    if (status === 409) return raw || "照片已存在，请勿重复上传";
    if (status === 422) return raw || "照片内容校验未通过，请更换照片";
    if (status === 502 || status === 503 || status === 504) return transient;
    if (!status) return transient; // fetch 网络中断 / 超时
    return raw || "上传失败，可重试";
  }

  async function uploadOne(noteId, item) {
    var fd = new FormData();
    fd.append("files", item.file, item.file.name || item.name);
    fd.append("photo_id", item.photoId);
    await C.http.upload(API + "/review-notes/" + encodeURIComponent(noteId) + "/photos", fd);
  }

  // 按稳定 photo_id 去重：同一照片连续重试或批量失败只保留一条，更新最近原因与尝试次数。
  function noteFailed(item, reason, noteId) {
    var idx = -1;
    for (var i = 0; i < S.failedPhotos.length; i++) {
      if (S.failedPhotos[i].photoId === item.photoId) { idx = i; break; }
    }
    if (idx >= 0) {
      S.failedPhotos[idx].reason = reason;
      S.failedPhotos[idx].attempts = (S.failedPhotos[idx].attempts || 1) + 1;
    } else {
      S.failedPhotos.push({
        file: item.file,
        photoId: item.photoId,
        name: item.name,
        reason: reason,
        noteId: noteId,
        attempts: 1,
      });
    }
  }

  // ---------- 注入页面专属样式（#page-review 作用域） ----------
  function injectStyle() {
    if (el("page-review-style")) return;
    var style = document.createElement("style");
    style.id = "page-review-style";
    style.textContent = [
      "#page-review .review-workspace{display:grid;grid-template-columns:430px 1fr;gap:16px;min-height:0}",
      "#page-review .review-list-panel{display:flex;flex-direction:column;min-height:0}",
      "#page-review .review-list{overflow-y:auto;min-height:0;padding:8px}",
      "#page-review .detail{display:grid;grid-template-rows:auto 1fr auto;min-height:0}",
      "#page-review .detail-body{overflow-y:auto;min-height:0}",
      "#top-actions .rv-date-range label{display:flex;align-items:center;gap:6px;white-space:nowrap}",
      "#top-actions .rv-date-range input,#top-actions .rv-search input{border:0;outline:none;background:transparent;font:inherit;color:var(--ink);min-width:0}",
      "#top-actions .rv-search{flex:1;min-width:180px;gap:6px;padding-right:6px}",
      "#top-actions .rv-search input{width:100%}",
      "#top-actions .rv-search-btn{display:inline-flex;align-items:center;gap:5px;border:0;background:transparent;color:var(--blue);font:inherit;font-weight:700;cursor:pointer;padding:4px 8px;border-radius:9px;white-space:nowrap}",
      "#top-actions .rv-search-btn:hover{background:var(--blue-bg)}",
      "#top-actions .rv-search-btn .rv-search-icon{width:17px;height:17px;flex:none}",
      "#top-actions .rv-abnormal.is-on{background:var(--blue-bg);border-color:#C9D7FF;color:var(--blue);font-weight:700}",
      "#page-review .rv-photo-group{margin-bottom:10px}",
      "#page-review .rv-photo-label{font-size:12px;color:var(--sub);margin:2px 0 6px}",
      "#page-review .rv-note-item{border:1px solid var(--line);border-radius:13px;padding:11px 12px;margin-bottom:10px}",
      "#page-review .rv-note-head{display:flex;justify-content:space-between;gap:10px;font-size:13px;color:var(--sub);margin-bottom:5px}",
      "#page-review .rv-note-head b{color:var(--ink)}",
      "#page-review .rv-note-text{font-size:14px;line-height:1.6;white-space:pre-wrap}",
      "#page-review .rv-note-editor .note{width:100%;resize:vertical}",
      "#page-review .rv-switch-hint{margin-left:8px}",
      "#page-review .rv-fail-row{margin-top:8px}",
      "#page-review .rv-fail-details{border:1px solid var(--line);border-radius:13px;background:#fff}",
      "#page-review .rv-fail-details summary{display:flex;align-items:center;gap:10px;padding:9px 12px;cursor:pointer;list-style:none}",
      "#page-review .rv-fail-details summary::-webkit-details-marker{display:none}",
      "#page-review .rv-fail-bar{display:flex;justify-content:flex-end;padding:6px 12px 0}",
      "#page-review .rv-fail-list{max-height:168px;overflow-y:auto;border-top:1px solid var(--line);padding:4px 12px}",
      "#page-review .rv-fail-item{display:flex;justify-content:space-between;gap:10px;align-items:center;padding:8px 0;border-bottom:1px solid var(--line)}",
      "#page-review .rv-fail-item:last-child{border-bottom:0}",
      "#page-review .rv-fail-info{display:flex;flex-direction:column;gap:2px;min-width:0}",
      "#page-review .rv-fail-name{font-size:13px;font-weight:700;color:var(--ink);white-space:nowrap;overflow:hidden;text-overflow:ellipsis}",
      "#page-review .rv-fail-reason{font-size:12px;color:var(--sub);line-height:1.5}",
      "#page-review .rv-fail-actions{display:flex;gap:4px;flex:none}",
      "#page-review .rv-chips{display:flex;flex-wrap:wrap;gap:8px;padding:0 8px 8px}",
      "#page-review .rv-chip{border:1px solid var(--line-strong);background:#fff;border-radius:11px;padding:5px 12px;font-size:13px;color:var(--sub);cursor:pointer;font-weight:600}",
      "#page-review .rv-chip.on{background:var(--blue-bg);border-color:#C9D7FF;color:var(--blue);font-weight:700}",
      "#page-review .rv-price-history{border:0;background:transparent;cursor:pointer;font-size:13px;padding:0 2px;color:var(--sub)}",
      "#page-review .rv-price-history:hover{color:var(--blue)}",
      "#page-review .rv-recent{margin:10px 0;border:1px solid #C9D7FF;border-radius:13px;background:var(--blue-bg);padding:11px 13px}",
      "#page-review .rv-recent-head{display:flex;justify-content:space-between;align-items:center;font-size:13px;font-weight:700;color:var(--blue);margin-bottom:8px}",
      "#page-review .rv-recent-collapse{border:0;background:transparent;color:var(--blue);cursor:pointer;font-size:12px;font-weight:600}",
      "#page-review .rv-price-row{display:grid;grid-template-columns:1fr 1fr 1fr;gap:10px;font-size:13px;padding:5px 0;color:var(--ink)}",
      "#page-review .rv-price-row .num{text-align:right;font-weight:700}",
      "#page-review .rv-recent-empty{font-size:13px;color:var(--sub)}",
      "@media (max-width:1100px){#page-review .review-workspace{grid-template-columns:1fr}}",
    ].join("\n");
    document.head.appendChild(style);
  }

  // ---------- 列表渲染 ----------
  function renderList() {
    var box = el("rv-list");
    var countEl = el("rv-count");
    if (!box) return;

    if (S.listLoading) {
      box.innerHTML = '<div class="empty"><span class="empty-title">单据加载中…</span></div>';
      if (countEl) countEl.textContent = "";
      return;
    }
    if (S.listError) {
      box.innerHTML =
        '<div class="empty"><span class="empty-title">单据加载失败</span>' +
        "<span>" + esc(S.listError) + "</span>" +
        '<button type="button" class="btn primary small" id="rv-retry">重试</button></div>';
      var retry = el("rv-retry");
      if (retry) retry.addEventListener("click", loadList);
      if (countEl) countEl.textContent = "";
      return;
    }
    if (!S.list.length) {
      box.innerHTML = '<div class="empty"><span class="empty-title">当前筛选条件下暂无单据</span></div>';
      if (countEl) countEl.textContent = "共 0 单";
      return;
    }

    // 按日期分组（后端已时间倒序）
    var groups = [];
    var curKey = null;
    var curGroup = null;
    S.list.forEach(function (it) {
      var k = C.fmt.dayKey(it.purchased_at);
      if (k !== curKey) {
        curKey = k;
        curGroup = {
          key: k,
          label: C.fmt.dateCN(it.purchased_at) + " " + C.fmt.weekday(it.purchased_at),
          items: [],
        };
        groups.push(curGroup);
      }
      curGroup.items.push(it);
    });

    var html = "";
    groups.forEach(function (g) {
      html += '<div class="date-label">' + esc(g.label) + "</div>";
      g.items.forEach(function (it) {
        var sel = it.order_no === S.selected ? " selected" : "";
        var badge = reweighBadge(it.reweigh_state);
        var reason = issueReasonText(it);
        var reasonHtml = reason
          ? '<span class="badge amber">' + esc(reason) + "</span>"
          : '<span class="badge ' + badge.tone + '">' + esc(badge.text) + "</span>";
        if (it.has_pending_correction) reasonHtml = '<span class="badge amber">更正待审</span>';
        html +=
          '<button type="button" class="order' + sel + '" data-no="' + esc(it.order_no) + '">' +
            '<div class="row1"><div class="merchant">' + esc(it.merchant || "—") + "</div>" +
            '<div class="amount">' + money(it.total_amount) + "</div></div>" +
            '<div class="row2"><div class="items">' + esc(it.summary || "") + "</div>" +
            reasonHtml + "</div>" +
          "</button>";
      });
    });
    box.innerHTML = html;

    Array.prototype.forEach.call(box.querySelectorAll(".order"), function (btn) {
      btn.addEventListener("click", function () {
        selectOrder(btn.getAttribute("data-no"));
      });
    });
    if (countEl) countEl.textContent = "共 " + S.list.length + " 单";
  }

  function loadList() {
    var seq = ++S.listSeq;
    if (S.filters.start_date && S.filters.end_date && S.filters.start_date > S.filters.end_date) {
      S.listLoading = false;
      S.listError = "开始日期不能晚于结束日期";
      renderList();
      return;
    }
    S.listLoading = true;
    S.listError = "";
    renderList();
    C.http.get(API + "/review-orders", buildFilters())
      .then(function (data) {
        if (seq !== S.listSeq) return;
        S.list = (data && data.items) || [];
        S.listLoading = false;
        renderList();
      })
      .catch(function (err) {
        if (seq !== S.listSeq) return;
        S.listLoading = false;
        S.listError = err && err.message ? err.message : "网络异常，请稍后重试";
        renderList();
      });
  }

  // ---------- 异常分类页签 ----------
  function renderChips() {
    var box = el("rv-chips");
    if (!box) return;
    box.innerHTML = ISSUE_TABS.map(function (t) {
      var on = S.filters.issue_type === t.key;
      return '<button type="button" class="rv-chip' + (on ? " on" : "") + '" data-key="' + esc(t.key) + '">' + esc(t.label) + "</button>";
    }).join("");
    Array.prototype.forEach.call(box.querySelectorAll(".rv-chip"), function (btn) {
      btn.addEventListener("click", function () {
        S.filters.issue_type = btn.getAttribute("data-key") || "";
        S.filters.abnormal = S.filters.issue_type ? 1 : 0;
        updateAbnormalButton();
        renderChips();
        loadList();
      });
    });
  }

  // ---------- 近期价格（契约 v1 §3） ----------
  function bindPriceHistory() {
    Array.prototype.forEach.call(
      document.querySelectorAll(".rv-price-history"),
      function (btn) {
        btn.addEventListener("click", function () {
          var idx = Number(btn.getAttribute("data-line") || 0);
          var ln = (S.detail && S.detail.lines && S.detail.lines[idx]) || null;
          if (!ln) return;
          loadRecentPrices(ln);
        });
      }
    );
  }

  function loadRecentPrices(ln) {
    var box = el("rv-recent-price");
    if (!box) return;
    var seq = ++S.priceSeq;
    box.hidden = false;
    box.textContent = "正在查询近期价格…";
    C.http.get(API + "/recent-prices", {
      name: ln.name || "",
      unit: ln.unit || "",
      exclude_order_no: S.selected || "",
      limit: 3
    }).then(function (res) {
      if (seq !== S.priceSeq || !box.isConnected) return;
      var prices = (res && res.prices) || [];
      if (!prices.length) {
        box.hidden = false;
        box.innerHTML = '<div class="rv-recent-empty">近期价格：暂无同品名、同单位的历史记录</div>';
        return;
      }
      var rows = prices.map(function (p) {
        return (
          '<div class="rv-price-row">' +
            "<span>" + esc(p.purchase_date || "") + "</span>" +
            "<span>" + esc(p.merchant || "") + "</span>" +
            '<span class="num">' + esc(C.fmt.money(p.unit_price)) + " / " + esc(p.unit || res.unit || ln.unit || "") + "</span>" +
          "</div>"
        );
      }).join("");
      box.hidden = false;
      box.innerHTML =
        '<div class="rv-recent-head"><span>近期价格 ' + esc(ln.name || "") +
          (ln.unit ? " · " + esc(ln.unit) : "") +
          (res.spec_verified === true ? "" : "　规格未核实，仅供参考") + "</span>" +
        '<button type="button" class="rv-recent-collapse" aria-label="收起">收起</button></div>' + rows;
      box.querySelector(".rv-recent-collapse").addEventListener("click", function () { box.hidden = true; });
    }).catch(function () {
      if (seq !== S.priceSeq || !box.isConnected) return;
      box.hidden = false;
      box.innerHTML = '<div class="rv-recent-empty">近期价格加载失败，请稍后重试</div>';
    });
  }

  // ---------- 详情渲染 ----------
  function renderDetailPlaceholder() {
    var box = el("rv-detail");
    if (!box) return;
    if (S.detailLoading) {
      box.innerHTML = '<div class="empty"><span class="empty-title">单据加载中…</span></div>';
      return;
    }
    if (S.detailError) {
      box.innerHTML =
        '<div class="empty"><span class="empty-title">详情加载失败</span>' +
        "<span>" + esc(S.detailError) + "</span>" +
        '<button type="button" class="btn primary small" id="rv-detail-retry">重试</button></div>';
      var retry = el("rv-detail-retry");
      if (retry) retry.addEventListener("click", function () { if (S.selected) loadDetail(S.selected); });
      return;
    }
    box.innerHTML = '<div class="empty"><span class="empty-title">请选择左侧单据</span></div>';
  }

  function groupPhotos(photos) {
    var order = ["receipt", "payment", "goods", "scale", "reweigh", "supplement"];
    var groups = {};
    (photos || []).forEach(function (p) {
      (groups[p.category] = groups[p.category] || []).push(p);
    });
    return order
      .filter(function (k) { return groups[k]; })
      .map(function (k) { return { key: k, label: groups[k][0].category_label || k, items: groups[k] }; });
  }

  function photoThumb(p, globalIndex) {
    var label = p.category_label || "照片";
    var ver = p.version && p.version > 1 ? " 第" + p.version + "版" : "";
    return (
      '<button type="button" class="photo" data-i="' + globalIndex + '" title="' + esc(label + ver) + '">' +
      '<img alt="' + esc(label + ver) + '" data-src="' + esc(p.url) + '"></button>'
    );
  }

  function renderPhotosSection(photos) {
    if (!photos || !photos.length) {
      return '<div class="note-meta">暂无凭证照片</div>';
    }
    var groups = groupPhotos(photos);
    var html = "";
    groups.forEach(function (g) {
      var thumbs = g.items.map(function (p) {
        return photoThumb(p, photos.indexOf(p));
      }).join("");
      html +=
        '<div class="rv-photo-group"><div class="rv-photo-label">' + esc(g.label) + "</div>" +
        '<div class="photos">' + thumbs + "</div></div>";
    });
    return html;
  }

  function renderNotesSection(notes) {
    if (!notes || !notes.length) return "";
    var html = '<div class="rv-notes">';
    notes.slice().reverse().forEach(function (n, index) {
      var ni = notes.length - 1 - index;
      var author = n.author_deleted ? "账号已删除" : (n.author_name || "管理员");
      var notePhotos = (n.photos || []).map(function (p, pi) {
        var label = p.category_label || "备注照片";
        return (
          '<button type="button" class="photo" data-note="' + ni + '" data-i="' + pi + '" title="' + esc(label) + '">' +
          '<img alt="' + esc(label) + '" data-src="' + esc(p.url) + '"></button>'
        );
      }).join("");
      html +=
        '<div class="rv-note-item">' +
          '<div class="rv-note-head"><b>' + esc(author) + " · " + (n.conclusion === "approved" ? "复核通过" : "退回补证") + "</b><span>" + esc(C.fmt.datetimeCN(n.created_at)) + "</span></div>" +
          '<div class="rv-note-text">' + esc(n.text || "") + "</div>" +
          (notePhotos ? '<div class="photos" style="margin-top:8px">' + notePhotos + "</div>" : "") +
        "</div>";
    });
    html += "</div>";
    return html;
  }

  function correctionPanel(data) {
    var req = data.pending_correction;
    if (data.voided) return "";
    if (!req) {
      var decision = {approved: "更正已生效", rejected: "更正已驳回，保留原值"}[data.correction_status];
      return decision ? '<p class="rv-decision">' + decision + '</p>' : "";
    }
    var changes = (req.diff || []).map(function (d) {
      var line = ((req.snapshot || {}).lines || []).find(function (l) { return l.line_no === d.line_no; });
      var label = "采购时间（北京时间）", unit = "";
      if (line) {
        label = "第 " + line.line_no + " 行 " + line.name + (d.field === "qty" ? " · 数量" : " · 单价");
        unit = d.field === "qty" ? line.unit : " 元/" + line.unit;
      }
      return '<div class="rv-change"><span>' + esc(label) + '</span><span>' +
        esc(d.before + unit) + ' → <b>' + esc(d.after + unit) + '</b></span></div>';
    }).join("");
    return '<section class="rv-correction"><b>更正待审</b><div>' +
      esc(req.actor) + ' · ' + esc(req.reason) + '</div>' + changes +
      '<label>处理理由<input id="rv-reason" required maxlength="1000"></label>' +
      '<label>核对依据<input id="rv-basis" required maxlength="1000"></label>' +
      '<div class="rv-actions"><button class="btn danger" id="rv-deny">驳回更正</button>' +
      '<button class="btn primary" id="rv-accept">同意更正</button></div>' +
      '<div id="rv-correction-error" role="alert"></div></section>';
  }

  async function decideCorrection(data, approve) {
    if (S.submitting || S.detailLoading || S.selected !== data.order_no) return;
    var error = el("rv-correction-error");
    var reason = el("rv-reason"), basis = el("rv-basis");
    if (!reason.value.trim() || !basis.value.trim()) {
      error.textContent = "请填写处理理由和核对依据";
      (!reason.value.trim() ? reason : basis).focus();
      return;
    }
    S.submitting = true;
    el("rv-accept").disabled = el("rv-deny").disabled = true;
    error.textContent = "处理中…";
    try {
      var result = await C.http.post("/api/v1/admin/orders/" + encodeURIComponent(data.order_no) + "/review-events", {
        action: approve ? "admin_correction" : "admin_correction_reject",
        event_id: genPhotoId(),
        request_event_id: data.pending_correction.event_id,
        reason: reason.value.trim(), basis: basis.value.trim()
      });
      var day = C.fmt.dayKey(result.effective_order.purchased_at);
      var outside = (S.filters.start_date && day < S.filters.start_date) ||
        (S.filters.end_date && day > S.filters.end_date);
      C.ui.toast(outside ? "采购日期已改为 " + day + "，已移出当前日期范围" :
        (approve ? "更正已生效" : "更正已驳回"), "ok");
      loadList();
      if (outside) {
        S.detail = S.selected = null;
        renderDetailPlaceholder();
      } else loadDetail(data.order_no);
    } catch (err) {
      error.textContent = err.message || "处理失败，请重试";
      el("rv-accept").disabled = el("rv-deny").disabled = false;
    } finally {
      S.submitting = false;
    }
  }

  function renderDetail(data) {
    var box = el("rv-detail");
    if (!box) return;

    var purchaser = data.purchaser_deleted ? "账号已删除" : (data.purchaser_name || "—");
    var badges = (data.badges || []).map(function (b) {
      return '<span class="badge ' + esc(b.tone || "gray") + '">' + esc(b.text || "") + "</span>";
    }).join("");

    // 支付方式：仅展示普通支付口径；垫付/报销/退款/借款等财务口径字段不在核对页呈现。
    var payLabel = (data.payment_method_label || "").trim();
    var payHtml = FINANCIAL_PAYMENT_RE.test(payLabel) ? "" : '<span>' + esc(payLabel || "—") + "</span>";

    var issuesHtml = "";
    if (data.issues && data.issues.length) {
      issuesHtml =
        '<div class="issue"><b>缺少项 / 存在问题</b>' +
        data.issues.map(function (it) { return "<span>" + esc(it) + "</span>"; }).join("") +
        "</div>";
    }

    var linesRows = (data.lines || []).map(function (ln, idx) {
      var priceBtn = '<button type="button" class="rv-price-history" data-line="' + idx +
        '" title="查看近期价格" aria-label="查看近期价格"><svg class="icon" width="17" height="17" aria-hidden="true"><use href="/admin-assets/icons.svg#pending"></use></svg></button>';
      return (
        '<div class="item-row">' +
          "<span>" + esc(ln.name || "—") + "</span>" +
          "<span>" + esc(ln.quantity || "—") + "</span>" +
          "<span>" + esc(ln.unit || "—") + "</span>" +
          '<span class="num">' + esc(C.fmt.money(ln.unit_price)) + " " + priceBtn + "</span>" +
          '<span class="num">' + esc(C.fmt.money(ln.amount)) + "</span>" +
          "<span>" + esc(ln.reweigh_text || "—") + "</span>" +
        "</div>"
      );
    }).join("");

    var linesHtml =
      '<div class="table-wrap"><div class="item-grid">' +
        '<div class="item-row head"><span>物品</span><span>数量</span><span>单位</span>' +
        '<span class="num">单价</span><span class="num">金额</span><span>复称</span></div>' +
        (linesRows || '<div class="item-row"><span>暂无明细</span></div>') +
      "</div></div>" +
      '<div class="rv-recent" id="rv-recent-price" hidden></div>';

    var prevNo = data.prev_order_no || "";
    var nextNo = data.next_order_no || "";

    box.innerHTML =
      '<div class="detail-head">' +
        "<div>" +
          '<div class="detail-title">' + esc((data.lines || []).map(function (line) { return line.name; }).filter(Boolean).join("、") || data.merchant || "采购单") + "</div>" +
          '<div class="detail-meta">' +
            "<span>" + esc(data.merchant || "—") + " · " + esc(C.fmt.datetimeCN(data.purchased_at)) + "</span>" +
            "<span>采购单号：" + esc(data.order_no || "—") + "</span>" +
            "<span>采购人：" + esc(purchaser) + "</span>" +
            payHtml +
            "<span>整单金额 " + money(data.total_amount) + "</span>" +
          "</div>" +
        "</div>" +
        '<div class="status-line">' + badges + "</div>" +
      "</div>" +
      '<div class="detail-body">' +
        correctionPanel(data) + issuesHtml +
        "<div><div class=\"section-title\"><b>采购明细</b><span>字段与手机录入端一致 · 管理员只读</span></div>" + linesHtml + "</div>" +
        "<div><div class=\"section-title\"><b>凭证照片</b><span>全部照片按类展示，含复称照片 · 点击可看大图</span></div>" + renderPhotosSection(data.photos) + "</div>" +
        "<div><div class=\"section-title\"><b>复核记录</b></div>" + renderNotesSection(data.notes) + "</div>" +
        '<div class="rv-note-editor">' +
          '<div class="section-title"><b>复核备注（可附照片）</b><span>不修改采购原始记录</span></div>' +
          '<textarea id="rv-note-input" class="note" rows="3" placeholder="填写复核说明（可选）…"></textarea>' +
          '<div class="photos" id="rv-pending-photos" style="margin-top:10px"></div>' +
          '<div class="note-meta">保存后记录填写人和时间；备注与照片作为复核记录单独留存。</div>' +
          '<div class="rv-fail-row" id="rv-fail-row"></div>' +
        "</div>" +
      "</div>" +
      '<div class="detail-foot">' +
        '<div class="foot-tip">' +
          '<button type="button" class="btn text small" id="rv-prev" data-no="' + esc(prevNo) + '"' + (prevNo ? "" : " disabled") + ">上一单</button>" +
          "<span> / </span>" +
          '<button type="button" class="btn text small" id="rv-next" data-no="' + esc(nextNo) + '"' + (nextNo ? "" : " disabled") + ">下一单</button>" +
        "</div>" +
        '<div class="foot-actions">' +
          '<button type="button" class="btn" id="rv-cancel">取消</button>' +
          '<button type="button" class="btn primary" id="rv-approve">复核通过</button>' +
          '<button type="button" class="btn danger" id="rv-reject">退回补证</button>' +
        "</div>" +
      "</div>";

    if (data.pending_correction || data.voided) {
      box.querySelector(".rv-note-editor").hidden = true;
      box.querySelector(".foot-actions").textContent = data.voided ? "已作废，仅供查看" : "请先处理更正申请";
      if (!data.voided) {
        el("rv-accept").onclick = function () { decideCorrection(data, true); };
        el("rv-deny").onclick = function () { decideCorrection(data, false); };
      }
    }
    bindDetailEvents(data);
    bindPriceHistory();
    renderPendingPhotos();
    renderFailRow();
    resolvePhotoThumbs(box);
  }

  function resolvePhotoThumbs(root) {
    var imgs = root.querySelectorAll("img[data-src]");
    Array.prototype.forEach.call(imgs, function (img) {
      var src = img.getAttribute("data-src");
      C.photos.objectUrl(src).then(function (url) { img.src = url; });
    });
  }

  function bindDetailEvents(data) {
    var box = el("rv-detail");
    if (!box) return;

    var prev = el("rv-prev");
    var next = el("rv-next");
    if (prev && prev.getAttribute("data-no")) prev.addEventListener("click", function () { selectOrder(prev.getAttribute("data-no")); });
    if (next && next.getAttribute("data-no")) next.addEventListener("click", function () { selectOrder(next.getAttribute("data-no")); });

    var approve = el("rv-approve");
    var reject = el("rv-reject");
    var cancel = el("rv-cancel");
    if (approve) approve.addEventListener("click", function () { submitReview("approve"); });
    if (reject) reject.addEventListener("click", function () { submitReview("reject"); });
    if (cancel) cancel.addEventListener("click", cancelDraft);

    // 凭证照片 / 备注照片大图查看
    Array.prototype.forEach.call(box.querySelectorAll(".photo"), function (btn) {
      btn.addEventListener("click", function () {
        var noteIdx = btn.getAttribute("data-note");
        var i = Number(btn.getAttribute("data-i"));
        if (noteIdx !== null) {
          var note = (data.notes || [])[Number(noteIdx)];
          if (note && note.photos) openPhotoLightbox(note.photos, i);
          return;
        }
        if (i < 0) return;
        openPhotoLightbox(data.photos, i);
      });
    });
  }

  function openPhotoLightbox(photos, index) {
    Promise.all((photos || []).map(function (p) { return C.photos.objectUrl(p.url); }))
      .then(function (urls) { C.ui.lightbox(urls, index); })
      .catch(function () { C.ui.toast("照片加载失败", "err"); });
  }

  function loadDetail(no) {
    S.detailLoading = true;
    S.detailError = "";
    renderDetailPlaceholder();
    var seq = ++S.detailSeq;
    C.http.get(API + "/review-orders/" + encodeURIComponent(no), buildFilters())
      .then(function (data) {
        if (seq !== S.detailSeq) return;
        S.detail = data;
        S.selected = no;
        S.detailLoading = false;
        renderDetail(data);
      })
      .catch(function (err) {
        if (seq !== S.detailSeq) return;
        S.detailLoading = false;
        S.detailError = err && err.message ? err.message : "网络异常，请稍后重试";
        renderDetailPlaceholder();
      });
  }

  function selectOrder(no, discard) {
    if (!no || S.submitting) return;
    if (no === S.selected) {
      if (S.detailLoading) return;
      var row = S.list.find(function (it) { return it.order_no === no; });
      if (S.detail && !S.detailError && row &&
          !!row.has_pending_correction === !!S.detail.pending_correction) return;
    }
    var note = el("rv-note-input");
    if (!discard && ((note && note.value.trim()) || S.pendingPhotos.length || S.failedPhotos.length)) {
      C.ui.modal({
        title: "切换单据？",
        bodyHTML: "切换将丢弃未提交的备注和未上传的照片。",
        buttons: [
          {text: "继续填写", onClick: function (close) { close(); }},
          {text: "放弃并切换", kind: "danger", onClick: function (close) { close(); selectOrder(no, true); }}
        ]
      });
      return;
    }
    S.detail = null;
    S.priceSeq++;
    S.selected = no;
    S.pendingPhotos = [];
    S.failedPhotos = [];
    loadDetail(no);
    renderList(); // 同步选中态
  }

  // ---------- 备注照片（本地预览 / 重试） ----------
  function renderPendingPhotos() {
    var box = el("rv-pending-photos");
    if (!box) return;
    box.innerHTML = "";
    S.pendingPhotos.forEach(function (item, i) {
      var url = URL.createObjectURL(item.file);
      var b = document.createElement("button");
      b.type = "button";
      b.className = "photo";
      b.title = "点击移除";
      b.innerHTML = '<img alt="待上传备注照片" src="' + url + '">';
      b.addEventListener("click", function () {
        S.pendingPhotos.splice(i, 1);
        URL.revokeObjectURL(url);
        renderPendingPhotos();
      });
      box.appendChild(b);
    });
    var add = document.createElement("button");
    add.type = "button";
    add.className = "add-photo";
    add.textContent = "＋ 添加照片";
    add.addEventListener("click", function () { if (fileInput) fileInput.click(); });
    box.appendChild(add);
  }

  function renderFailRow() {
    var row = el("rv-fail-row");
    if (!row) return;
    if (!S.failedPhotos.length) { row.innerHTML = ""; return; }

    var n = S.failedPhotos.length;
    var itemsHtml = S.failedPhotos.map(function (f, i) {
      var label = f.name || ("照片 " + (i + 1));
      return (
        '<div class="rv-fail-item">' +
          '<div class="rv-fail-info">' +
            '<span class="rv-fail-name">' + esc(label) + "</span>" +
            '<span class="rv-fail-reason">' + esc(f.reason || "上传失败") + "</span>" +
          "</div>" +
          '<div class="rv-fail-actions">' +
            '<button type="button" class="btn text small" data-act="retry" data-id="' + esc(f.photoId) + '">重试</button>' +
            '<button type="button" class="btn text small" data-act="remove" data-id="' + esc(f.photoId) + '">移除</button>' +
          "</div>" +
        "</div>"
      );
    }).join("");

    row.innerHTML =
      '<details class="rv-fail-details" ' + (n === 1 ? "open" : "") + ">" +
        "<summary><span class=\"badge red\">" + n + " 张照片未上传</span></summary>" +
        (n > 1 ? '<div class="rv-fail-bar"><button type="button" class="btn text small" data-act="retry-all">全部重试</button></div>' : "") +
        '<div class="rv-fail-list">' + itemsHtml + "</div>" +
      "</details>";

    Array.prototype.forEach.call(row.querySelectorAll("[data-act]"), function (btn) {
      btn.addEventListener("click", function () {
        var act = btn.getAttribute("data-act");
        var id = btn.getAttribute("data-id");
        if (act === "retry-all") { retryPhotos(); }
        else if (act === "retry") { retryOne(id); }
        else if (act === "remove") { removeFailed(id); }
      });
    });
  }

  function removeFailed(photoId) {
    S.failedPhotos = S.failedPhotos.filter(function (f) { return f.photoId !== photoId; });
    renderFailRow();
  }

  function bindFileInput() {
    fileInput = document.createElement("input");
    fileInput.type = "file";
    fileInput.accept = "image/*";
    fileInput.multiple = true;
    fileInput.hidden = true;
    fileInput.addEventListener("change", function () {
      var files = Array.prototype.slice.call(fileInput.files || []);
      files.forEach(function (f) {
        S.pendingPhotos.push({
          file: f,
          photoId: genPhotoId(),
          name: f.name || ("照片 " + (S.pendingPhotos.length + 1)),
        });
      });
      fileInput.value = "";
      renderPendingPhotos();
    });
    document.body.appendChild(fileInput);
  }

  // ---------- 复核提交 ----------
  function setBusy(busy) {
    ["rv-approve", "rv-reject"].forEach(function (id) {
      var btn = el(id);
      if (btn) btn.disabled = busy;
    });
  }

  async function submitReview(action) {
    if (S.submitting || S.detailLoading || !S.detail || S.detail.order_no !== S.selected) return;
    var no = S.detail.order_no;
    var noteEl = el("rv-note-input");
    var note = noteEl ? noteEl.value.trim() : "";
    if (action === "reject" && !note) {
      C.ui.toast("请在复核备注中说明需补充的资料", "err");
      noteEl.focus();
      return;
    }

    S.submitting = true;
    setBusy(true);
    try {
      // 顺序固定：先保存复核结论与备注文本，再上传备注照片。
      var resp = await C.http.post(API + "/review-orders/" + encodeURIComponent(no) + "/review", {
        action: action,
        note: note,
      });
      var noteId = resp && resp.note_id;

      if (S.pendingPhotos.length && noteId) {
        var queue = S.pendingPhotos.slice();
        for (var i = 0; i < queue.length; i++) {
          var item = queue[i];
          try {
            await uploadOne(noteId, item);
          } catch (e) {
            noteFailed(item, classifyUploadError(e), noteId);
          }
        }
      }
      S.pendingPhotos = [];

      if (S.failedPhotos.length) {
        // 一批上传结束后只给一次汇总提示，不逐张弹错误。
        C.ui.toast("复核结论已保存，" + S.failedPhotos.length + " 张照片未上传，可重试", "err");
        renderFailRow();
        loadDetail(no); // 刷新备注时间线；失败重试区由 S.failedPhotos 保留，不被冲掉
      } else {
        C.ui.toast(action === "approve" ? "复核通过" : "已退回采购人补证", "ok");
        loadList();
        loadDetail(no);
      }
    } catch (err) {
      C.ui.toast(err && err.message ? err.message : "提交失败，请稍后重试", "err");
    } finally {
      S.submitting = false;
      setBusy(false);
    }
  }

  function findFailed(photoId) {
    for (var i = 0; i < S.failedPhotos.length; i++) {
      if (S.failedPhotos[i].photoId === photoId) return S.failedPhotos[i];
    }
    return null;
  }

  async function retryPhotos() {
    if (!S.failedPhotos.length) { C.ui.toast("暂无待重试照片", "info"); return; }
    if (S.submitting) return;
    S.submitting = true;
    setBusy(true);
    try {
      var queue = S.failedPhotos.slice();
      var stillFailed = [];
      for (var i = 0; i < queue.length; i++) {
        var item = queue[i];
        try {
          await uploadOne(item.noteId, item);
        } catch (e) {
          noteFailed(item, classifyUploadError(e), item.noteId);
          stillFailed.push(item.photoId);
        }
      }
      S.failedPhotos = S.failedPhotos.filter(function (f) { return stillFailed.indexOf(f.photoId) >= 0; });
      if (S.failedPhotos.length) {
        C.ui.toast("仍有 " + S.failedPhotos.length + " 张照片未上传，可再次重试", "err");
      } else {
        C.ui.toast("备注照片已上传", "ok");
        if (S.detail) loadDetail(S.detail.order_no);
      }
      renderFailRow();
    } finally {
      S.submitting = false;
      setBusy(false);
    }
  }

  async function retryOne(photoId) {
    if (S.submitting) return;
    var item = findFailed(photoId);
    if (!item) return;
    S.submitting = true;
    setBusy(true);
    try {
      var ok = true;
      try {
        await uploadOne(item.noteId, item);
      } catch (e) {
        ok = false;
        noteFailed(item, classifyUploadError(e), item.noteId);
      }
      if (ok) {
        S.failedPhotos = S.failedPhotos.filter(function (f) { return f.photoId !== photoId; });
        if (!S.failedPhotos.length && S.detail) loadDetail(S.detail.order_no);
      }
      renderFailRow();
    } finally {
      S.submitting = false;
      setBusy(false);
    }
  }

  function cancelDraft() {
    var noteEl = el("rv-note-input");
    var hasDraft = (noteEl && noteEl.value.trim()) || S.pendingPhotos.length || S.failedPhotos.length;
    var doClear = function () {
      S.pendingPhotos = [];
      S.failedPhotos = [];
      if (noteEl) noteEl.value = "";
      renderPendingPhotos();
      renderFailRow();
      // 窄屏返回列表；宽屏保留当前详情，仅清空未提交草稿
      if (window.matchMedia && window.matchMedia("(max-width:1100px)").matches) {
        S.selected = null;
        S.detail = null;
        renderDetailPlaceholder();
      }
    };
    if (hasDraft) {
      C.ui.modal({
        title: "放弃本次填写？",
        bodyHTML: '<div class="modal-body-text">备注文字和待上传照片尚未提交，取消后将清空。</div>',
        buttons: [
          { text: "继续填写", kind: "", onClick: function (close) { close(); } },
          { text: "放弃", kind: "danger", onClick: function (close) { close(); doClear(); } },
        ],
      });
    } else {
      doClear();
    }
  }

  // ---------- 顶栏筛选 ----------
  function updateAbnormalButton() {
    var btn = el("rv-abnormal");
    if (!btn) return;
    btn.classList.toggle("is-on", !!S.filters.abnormal);
    btn.setAttribute("aria-pressed", String(!!S.filters.abnormal));
  }

  function buildActions(actionsEl) {
    actionsEl.innerHTML =
      '<div class="filter rv-date-range">' +
        '<label>日期 <input type="date" id="rv-start"></label>' +
        '<span class="muted">—</span>' +
        '<label><input type="date" id="rv-end"></label>' +
      "</div>" +
      '<div class="filter rv-search">' +
        '<input type="search" id="rv-q" placeholder="商家 / 物品" autocomplete="off">' +
        '<button type="button" class="rv-search-btn" id="rv-search" aria-label="搜索">' +
          '<svg class="rv-search-icon" aria-hidden="true"><use href="/admin-assets/icons.svg#search"></use></svg>' +
          "<span>搜索</span>" +
        "</button>" +
      "</div>" +
      '<button type="button" class="filter rv-abnormal" id="rv-abnormal">只看异常</button>';

    var range = S.initialized ? { start: S.filters.start_date, end: S.filters.end_date } : defaultRange();
    S.initialized = true;
    var start = el("rv-start");
    var end = el("rv-end");
    start.value = range.start;
    end.value = range.end;
    S.filters.start_date = range.start;
    S.filters.end_date = range.end;

    start.addEventListener("change", function () { S.filters.start_date = start.value; loadList(); });
    end.addEventListener("change", function () { S.filters.end_date = end.value; loadList(); });

    var q = el("rv-q");
    q.value = S.filters.q;
    var timer = null;
    function applySearch() {
      if (!q.isConnected) return;
      S.filters.q = q.value.trim();
      loadList();
    }
    q.addEventListener("input", function () {
      if (timer) clearTimeout(timer);
      timer = setTimeout(applySearch, 300); // 保留 300ms 输入防抖
    });
    q.addEventListener("keydown", function (ev) {
      if (ev.key === "Enter") {
        if (timer) clearTimeout(timer);
        applySearch();
        q.focus();
      }
    });

    var searchBtn = el("rv-search");
    searchBtn.addEventListener("click", function () {
      if (timer) clearTimeout(timer);
      applySearch();
      q.focus(); // 点击立即查询并聚焦输入框
    });

    var abnormal = el("rv-abnormal");
    updateAbnormalButton();
    abnormal.addEventListener("click", function () {
      var abnormalOn = !S.filters.abnormal;
      S.filters.abnormal = abnormalOn ? 1 : 0;
      if (!abnormalOn) S.filters.issue_type = "";
      updateAbnormalButton();
      renderChips();
      loadList();
    });
  }

  // ---------- 页面注册 ----------
  function mount(host, actionsEl) {
    injectStyle();
    bindFileInput();
    buildActions(actionsEl);
    host.innerHTML =
      '<div class="review-workspace workspace">' +
        '<div class="panel review-list-panel">' +
          '<div class="list-head"><b>单据列表</b><span id="rv-count"></span></div>' +
          '<div class="rv-chips" id="rv-chips"></div>' +
          '<div class="review-list" id="rv-list"></div>' +
        "</div>" +
        '<div class="panel review-detail-panel detail" id="rv-detail"></div>' +
      "</div>";
    renderChips();
    renderDetailPlaceholder();
    loadList();
  }

  function onShow(params) {
    buildActions(el("top-actions"));
    loadList();
    if (params && params.order_no) selectOrder(params.order_no);
  }

  C.page("review", {
    title: "核对单据",
    mount: mount,
    onShow: onShow,
  });
})();
