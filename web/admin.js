/* 食堂采购第三阶段管理网页（R1 返工）：电脑/手机响应式，无外部依赖。 */
(function () {
  "use strict";

  const $ = (selector, root = document) => root.querySelector(selector);
  const $$ = (selector, root = document) => Array.from(root.querySelectorAll(selector));

  const state = {
    token: "",
    user: null,
    nav: "confirm",
    report: null,
    sourceOptions: [],
    issueFilter: "",
    anomalyExpanded: false,
    currentOrderNo: null,
    currentDetail: null,
    closings: [],
    archiveClosings: [],
    exportRange: { start: "", end: "", preset: "thisMonth", year: 2026, month: "", source: "" },
    exportPreview: null,
    exportPreviewSeq: 0,
    exportBusy: false,
    precheck: null,
    objectUrls: [],
    savedScrollY: 0,
    lastUpdatedAt: "",
    pollTimer: null,
    orderLimit: 20,
    filteredOrders: [],
  };

  const STATUS_TONE = {
    confirmed: "",
    received_unconfirmed: "amber",
    needs_reconfirmation: "amber",
    not_received: "red",
    reviewed: "",
    pending_review: "gray",
    returned: "red",
    responded: "amber",
    needs_rereview: "amber",
    resolved: "",
    open: "red",
  };

  // D5：管理网页不展示纯财务口径（报销/结清/余额类）。后端财务校验、流水、历史导出与封账快照口径保留。
  const FINANCE_ONLY_ANOMALY_TYPES = new Set(["legacy_reimbursement", "unsettled", "voided_with_finance"]);
  const FINANCE_ONLY_REVIEW_STATUS = new Set(["legacy_reimbursement", "unsettled", "voided_with_finance"]);
  const visibleAnomalies = (list) => (list || []).filter((a) => !FINANCE_ONLY_ANOMALY_TYPES.has(a.type));
  const visibleReviewPill = (status, label) => {
    if (!label || FINANCE_ONLY_REVIEW_STATUS.has(status)) return "";
    return pill(label, STATUS_TONE[status] ?? "");
  };

  // R7：跨周预览按“采购人 × 自然周”去重，复用后端 summary.unreceived_weeks；
  // 不再只看首周/展示周的 unreceived_purchasers，避免把其它周未交误报为“均已收到”。
  function unreceivedByWeek(summary) {
    const weeks = (summary && summary.unreceived_weeks) || [];
    const byUser = new Map();
    weeks.forEach((w) => {
      const key = w.username;
      if (!byUser.has(key)) {
        byUser.set(key, { username: key, displayName: w.display_name || key, weeks: [] });
      }
      byUser.get(key).weeks.push({
        weekStart: w.week_start,
        weekEnd: w.week_end,
        status: w.status,
        statusLabel: w.status_label || w.status,
      });
    });
    return Array.from(byUser.values());
  }

  function unreceivedUserCount(summary) {
    return unreceivedByWeek(summary).length;
  }

  // 采购人卡片逐周状态：任一周未收到即纳入未收到分组；状态来自后端 weeks[]。
  function purchaserIsUnreceived(p) {
    const weeks = p.weeks || [];
    if (weeks.some((w) => w.status === "not_received")) return true;
    return p.status === "not_received";
  }

  const CONFIRM_STATUS_LABELS = {
    confirmed: "已确认",
    received_unconfirmed: "资料已收到，待采购人确认",
    needs_reconfirmation: "需重新确认",
    not_received: "未收到资料",
    scope_no_match: "筛选无匹配",
    unknown: "未知状态",
  };

  const PHOTO_CATEGORY_LABELS = {
    receipt: "小票",
    payment: "付款截图",
    goods: "实物照",
    scale: "秤面照",
    reweigh: "复称照",
  };

  function sourceDisplayLabel(value) {
    return value === "__unspecified__" || !value ? "未指定来源" : value;
  }

  function sourceOptionLabel(value) {
    return value === "__unspecified__" ? "未指定来源" : value;
  }

  const PHOTO_SOURCE_LABELS = {
    gallery: "相册选择",
    camera: "应用内拍照",
    legacy: "历史资料",
  };

  const REVIEW_METHOD_LABELS = {
    self_report: "采购人自报复称（无管理员核对效力）",
    document_check: "资料核对",
    onsite_check: "本人现场抽查",
  };

  const ACTION_LABELS = {
    return_for_supplement: "退回补证",
    purchaser_response: "采购人回应/补件说明",
    purchaser_correction_request: "采购人更正申请（待复核）",
    admin_accept: "管理员复核通过",
    admin_correction: "采购信息更正（追加版本）",
    admin_correction_reject: "管理员驳回更正申请",
    admin_void: "采购单作废（保留原件）",
  };

  const CHANGE_FIELD_LABELS = {
    merchant: "商户名称",
    difference_reason: "差额说明",
    payment_method: "支付方式",
    receipt_status: "小票状态",
    purchased_at: "采购时间（北京时间）",
  };

  function beijingDisplay(value) {
    if (value == null || value === "") return "—";
    return fmtDateTime(value);
  }

  function beijingInputToIso(value) {
    if (!value) return "";
    const text = String(value).trim();
    if (!text) return "";
    return (text.length === 16 ? `${text}:00` : text) + "+08:00";
  }

  function esc(value) {
    return String(value == null ? "" : value)
      .replaceAll("&", "&amp;")
      .replaceAll("<", "&lt;")
      .replaceAll(">", "&gt;")
      .replaceAll('"', "&quot;")
      .replaceAll("'", "&#39;");
  }

  function money(value) {
    return value == null || value === "" ? "—" : String(value);
  }

  function humanizeText(value) {
    return String(value == null ? "" : value)
      .replace(/\d{4}-\d{2}-\d{2}T\d{2}:\d{2}(?::\d{2}(?:\.\d+)?)?(?:Z|[+-]\d{2}:\d{2})/g, (m) => fmtDateTime(m))
      .replaceAll("（receipt）", "（小票）")
      .replaceAll("（payment）", "（付款截图）")
      .replaceAll("receipt", "小票")
      .replaceAll("payment", "付款截图")
      .replaceAll("reweigh", "复称")
      .replaceAll("document_check", "资料核对")
      .replaceAll("onsite_check", "本人现场抽查")
      .replaceAll("self_report", "采购人自报");
  }

  function beijingOffsetMs() {
    return 8 * 3600 * 1000;
  }

  function beijingTodayStr() {
    return new Date(Date.now() + beijingOffsetMs()).toISOString().slice(0, 10);
  }

  function beijingMonthStr() {
    return new Date(Date.now() + beijingOffsetMs()).toISOString().slice(0, 7);
  }

  function addDays(dateStr, days) {
    const parts = dateStr.split("-").map(Number);
    const dt = new Date(Date.UTC(parts[0], parts[1] - 1, parts[2] + days));
    return dt.toISOString().slice(0, 10);
  }

  function weekStartOf(dateStr) {
    const parts = dateStr.split("-").map(Number);
    const dt = new Date(Date.UTC(parts[0], parts[1] - 1, parts[2]));
    const offset = (dt.getUTCDay() + 6) % 7;
    return addDays(dateStr, -offset);
  }

  function addMonths(dateStr, delta) {
    const parts = dateStr.split("-").map(Number);
    const dt = new Date(Date.UTC(parts[0], parts[1] - 1 + delta, 1));
    const lastDay = new Date(Date.UTC(dt.getUTCFullYear(), dt.getUTCMonth() + 1, 0)).getUTCDate();
    const day = Math.min(parts[2] || 1, lastDay);
    return new Date(Date.UTC(dt.getUTCFullYear(), dt.getUTCMonth(), day)).toISOString().slice(0, 10);
  }

  function monthFirst(monthStr) {
    return `${monthStr}-01`;
  }

  function monthLast(monthStr) {
    const [y, m] = monthStr.split("-").map(Number);
    return new Date(Date.UTC(y, m, 0)).toISOString().slice(0, 10);
  }

  function exportPresetRange(preset, opts = {}) {
    const today = opts.today || beijingTodayStr();
    const year = opts.year || Number(today.slice(0, 4));
    const month = opts.month || today.slice(0, 7);
    if (preset === "thisMonth") return [`${today.slice(0, 7)}-01`, today];
    if (preset === "lastMonth") {
      const prev = addMonths(`${today.slice(0, 7)}-01`, -1).slice(0, 7);
      return [monthFirst(prev), monthLast(prev)];
    }
    if (preset === "month") return [monthFirst(month), monthLast(month)];
    if (preset === "firstHalf") return [`${year}-01-01`, `${year}-06-30`];
    if (preset === "secondHalf") return [`${year}-07-01`, `${year}-12-31`];
    if (preset === "fullYear") return [`${year}-01-01`, `${year}-12-31`];
    return ["", ""];
  }

  function isValidDateRange(start, end) {
    return Boolean(
      start && end && /^\d{4}-\d{2}-\d{2}$/.test(start) && /^\d{4}-\d{2}-\d{2}$/.test(end) &&
      start <= end && start >= "2020-01-01" && end <= "2035-12-31"
    );
  }

  function beijingParts(value) {
    if (!value) return null;
    const d = value instanceof Date ? value : new Date(value);
    if (Number.isNaN(d.getTime())) return null;
    try {
      const fmt = new Intl.DateTimeFormat("en-GB", {
        timeZone: "Asia/Shanghai",
        year: "numeric",
        month: "2-digit",
        day: "2-digit",
        hour: "2-digit",
        minute: "2-digit",
        second: "2-digit",
        hourCycle: "h23",
      });
      const map = {};
      for (const part of fmt.formatToParts(d)) map[part.type] = part.value;
      return map;
    } catch (_) {
      return null;
    }
  }

  function fmtDateTime(value) {
    if (!value) return "—";
    const p = beijingParts(value);
    if (!p) return String(value);
    return `${p.year}-${p.month}-${p.day} ${p.hour}:${p.minute}`;
  }

  function fmtShortBeijing(value) {
    if (!value) return "";
    const p = beijingParts(value);
    if (!p) return String(value);
    return `${Number(p.month)}月${Number(p.day)}日 ${p.hour}:${p.minute}`;
  }

  function fmtDateCn(dateStr) {
    if (!dateStr || !/^\d{4}-\d{2}-\d{2}$/.test(dateStr)) return dateStr || "—";
    const parts = dateStr.split("-");
    return `${Number(parts[1])}月${Number(parts[2])}日`;
  }

  function pill(text, tone = "") {
    return `<span class="pill ${tone || ""}">${esc(text)}</span>`;
  }

  function newEventId(prefix) {
    const rand = (window.crypto && crypto.randomUUID)
      ? crypto.randomUUID()
      : `${Date.now()}-${Math.random().toString(16).slice(2)}`;
    return `${prefix}-${rand}`;
  }

  function toast(message, duration = 2600) {
    const el = $("#toast");
    el.textContent = message;
    el.hidden = false;
    clearTimeout(toast._timer);
    toast._timer = setTimeout(() => { el.hidden = true; }, duration);
  }

  async function parseError(resp) {
    let detail = "";
    try {
      const body = await resp.json();
      if (typeof body.detail === "string") detail = body.detail;
      else if (Array.isArray(body.detail)) detail = body.detail.map((x) => x.msg || JSON.stringify(x)).join("；");
      else detail = JSON.stringify(body.detail);
    } catch (_) {
      detail = `请求失败（HTTP ${resp.status}）`;
    }
    return detail || `请求失败（HTTP ${resp.status}）`;
  }

  async function apiFetch(path, options = {}) {
    const headers = { ...(options.headers || {}) };
    if (state.token) headers.Authorization = `Bearer ${state.token}`;
    let body = options.body;
    if (body != null && !(body instanceof FormData) && typeof body !== "string") {
      headers["Content-Type"] = "application/json";
      body = JSON.stringify(body);
    }
    const resp = await fetch(path, { ...options, headers, body });
    if (resp.status === 401) {
      clearSession();
      showLogin("登录已失效，请重新登录");
      throw new Error("登录已失效，请重新登录");
    }
    if (!resp.ok) throw new Error(await parseError(resp));
    return resp.json();
  }

  /* 鉴权资源（照片等二进制）统一 401 处理；403/404 在错误对象上保留状态码供调用方提示。 */
  async function authFetch(url, options = {}) {
    const headers = { ...(options.headers || {}) };
    if (state.token) headers.Authorization = `Bearer ${state.token}`;
    const resp = await fetch(url, { ...options, headers });
    if (resp.status === 401) {
      clearSession();
      showLogin("登录已失效，请重新登录");
      const err = new Error("登录已失效，请重新登录");
      err.status = 401;
      throw err;
    }
    if (!resp.ok) {
      const err = new Error(await parseError(resp));
      err.status = resp.status;
      throw err;
    }
    return resp;
  }

  async function downloadFrom(path, fallbackName) {
    const resp = await fetch(path, {
      headers: state.token ? { Authorization: `Bearer ${state.token}` } : {},
    });
    if (resp.status === 401) {
      clearSession();
      showLogin("登录已失效，请重新登录");
      throw new Error("登录已失效，请重新登录");
    }
    if (!resp.ok) throw new Error(await parseError(resp));
    const blob = await resp.blob();
    let filename = fallbackName;
    const disposition = resp.headers.get("Content-Disposition") || "";
    const match = disposition.match(/filename\*=UTF-8''([^;]+)/i);
    if (match) {
      try { filename = decodeURIComponent(match[1]); } catch (_) { /* 保留默认文件名 */ }
    }
    const url = URL.createObjectURL(blob);
    const a = document.createElement("a");
    a.href = url;
    a.download = filename;
    document.body.appendChild(a);
    a.click();
    a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1500);
    let scope = "";
    const scopeHeader = resp.headers.get("X-Export-Scope") || "";
    if (scopeHeader) {
      try { scope = decodeURIComponent(scopeHeader); } catch (_) { scope = scopeHeader; }
    }
    return {
      filename,
      version: resp.headers.get("X-Export-Version") || "",
      mode: resp.headers.get("X-Export-Mode") || "",
      missing: resp.headers.get("X-Export-Missing-Count") || "0",
      scope,
    };
  }

  function clearSession() {
    state.token = "";
    state.user = null;
  }

  function showLogin(message = "") {
    $("#app-view").hidden = true;
    $("#login-view").hidden = false;
    $("#login-error").textContent = message;
    closeDrawer();
    $("#login-password").value = "";
  }

  function showApp() {
    $("#login-view").hidden = true;
    $("#app-view").hidden = false;
    $("#user-label").textContent = state.user.display_name || state.user.username;
  }

  async function enterApp() {
    showApp();
    if (!$("#week-start").value) $("#week-start").value = weekStartOf(beijingTodayStr());
    await Promise.all([loadDashboard(), loadClosings()]);
    await refreshExportPreview();
    startPolling();
  }

  function initExportPanel() {
    const today = beijingTodayStr();
    const year = Number(today.slice(0, 4));
    const month = today.slice(0, 7);
    $("#export-archive-month").value = month;
    $("#export-archive-month").min = "2020-01";
    $("#export-archive-month").max = "2035-12";
    $("#export-year").value = String(year);
    $("#export-pick-month").value = month;
    const [start, end] = exportPresetRange("thisMonth", { today, year, month });
    state.exportRange = { start, end, preset: "thisMonth", year, month, source: "" };
    state.exportPreview = null;
    $("#export-start-date").value = start;
    $("#export-end-date").value = end;
    $("#export-source").value = "";
    const presets = $("#export-range-presets");
    if (presets) {
      $$(".preset-btn", presets).forEach((btn) => {
        btn.addEventListener("click", () => {
          const preset = btn.dataset.preset || "";
          const yearInput = Number($("#export-year").value || year);
          const monthInput = $("#export-pick-month").value || month;
          if (!Number.isInteger(yearInput) || yearInput < 2020 || yearInput > 2035) {
            showRangeError("报账年份需在 2020 至 2035 之间");
            return;
          }
          if (preset === "month" && !/^\d{4}-\d{2}$/.test(monthInput)) {
            showRangeError("请先在“选月份”框中选择要报账的月份");
            return;
          }
          const [s, e] = exportPresetRange(preset, { today, year: yearInput, month: monthInput });
          state.exportRange = {
            start: s, end: e, preset, year: yearInput, month: monthInput,
            source: $("#export-source").value,
          };
          $("#export-start-date").value = s;
          $("#export-end-date").value = e;
          clearRangeError();
          updateExportControls();
          refreshExportPreview();
        });
      });
    }
    const syncCustom = () => {
      state.exportRange = {
        start: $("#export-start-date").value,
        end: $("#export-end-date").value,
        preset: "custom",
        year: Number($("#export-year").value || year),
        month: $("#export-pick-month").value || month,
        source: $("#export-source").value,
      };
      updateExportControls();
      refreshExportPreview();
    };
    $("#export-start-date").addEventListener("change", syncCustom);
    $("#export-end-date").addEventListener("change", syncCustom);
    $("#export-year").addEventListener("change", () => {
      const preset = state.exportRange.preset;
      if (!["firstHalf", "secondHalf", "fullYear"].includes(preset)) return;
      const y = Number($("#export-year").value || year);
      if (!Number.isInteger(y) || y < 2020 || y > 2035) {
        showRangeError("报账年份需在 2020 至 2035 之间");
        return;
      }
      const [s, e] = exportPresetRange(preset, { year: y });
      state.exportRange = { ...state.exportRange, start: s, end: e, year: y };
      $("#export-start-date").value = s;
      $("#export-end-date").value = e;
      clearRangeError();
      updateExportControls();
      refreshExportPreview();
    });
    $("#export-pick-month").addEventListener("change", () => {
      if (state.exportRange.preset !== "month") return;
      const m = $("#export-pick-month").value;
      if (!/^\d{4}-\d{2}$/.test(m)) return;
      const [s, e] = exportPresetRange("month", { month: m });
      state.exportRange = { ...state.exportRange, start: s, end: e, month: m };
      $("#export-start-date").value = s;
      $("#export-end-date").value = e;
      clearRangeError();
      updateExportControls();
      refreshExportPreview();
    });
    $("#export-source").addEventListener("change", () => {
      state.exportRange = { ...state.exportRange, source: $("#export-source").value };
      refreshExportPreview();
    });
    $("#export-excel-btn").addEventListener("click", () => exportCurrent("excel"));
    $("#export-zip-btn").addEventListener("click", () => exportCurrent("photos.zip"));
    $("#export-archive-search-btn").addEventListener("click", () => searchArchiveMonth().catch((err) => setExportStatus(err.message || "查找封账版本失败", true)));
    $("#export-archive-version").addEventListener("change", updateArchiveSelection);
    $("#export-archive-excel-btn").addEventListener("click", () => exportArchiveSelected("excel"));
    $("#export-archive-zip-btn").addEventListener("click", () => exportArchiveSelected("photos.zip"));
    $("#export-archive-month").addEventListener("change", () => {
      state.archiveClosings = [];
      renderArchiveVersions();
    });
    updateExportControls();
  }

  function populateExportSourceOptions(options) {
    const select = $("#export-source");
    if (!select) return;
    const current = state.exportRange.source || select.value || "";
    const merged = Array.from(new Set([...(options || []), ...(current ? [current] : [])]));
    select.innerHTML = `<option value="">全部来源</option>` +
      merged.map((item) => `<option value="${esc(item)}">${esc(sourceOptionLabel(item))}</option>`).join("");
    select.value = merged.includes(current) ? current : "";
    state.exportRange.source = select.value;
  }

  function showRangeError(message) {
    const el = $("#export-range-error");
    if (!el) return;
    el.textContent = message;
    el.hidden = false;
  }

  function clearRangeError() {
    const el = $("#export-range-error");
    if (!el) return;
    el.textContent = "";
    el.hidden = true;
  }

  function updateArchiveSelection() {
    const select = $("#export-archive-version");
    const chosenId = select.value;
    const item = (state.archiveClosings || []).find((c) => c.closing_id === chosenId);
    const note = $("#export-archive-note");
    const excelBtn = $("#export-archive-excel-btn");
    const zipBtn = $("#export-archive-zip-btn");
    if (!item) {
      note.textContent = "该月暂无已选择的封账版本。";
      excelBtn.disabled = true;
      zipBtn.disabled = true;
      return;
    }
    note.textContent = `已选：${item._week_start} 至 ${item._week_end} · 第 ${item.version} 版 · ${item.closing_id}` +
      `${item.closed_at_beijing ? ` · 封账 ${fmtDateTime(item.closed_at_beijing)}` : ""}`;
    excelBtn.disabled = false;
    zipBtn.disabled = false;
  }

  function renderArchiveVersions() {
    const select = $("#export-archive-version");
    const list = state.archiveClosings || [];
    if (!list.length) {
      select.innerHTML = `<option value="">该月暂无封账版本</option>`;
      select.disabled = true;
      $("#export-archive-excel-btn").disabled = true;
      $("#export-archive-zip-btn").disabled = true;
      $("#export-archive-note").textContent = "该月暂无封账版本；封账快照不会因未选月份而删除。";
      return;
    }
    select.innerHTML = list.map((c) => {
      const label = `${c._week_start} 至 ${c._week_end} · 第 ${c.version} 版 · ${c.closing_id}` +
        (c.closed_at_beijing ? ` · ${fmtDateTime(c.closed_at_beijing)}` : "");
      return `<option value="${esc(c.closing_id)}">${esc(label)}</option>`;
    }).join("");
    select.disabled = false;
    select.value = list[0].closing_id;
    updateArchiveSelection();
  }

  async function searchArchiveMonth() {
    const month = $("#export-archive-month").value;
    if (!/^\d{4}-\d{2}$/.test(month)) {
      setExportStatus("请选择封账月份（YYYY-MM）", true);
      return;
    }
    const start = monthFirst(month);
    const end = monthLast(month);
    setExportStatus("正在查找该月封账版本…");
    const weeks = [];
    let cursor = weekStartOf(start);
    while (cursor <= end) {
      weeks.push(cursor);
      cursor = addDays(cursor, 7);
    }
    const results = await Promise.all(weeks.map((week) =>
      apiFetch(`/api/v1/admin/weekly-closings?week_start=${encodeURIComponent(week)}`)
        .then((data) => ({ week, closings: data.closings || [] }))
        .catch((err) => { console.warn("封账版本查询失败：", week, err); return { week, closings: [] }; })
    ));
    const byId = new Map();
    results.forEach(({ week, closings }) => {
      closings.forEach((c) => {
        const weekStart = c.week_start || week;
        const weekEnd = c.week_end || addDays(weekStart, 6);
        if (weekEnd >= start && weekStart <= end) {
          byId.set(c.closing_id, { ...c, _week_start: weekStart, _week_end: weekEnd });
        }
      });
    });
    state.archiveClosings = Array.from(byId.values()).sort((a, b) => {
      if (a._week_start !== b._week_start) return b._week_start.localeCompare(a._week_start);
      return Number(b.version || 0) - Number(a.version || 0);
    });
    renderArchiveVersions();
    if (state.archiveClosings.length) {
      setExportStatus(`已找到 ${month} 共 ${state.archiveClosings.length} 个封账版本，可在下拉框选择历史版本后重新导出。`);
    } else {
      setExportStatus(`${month} 暂无封账版本；可改选月份或先在封账区域完成封账。`);
    }
  }

  async function init() {
    const today = beijingTodayStr();
    $("#week-start").value = weekStartOf(today);
    $("#week-start").min = "2020-01-06";
    $("#week-start").max = "2035-12-31";
    $("#login-form").addEventListener("submit", onLogin);
    $("#logout-btn").addEventListener("click", onLogout);
    $("#login-password-toggle").addEventListener("click", togglePasswordVisibility);
    $$("#side-nav .nav-btn").forEach((btn) => {
      btn.addEventListener("click", () => switchNav(btn.dataset.nav));
    });
    $("#account-filter-btn").addEventListener("click", () => loadAccounts().catch(showLoadError));
    $("#account-add-btn").addEventListener("click", openAccountCreate);
    $("#account-q").addEventListener("keydown", (ev) => {
      if (ev.key === "Enter") loadAccounts().catch(showLoadError);
    });
    $("#load-btn").addEventListener("click", () => {
      Promise.all([loadDashboard(), loadClosings()]).catch(showLoadError);
    });
    $("#refresh-btn").addEventListener("click", () => reloadBackground());
    $("#orders-expand").addEventListener("click", () => {
      state.orderLimit = state.filteredOrders.length;
      if (state.report) renderOrders(state.report);
    });
    $("#btn-current-week").addEventListener("click", () => setWeekAndLoad(weekStartOf(beijingTodayStr())));
    $("#btn-prev-week").addEventListener("click", () => setWeekAndLoad(addDays($("#week-start").value || weekStartOf(beijingTodayStr()), -7)));
    $("#btn-next-week").addEventListener("click", () => setWeekAndLoad(addDays($("#week-start").value || weekStartOf(beijingTodayStr()), 7)));
    $("#source-filter").addEventListener("change", () => loadDashboard().catch(showLoadError));
    $("#toggle-filters").addEventListener("click", () => {
      const panel = $("#more-filters");
      panel.hidden = !panel.hidden;
      $("#toggle-filters").setAttribute("aria-expanded", panel.hidden ? "false" : "true");
    });
    $("#use-range").addEventListener("change", () => {
      const checked = $("#use-range").checked;
      $("#range-start").disabled = !checked;
      $("#range-end").disabled = !checked;
      if (checked && !$("#range-start").value) {
        $("#range-start").value = $("#week-start").value;
        $("#range-end").value = addDays($("#week-start").value, 6);
      }
    });
    $("#anomaly-more").addEventListener("click", () => {
      state.anomalyExpanded = !state.anomalyExpanded;
      if (state.report) renderAnomalies(state.report);
    });
    $("#priority-pending").addEventListener("click", () => scrollToSection("#orders-table-wrap"));
    $("#priority-unreceived").addEventListener("click", () => scrollToSection("#purchasers-unreceived-wrap"));
    $("#precheck-btn").addEventListener("click", () => precheckClosing().catch(showLoadError));
    $("#ack-issues").addEventListener("change", updateCloseButtonState);
    $("#ack-unreceived").addEventListener("change", updateCloseButtonState);
    $("#close-btn").addEventListener("click", createClosing);
    initExportPanel();
    $("#drawer-close").addEventListener("click", closeDrawer);
    $("#drawer-backdrop").addEventListener("click", closeDrawer);
    $("#lightbox-close").addEventListener("click", closeLightbox);
    $("#lightbox").addEventListener("click", (ev) => { if (ev.target.id === "lightbox") closeLightbox(); });
    document.addEventListener("keydown", (ev) => {
      if (ev.key === "Escape") {
        if (!$("#lightbox").hidden) closeLightbox();
        else if (!$("#order-drawer").hidden) closeDrawer();
      }
    });

    if (state.token) {
      try {
        const me = await apiFetch("/api/v1/auth/me");
        if (me.role !== "admin") {
          clearSession();
          showLogin("该账号不是管理员；管理网页仅管理员可用");
        } else {
          state.user = me;
          await enterApp();
        }
      } catch (err) {
        clearSession();
        showLogin(err.message || "");
      }
    } else {
      showLogin();
    }
  }

  function scrollToSection(selector) {
    const el = $(selector);
    if (el) el.scrollIntoView({ behavior: "smooth", block: "start" });
  }

  function showLoadError(err) {
    const message = err.message || "加载失败";
    toast(message);
    const bar = $("#load-error-bar");
    if (bar) {
      bar.hidden = false;
      bar.innerHTML = "";
      bar.appendChild(document.createTextNode(message + " "));
      const retry = document.createElement("button");
      retry.type = "button";
      retry.className = "link-btn";
      retry.textContent = "重试";
      retry.addEventListener("click", () => reloadBackground());
      bar.appendChild(retry);
    }
  }

  function markUpdated() {
    state.lastUpdatedAt = new Date();
    const el = $("#last-updated");
    if (el) el.textContent = `更新于 ${fmtShortBeijing(state.lastUpdatedAt)}`;
  }

  function clearLoadError() {
    const bar = $("#load-error-bar");
    if (bar) { bar.hidden = true; bar.innerHTML = ""; }
  }

  async function reloadBackground() {
    clearLoadError();
    try {
      await Promise.all([loadDashboard(), loadClosings()]);
      markUpdated();
    } catch (err) {
      showLoadError(err);
    }
  }

  function startPolling() {
    stopPolling();
    state.pollTimer = setInterval(() => {
      if (!state.token || state.exportBusy || !$("#order-drawer").hidden || !$("#lightbox").hidden) return;
      reloadBackground();
    }, 60000);
  }

  function stopPolling() {
    if (state.pollTimer) { clearInterval(state.pollTimer); state.pollTimer = null; }
  }

  async function onLogin(ev) {
    ev.preventDefault();
    const username = $("#login-username").value.trim();
    const password = $("#login-password").value;
    $("#login-error").textContent = "";
    if (!username || !password) {
      $("#login-error").textContent = "请输入账号和密码";
      return;
    }
    const btn = $("#login-submit");
    btn.disabled = true;
    try {
      const resp = await fetch("/api/v1/auth/login", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ username, password }),
      });
      if (!resp.ok) {
        $("#login-error").textContent = await parseError(resp);
        return;
      }
      const data = await resp.json();
      if (!data.user || data.user.role !== "admin") {
        $("#login-error").textContent = "该账号不是管理员，不能进入管理网页";
        return;
      }
      state.token = data.token;
      state.user = data.user;
      await enterApp();
    } catch (err) {
      $("#login-error").textContent = err.message || "登录失败";
    } finally {
      btn.disabled = false;
    }
  }

  async function onLogout() {
    stopPolling();
    try {
      if (state.token) await apiFetch("/api/v1/auth/logout", { method: "POST" });
    } catch (_) { /* 即使退出请求失败也清本地会话 */ }
    clearSession();
    showLogin();
  }

  function setWeekAndLoad(weekStart) {
    $("#week-start").value = weekStart;
    $("#use-range").checked = false;
    $("#range-start").disabled = true;
    $("#range-end").disabled = true;
    loadDashboard().catch(showLoadError);
    loadClosings().catch(showLoadError);
  }

  function currentFilterParams() {
    const params = new URLSearchParams();
    if ($("#use-range").checked) {
      const start = $("#range-start").value;
      const end = $("#range-end").value;
      if (!start || !end) throw new Error("请选择开始和结束日期");
      params.set("start_date", start);
      params.set("end_date", end);
    } else {
      const week = $("#week-start").value;
      if (!week) throw new Error("请选择自然周的周一日期");
      params.set("week_start", week);
    }
    const source = $("#source-filter").value;
    if (source) params.set("source", source);
    return params;
  }

  async function loadDashboard(options = {}) {
    const preserve = options.preserveScroll !== false;
    const keepY = window.scrollY;
    state.orderLimit = 20;
    const params = currentFilterParams();
    const report = await apiFetch(`/api/v1/admin/dashboard?${params.toString()}`);
    state.report = report;
    if (state.issueFilter && !(report.summary.anomaly_counts || {})[state.issueFilter]) {
      state.issueFilter = "";
    }
    renderSourceOptions(report.source_options || []);
    renderDashboard(report);
    updateExportControls();
    markUpdated();
    if (preserve) {
      requestAnimationFrame(() => window.scrollTo(0, keepY));
    }
  }

  function renderSourceOptions(options) {
    const select = $("#source-filter");
    if (!select) return;
    const current = select.value;
    const merged = Array.from(new Set([...(options || []), ...(current ? [current] : [])]));
    select.innerHTML = `<option value="">全部来源</option>` +
      merged.map((item) => `<option value="${esc(item)}">${esc(sourceOptionLabel(item))}</option>`).join("");
    select.value = current && merged.includes(current) ? current : "";
    populateExportSourceOptions(options || []);
  }

  function renderDashboard(report) {
    $("#scope-note").textContent =
      `${report.scope_note} 统计区间：${report.filters.start_date} 至 ${report.filters.end_date}（展示周 ${report.filters.focus_week_start}）。`;
    const source = report.filters.source ? sourceOptionLabel(report.filters.source) : "全部来源";
    $("#filter-summary").textContent = `${report.filters.start_date} 至 ${report.filters.end_date} · ${source}`;
    renderPriority(report);
    renderAnomalies(report);
    renderOrders(report);
    renderPurchasers(report);
    renderSummary(report);
  }

  function renderPriority(report) {
    const orders = report.orders || [];
    const active = orders.filter((o) => !o.voided);
    const pending = active.filter((o) => o.review_status !== "reviewed");
    const returned = active.filter((o) => ["returned", "responded", "needs_rereview"].includes(o.review_status)).length;
    const s = report.summary;
    $("#priority-pending-value").textContent = String(pending.length);
    $("#priority-pending-foot").textContent = returned > 0 ? `其中退回/待复核 ${returned} 张` : "未核对、退回或需重核";
    $("#priority-unreceived-value").textContent = String(unreceivedUserCount(s));
  }

  function renderSummary(report) {
    const s = report.summary;
    const visibleAnomalyCount = visibleAnomalies(report.anomalies).length;
    const cards = [
      { key: "active_order_count", label: "有效单据", value: s.active_order_count, foot: `作废 ${s.voided_order_count} 张 · 明细 ${s.line_count} 行`, tone: "" },
      { key: "subtotal_total", label: "应计合计（元）", value: s.subtotal_total, foot: "逐项四舍五入到分", tone: "" },
      { key: "paid_total", label: "实付（元）", value: s.paid_total, foot: "整单只计一次", tone: "" },
      { key: "anomaly_count", label: "异常/提示", value: visibleAnomalyCount, foot: `缺项 ${s.missing_count} 项`, tone: visibleAnomalyCount > 0 ? "warn" : "" },
      { key: "unreceived_count", label: "未收到资料（人）", value: unreceivedUserCount(s), foot: "按人周去重 · 不代表零采购", tone: unreceivedUserCount(s) > 0 ? "alert" : "" },
    ];
    $("#summary-cards").innerHTML = cards.map((c) => `
      <div class="summary-card ${c.tone}" data-testid="summary-${c.key}">
        <div class="label">${esc(c.label)}</div>
        <div class="value">${esc(c.value)}</div>
        <div class="foot">${esc(c.foot)}</div>
      </div>`).join("");
  }

  function renderPurchasers(report) {
    const all = report.purchasers || [];
    // 整周收件状态以后端 status 为准；received_in_scope 只表示当前日期/来源范围命中数，
    // 不得把“范围无命中”误判为“整周未交”。
    const unreceived = all.filter(purchaserIsUnreceived);
    const received = all.filter((p) => !purchaserIsUnreceived(p));
    const unWrap = $("#purchasers-unreceived-wrap");
    const listWrap = $("#purchasers-list-wrap");
    unWrap.hidden = unreceived.length === 0;
    listWrap.hidden = all.length > 0 && received.length === 0;
    const card = (p) => {
      const tone = STATUS_TONE[p.status] ?? "";
      const shortLabel = CONFIRM_STATUS_LABELS[p.status] || p.status_label || p.status;
      const missing = p.missing_items || [];
      const isUnreceived = purchaserIsUnreceived(p);
      let statusText = shortLabel;
      if (p.status === "confirmed") {
        statusText = missing.length ? `已确认 · 缺 ${missing.length} 项` : "已确认";
      }
      const missingHtml = missing.length
        ? `<details class="missing-details"><summary>查看缺项（${missing.length} 项）</summary><ul>${missing.slice(0, 20).map((m) => `<li>${esc(humanizeText(m))}</li>`).join("")}${missing.length > 20 ? `<li>…共 ${missing.length} 项，完整清单见封账前检查</li>` : ""}</ul></details>`
        : (isUnreceived ? "" : `<div class="p-meta">无缺项</div>`);
      const scopeNote = p.scope_message ? `<div class="p-note">${esc(p.scope_message)}</div>` : "";
      const weekList = (p.weeks || []);
      const weeksHtml = weekList.length > 1
        ? `<ul class="p-weeks">${weekList.map((w) => {
            const wLabel = CONFIRM_STATUS_LABELS[w.status] || w.status_label || w.status;
            const wTone = STATUS_TONE[w.status] ?? "";
            const wUnreceived = w.status === "not_received";
            return `<li class="p-week ${wUnreceived ? "unreceived" : ""}">
              <span class="p-week-range">${esc(w.week_start)} 至 ${esc(w.week_end)}</span>
              ${pill(wLabel, wTone)}
            </li>`;
          }).join("")}</ul>`
        : "";
      const meta = isUnreceived
        ? `<div class="p-note">未收到资料，不代表零采购</div>`
        : `<div class="p-meta">范围单据 ${p.order_count} 张 · 确认 ${p.confirmation_count} 次${p.last_confirmed_at ? ` · 最近确认 ${esc(fmtShortBeijing(p.last_confirmed_at))}` : ""}</div>`;
      return `
        <div class="purchaser-card ${isUnreceived ? "unreceived" : ""}" data-testid="purchaser-${esc(p.username)}">
          <span class="p-name">${esc(p.display_name)}<small>${esc(p.username)}</small></span>
          <div class="p-status">${pill(statusText, tone)}</div>
          ${meta}
          ${scopeNote}
          ${weeksHtml}
          ${missingHtml}
        </div>`;
    };
    if (!all.length) {
      $("#purchasers-list").innerHTML = `<p class="muted">暂无采购人周确认信息。</p>`;
      $("#purchasers-unreceived").innerHTML = "";
      return;
    }
    $("#purchasers-unreceived").innerHTML = unreceived.length
      ? unreceived.map(card).join("")
      : `<p class="muted">所选范围内所有采购人各周均已收到资料。</p>`;
    $("#purchasers-list").innerHTML = received.length
      ? received.map(card).join("")
      : `<p class="muted">所选范围内暂无已收到资料的采购人。</p>`;
  }

  function renderAnomalies(report) {
    const listEl = $("#anomaly-list");
    if (!listEl) return;
    const counts = report.summary.anomaly_counts || {};
    const all = visibleAnomalies(report.anomalies);
    $("#anomaly-total").textContent = String(all.length);
    $("#anomaly-total").className = `count-badge${all.length === 0 ? " zero" : ""}`;
    const types = Object.keys(counts).filter((type) => !FINANCE_ONLY_ANOMALY_TYPES.has(type));
    const allChip = `<button type="button" class="chip ${state.issueFilter === "" ? "active" : ""}" data-issue="">全部 ${all.length}</button>`;
    const chips = types.map((type) => {
      const label = (all.find((a) => a.type === type) || {}).label || type;
      return `<button type="button" class="chip ${state.issueFilter === type ? "active" : ""}" data-issue="${esc(type)}">${esc(label)} ${counts[type]}</button>`;
    }).join("");
    $("#anomaly-chips").innerHTML = allChip + chips;
    $$("#anomaly-chips .chip").forEach((btn) => {
      btn.addEventListener("click", () => {
        state.issueFilter = btn.dataset.issue || "";
        state.anomalyExpanded = false;
        renderAnomalies(state.report);
        renderOrders(state.report);
      });
    });
    const filtered = all.filter((a) => !state.issueFilter || a.type === state.issueFilter);
    if (!filtered.length) {
      listEl.innerHTML = `<p class="muted">当前筛选下没有异常记录。</p>`;
      $("#anomaly-more").hidden = true;
      return;
    }
    const limit = 6;
    const shown = state.anomalyExpanded ? filtered : filtered.slice(0, limit);
    listEl.innerHTML = shown.map((a) => {
      const tone = a.priority <= 2 ? "red" : a.priority <= 6 ? "amber" : "gray";
      const orderNo = a.order_no || "";
      const ident = orderNo
        ? `<button type="button" class="order-link" data-open-order="${esc(orderNo)}">${esc(orderNo)}</button>`
        : `<span class="order-no">${esc(a.purchaser || "")}</span>`;
      const iconId = /photo|receipt/.test(a.type)
        ? (/receipt/.test(a.type) ? "camera" : "photos")
        : /reweigh|mismatch|scale/.test(a.type)
          ? "scale"
          : /unreceived|upload/.test(a.type)
            ? "upload"
            : /unconfirmed|pending/.test(a.type)
              ? "pending"
              : /return|review|rereview/.test(a.type)
                ? "retry"
                : /void|close/.test(a.type)
                  ? "close"
                  : "warning";
      return `
        <div class="anomaly-item type-${esc(a.type)}" data-testid="anomaly-item" data-anomaly-type="${esc(a.type)}">
          <span class="icon-tile ${tone}" aria-hidden="true"><svg class="icon"><use href="/admin-assets/icons.svg#${iconId}"></use></svg></span>
          <div class="a-main">
            <div class="a-head">${pill(a.label, tone)}${ident}</div>
            <div class="detail">${esc(humanizeText(a.detail))}</div>
          </div>
          <div class="a-action">${orderNo ? `<button type="button" class="secondary small" data-open-order="${esc(orderNo)}" data-testid="view-compare-${esc(orderNo)}">查看对照</button>` : ""}</div>
        </div>`;
    }).join("");
    $$("#anomaly-list [data-open-order]").forEach((btn) => {
      btn.addEventListener("click", () => openOrder(btn.dataset.openOrder));
    });
    const more = $("#anomaly-more");
    more.hidden = filtered.length <= limit;
    if (!more.hidden) {
      more.textContent = state.anomalyExpanded ? `收起（仅显示前 ${limit} 条）` : `展开全部 ${filtered.length} 条`;
    }
  }

  function renderOrders(report) {
    const orders = (report.orders || []).filter((o) => !state.issueFilter || (o.anomaly_types || []).includes(state.issueFilter));
    state.filteredOrders = orders;
    const tbody = $("#orders-tbody");
    const mobile = $("#orders-mobile");
    const expandBtn = $("#orders-expand");
    if (!orders.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="muted">当前筛选下没有采购单。</td></tr>`;
      mobile.innerHTML = `<p class="muted">当前筛选下没有采购单。</p>`;
      if (expandBtn) expandBtn.hidden = true;
      return;
    }
    const visible = orders.slice(0, state.orderLimit);
    const issueTags = (o) => {
      const anomalies = visibleAnomalies(o.anomalies);
      const seen = new Set();
      return anomalies.filter((a) => {
        if (seen.has(a.type)) return false;
        seen.add(a.type);
        return true;
      }).map((a) => `<span class="pill ${a.priority <= 2 ? "red" : a.priority <= 6 ? "amber" : "gray"}">${esc(a.label)}</span>`).join(" ");
    };
    tbody.innerHTML = visible.map((o) => `
      <tr class="${o.voided ? "voided-row" : ""}" data-testid="order-row-${esc(o.order_no)}" data-order-no="${esc(o.order_no)}">
        <td><div class="order-no">${esc(o.order_no)}</div>${o.voided ? pill("已作废", "red") : ""}</td>
        <td><div>${esc(o.purchaser_display || o.purchaser)}</div><div class="muted">${esc(o.merchant || "")}${o.merchant && o.source ? " · " : ""}${esc(sourceDisplayLabel(o.source))}</div></td>
        <td class="amount">${esc(fmtDateTime(o.purchased_at_beijing || o.purchased_at))}</td>
        <td class="amount"><strong>${esc(money(o.paid))}</strong></td>
        <td>${visibleReviewPill(o.review_status, o.review_status_label)}</td>
        <td><div class="issue-tags">${issueTags(o) || '<span class="muted">无</span>'}</div></td>
      </tr>`).join("");
    $$("#orders-tbody tr[data-order-no]").forEach((tr) => {
      tr.addEventListener("click", () => openOrder(tr.dataset.orderNo));
    });
    mobile.innerHTML = visible.map((o) => `
      <article class="order-mobile-card" data-testid="order-card-${esc(o.order_no)}" data-order-no="${esc(o.order_no)}">
        <div class="head">
          <div class="order-no">${esc(o.order_no)}</div>
          <div>${o.voided ? pill("已作废", "red") : visibleReviewPill(o.review_status, o.review_status_label)}</div>
        </div>
        <div class="muted">${esc(o.purchaser_display || o.purchaser)} · ${esc(o.merchant || "")} · ${esc(fmtDateTime(o.purchased_at_beijing || o.purchased_at))}</div>
        <div class="grid">
          <div class="line"><span>应计 / 实付（元）</span><b>${esc(money(o.subtotal_total))} / ${esc(money(o.paid))}</b></div>
        </div>
        <div class="issue-tags" style="margin-top:8px">${issueTags(o) || '<span class="muted">无</span>'}</div>
      </article>`).join("");
    $$("#orders-mobile [data-order-no]").forEach((card) => {
      card.addEventListener("click", () => openOrder(card.dataset.orderNo));
    });
    if (expandBtn) {
      if (orders.length > state.orderLimit) {
        expandBtn.hidden = false;
        expandBtn.textContent = `展开全部 ${orders.length} 单（当前显示 ${state.orderLimit} 单）`;
      } else {
        expandBtn.hidden = true;
      }
    }
  }

  function revokeObjectUrls() {
    for (const url of state.objectUrls) {
      try { URL.revokeObjectURL(url); } catch (_) { /* ignore */ }
    }
    state.objectUrls = [];
  }

  function closeDrawer() {
    const wasOpen = !$("#order-drawer").hidden;
    $("#order-drawer").hidden = true;
    $("#drawer-backdrop").hidden = true;
    $("#drawer-content").innerHTML = "";
    state.currentOrderNo = null;
    state.currentDetail = null;
    document.body.style.overflow = "";
    revokeObjectUrls();
    if (wasOpen) {
      const y = state.savedScrollY;
      requestAnimationFrame(() => window.scrollTo(0, y));
    }
  }

  function openDrawerShell(orderNo) {
    state.currentOrderNo = orderNo;
    $("#drawer-title").textContent = `采购单详情 · ${orderNo}`;
    document.body.style.overflow = "hidden";
    $("#order-drawer").hidden = false;
    $("#drawer-backdrop").hidden = false;
    $("#drawer-content").innerHTML = `<p class="muted">正在加载详情…</p>`;
  }

  async function openOrder(orderNo) {
    if ($("#order-drawer").hidden) state.savedScrollY = window.scrollY;
    openDrawerShell(orderNo);
    try {
      const detail = await apiFetch(`/api/v1/admin/orders/${encodeURIComponent(orderNo)}/detail`);
      if (state.currentOrderNo !== orderNo) return;
      state.currentDetail = detail;
      renderDetail(detail);
    } catch (err) {
      $("#drawer-content").innerHTML = `<div class="feedback err">${esc(err.message)}</div>`;
    }
  }

  async function reloadCurrentOrder() {
    const orderNo = state.currentOrderNo;
    if (!orderNo) return;
    const detail = await apiFetch(`/api/v1/admin/orders/${encodeURIComponent(orderNo)}/detail`);
    if (state.currentOrderNo !== orderNo) return;
    state.currentDetail = detail;
    renderDetail(detail);
    reloadBackground();
  }

  function diffListText(diff) {
    if (!Array.isArray(diff) || !diff.length) return "";
    return diff.map((item) => {
      if (!item || typeof item !== "object") return "";
      const field = item.field === "qty" ? "数量" : item.field === "price" ? "单价" : (CHANGE_FIELD_LABELS[item.field] || "字段");
      if (item.field === "purchased_at") {
        return `采购时间 ${beijingDisplay(item.before)} → ${beijingDisplay(item.after)}`;
      }
      return `第${item.line_no}行 ${field} ${item.before} → ${item.after}`;
    }).filter(Boolean).join("；");
  }

  function changesSummary(details) {
    if (!details || typeof details !== "object") return "";
    if (Array.isArray(details.diff) && details.diff.length) {
      return diffListText(details.diff);
    }
    const changes = details.changes;
    if (!changes || typeof changes !== "object") return "";
    const parts = [];
    for (const [key, val] of Object.entries(changes)) {
      if (key === "lines" && Array.isArray(val)) {
        for (const line of val) {
          if (!line || typeof line !== "object") continue;
          const bits = [];
          if (line.qty != null) bits.push(`采购数量改为 ${line.qty}`);
          if (line.price != null) bits.push(`单价改为 ${line.price} 元`);
          if (bits.length) parts.push(`第${line.line_no}行 ${bits.join("、")}`);
        }
      } else if (CHANGE_FIELD_LABELS[key]) {
        const shown = key === "purchased_at" ? beijingDisplay(val) : val;
        parts.push(`${CHANGE_FIELD_LABELS[key]}改为「${shown}」`);
      }
    }
    return parts.join("；");
  }

  function renderCorrectionRequests(review) {
    const requests = review.correction_requests || [];
    if (!requests.length) return `<p class="muted">暂无采购人更正申请。</p>`;
    return requests.slice().reverse().map((req) => {
      const tone = req.status === "approved" ? "" : req.status === "rejected" ? "red" : "amber";
      let diffHtml = "";
      if (Array.isArray(req.diff) && req.diff.length) {
        diffHtml = `<ul class="c-diff">${req.diff.map((item) => item.field === "purchased_at"
          ? `<li data-testid="correction-diff-purchased-at">采购时间：<strong>${esc(beijingDisplay(item.before))}</strong> → <strong>${esc(beijingDisplay(item.after))}</strong><br><span class="muted">${esc(item.before || "")} → ${esc(item.after || "")}</span></li>`
          : `<li>第${esc(item.line_no)}行 ${item.field === "qty" ? "数量" : "单价"}：<strong>${esc(item.before)}</strong> → <strong>${esc(item.after)}</strong></li>`).join("")}</ul>`;
      } else if (req.changes && Array.isArray(req.changes.lines)) {
        diffHtml = `<ul class="c-diff">${req.changes.lines.map((line) => `<li>第${esc(line.line_no)}行：${line.qty != null ? `数量改为 ${esc(line.qty)} ` : ""}${line.price != null ? `单价改为 ${esc(line.price)} 元` : ""}</li>`).join("")}</ul>`;
      } else if (req.changes && req.changes.purchased_at) {
        diffHtml = `<ul class="c-diff"><li data-testid="correction-diff-purchased-at">采购时间改为：<strong>${esc(beijingDisplay(req.changes.purchased_at))}</strong></li></ul>`;
      }
      const snap = req.snapshot || {};
      const snapTime = snap.purchased_at_beijing ? `<div class="muted">申请前生效采购时间：${esc(beijingDisplay(snap.purchased_at_beijing))}</div>` : "";
      const isTimeOnly = !!(req.changes && req.changes.purchased_at && !(req.changes.lines || []).length);
      const decision = req.status === "pending" ? "" : `
        <div class="c-reason"><strong>复核结论：</strong>${esc(req.status_label)}；经办 ${esc(req.decided_by || "—")}；时间 ${esc(fmtDateTime(req.decided_at_beijing))}<br>原因：${esc(req.decision_reason || "—")}；依据：${esc(req.decision_basis || "—")}</div>`;
      const actions = req.status === "pending" ? `
        <div class="c-reason">
          <label>复核原因（通过或驳回必填）
            <textarea class="req-reason" data-testid="correction-reason" placeholder="如：核对原始小票后确认单价录错"></textarea>
          </label>
          <label>复核依据（必填）
            <input class="req-basis" data-testid="correction-basis" placeholder="如：012 更正复核 / 原始小票">
          </label>
          <div class="c-actions">
            <button type="button" class="primary small req-approve" data-request-id="${esc(req.event_id)}" data-testid="correction-approve">通过并追加更正版本</button>
            <button type="button" class="danger small req-reject" data-request-id="${esc(req.event_id)}" data-testid="correction-reject">驳回申请</button>
          </div>
          <div class="feedback req-feedback"></div>
        </div>` : "";
      return `
        <div class="correction-box ${esc(req.status)}" data-testid="correction-request-${esc(req.event_id)}">
          <div class="c-head">
            <strong>第 ${esc(req.version)} 版申请</strong>${pill(req.status_label, tone)}
            <span class="muted">${esc(req.actor)} · ${esc(fmtDateTime(req.created_at_beijing || req.created_at))}</span>
          </div>
          ${diffHtml}
          <div><strong>申请原因：</strong>${esc(req.reason)}</div>
          <div class="c-reason"><strong>申请依据：</strong>${esc(req.basis || "—")}</div>
          ${snapTime}
          <div class="muted">申请前应计合计：${esc(money(snap.subtotal_total))} 元；${isTimeOnly ? "原采购时间、原图、付款与历史流水均保留；通过后按新采购时间自动归属自然周与月份，并重算受影响的待核状态、周确认与汇总。" : "原行数量、单价、复称历史与照片均保留，通过后按新数量重算应计并重新比较复称；所属周需重新确认。"}</div>
          ${decision}
          ${actions}
        </div>`;
    }).join("");
  }

  function renderDetail(d) {
    revokeObjectUrls();
    const od = d.order_detail || {};
    const eff = d.effective_order || {};
    const finance = d.finance || {};
    const review = d.review || {};
    const items = eff.items || od.items || [];
    const reweighItems = (d.reweighs || {}).items || [];
    const reweighByLine = {};
    for (const item of reweighItems) reweighByLine[item.line_no] = item;
    const reviewHistory = (review.review_history || []).slice().reverse();
    const latestNote = review.latest_note || "";
    const cases = d.cases || d.conflict_cases || [];

    const compareRows = items.map((item, idx) => {
      const lineNo = idx + 1;
      const rw = reweighByLine[lineNo] || {};
      const corrected = item.corrected_qty === true || item.corrected_price === true;
      const correctedNote = corrected
        ? `<div class="muted">更正前：${esc(item.original_qty ?? item.qty)} ${esc(item.unit)} × ${esc(item.original_price ?? item.price)} 元</div>`
        : "";
      const rwText = rw.current_version
        ? `${esc(rw.current_received)} ${esc(rw.current_received_unit || item.unit)}`
        : "未复称";
      const diffText = rw.difference != null ? `${esc(rw.difference)} ${esc(rw.difference_unit || item.unit)}` : "—";
      const rwTone = rw.status === "matched" ? "" : rw.status === "short" ? "red" : rw.status === "over" ? "amber" : "gray";
      return `<tr>
        <td><strong>${esc(item.name)}</strong><div class="muted">采购 ${esc(item.qty)} ${esc(item.unit)} × ${esc(item.price)} 元 = ${esc(item.subtotal)} 元</div>${correctedNote}</td>
        <td class="amount">${rwText}</td>
        <td class="amount">${diffText}</td>
        <td>${pill(rw.status_label || "未复称", rwTone)}</td>
      </tr>`;
    }).join("");

    const historyLines = reweighItems.map((item) => {
      if (!item.history || !item.history.length) return "";
      const events = item.history.map((ev) =>
        `第${ev.version}版 ${esc(ev.received)} ${esc(ev.received_unit)} · ${esc(ev.status_label)} · ${esc(ev.operator || "")} · ${esc(fmtDateTime(ev.weighed_at))}${ev.reason ? ` · 原因：${esc(ev.reason)}` : ""}`
      ).join("<br>");
      return `<li><strong>第${item.line_no}行「${esc(item.name)}」</strong>：${events}</li>`;
    }).join("");

    const photoTiles = [];
    for (const p of (d.photos || [])) {
      for (const variant of ["original", "watermarked"]) {
        const url = variant === "original" ? p.original_url : p.watermarked_url;
        const label = variant === "original" ? "原图" : "水印图";
        const scope = p.line_no != null ? `第${p.line_no}行` : "订单级";
        const version = p.reweigh_version != null ? `第${p.reweigh_version}版` : "";
        const category = PHOTO_CATEGORY_LABELS[p.category] || "佐证照片";
        const source = PHOTO_SOURCE_LABELS[p.source] || "本机";
        photoTiles.push(`
          <div class="photo-card" data-testid="photo-${esc(p.photo_id)}-${variant}">
            <img data-auth-src="${esc(url)}" alt="${esc(category + " " + label + " " + scope)}" loading="lazy">
            <div class="cap">${esc(category)} · ${esc(label)} · ${esc(scope)}${esc(version)} · ${esc(source)}<br>${esc(fmtDateTime(p.taken_at))}</div>
          </div>`);
      }
    }

    const detailAnomalies = visibleAnomalies(d.anomalies);
    const anomaliesHtml = detailAnomalies.length
      ? `<div class="quick-anomalies" data-testid="detail-anomalies"><strong>当前异常/提示（${detailAnomalies.length} 条）</strong><ul>${detailAnomalies.map((a) => `<li><strong>${esc(a.label)}</strong>：${esc(humanizeText(a.detail))}</li>`).join("")}</ul></div>`
      : `<p class="muted" style="margin-top:8px">当前没有异常/提示。</p>`;

    const subtotalEff = money(eff.subtotal_total ?? od.subtotal_total);
    const origSubtotal = money(d.original_subtotal_total ?? od.subtotal_total);
    const subtotalNote = (origSubtotal && origSubtotal !== subtotalEff)
      ? `（原单 ${origSubtotal} 元，已按更正版本重算）`
      : "";
    const correctionStatusLabel = review.correction_status_label || "无更正申请（原单值）";
    const correctionTone = review.correction_status === "approved" ? "blue" : review.correction_status === "pending" ? "amber" : review.correction_status === "rejected" ? "red" : "gray";
    const effectiveVersionLabel = eff.effective_version_label || (Number(d.effective_version || 0) > 0 ? `更正生效版本（复核事件第 ${d.effective_version} 版）` : "原单生效（尚未有更正版本）");
    const latestCorrection = eff.latest_correction || null;
    const latestCorrectionText = latestCorrection
      ? `；最近变更：${latestCorrection.actor || "—"} · ${fmtDateTime(latestCorrection.created_at_beijing || latestCorrection.created_at)} · 原因：${latestCorrection.reason || "—"} · 依据：${latestCorrection.basis || "—"}`
      : "";
    const paid = money(finance.paid ?? od.paid);
    const confirmLabel = CONFIRM_STATUS_LABELS[d.confirmation_status] || d.confirmation_status || "—";
    const confirmMeta = d.confirmation
      ? `${confirmLabel}（所属周 ${esc(d.confirmation.week_start || "")} 至 ${esc(d.confirmation.week_end || "")}）`
      : esc(confirmLabel);

    const basic = `
      <div class="kv">
        <div><span class="k">单据状态</span><span class="v">${d.voided ? "已作废（原件保留）" : "有效"}</span></div>
        <div><span class="k">采购人</span><span class="v">${esc(d.purchaser_display || od.purchaser)}（${esc(d.owner_username || "未归属")}）</span></div>
        <div><span class="k">来源</span><span class="v">${esc(sourceDisplayLabel(od.source))}</span></div>
        <div><span class="k">采购时间（北京时间，生效值）</span><span class="v" data-testid="detail-effective-purchased-at">${esc(fmtDateTime(d.purchased_at_beijing || d.purchased_at))}${d.purchased_at_changed || (od.purchased_at && eff.original_purchased_at && od.purchased_at !== eff.purchased_at) ? `<br><span class="muted">原值：${esc(fmtDateTime(d.original_purchased_at_beijing || od.purchased_at))}（原图时间不改）</span>` : ""}</span></div>
        <div><span class="k">服务器接收时间（北京时间）</span><span class="v">${esc(fmtDateTime(d.server_received_at_beijing || d.server_received_at))}</span></div>
        <div><span class="k">商户原值 / 生效值</span><span class="v">${esc(od.merchant)}${eff.merchant && eff.merchant !== od.merchant ? ` → ${esc(eff.merchant)}` : ""}</span></div>
        <div><span class="k">应计合计</span><span class="v">${esc(subtotalEff)} 元 ${esc(subtotalNote)}</span></div>
        <div><span class="k">实付</span><span class="v">${esc(paid)} 元</span></div>
        <div><span class="k">差额说明</span><span class="v">${esc(od.difference_reason || eff.difference_reason || "无")}</span></div>
        <div><span class="k">所属周确认</span><span class="v">${confirmMeta}</span></div>
        <div><span class="k">当前生效版本</span><span class="v" data-testid="effective-version-label">${esc(effectiveVersionLabel)}；应计 ${esc(subtotalEff)} 元（原单 ${esc(origSubtotal)} 元）</span></div>
        <div><span class="k">更正状态</span><span class="v">${pill(correctionStatusLabel, correctionTone)}</span></div>
        <div><span class="k">变更原因与依据</span><span class="v">${latestCorrection ? `原因：${esc(latestCorrection.reason || "—")}；依据：${esc(latestCorrection.basis || "—")}；经办：${esc(latestCorrection.actor || "—")}；时间：${esc(fmtDateTime(latestCorrection.created_at_beijing || latestCorrection.created_at))}` : "无（原单值；待审申请不提前改数，驳回保留原值）"}</span></div>
        ${FINANCE_ONLY_REVIEW_STATUS.has(review.status) ? "" : `<div><span class="k">复核状态</span><span class="v">${esc(d.review_status_label || review.status_label || "")}</span></div>`}
        <div><span class="k">核对方式</span><span class="v">${esc(d.review_method_label || review.review_method_label || "")}</span></div>
      </div>`;

    const historyHtml = reviewHistory.length
      ? `<ul class="history-list">${reviewHistory.map((ev) => {
          const detailText = changesSummary(ev.details);
          return `
          <li>
            <strong>v${esc(ev.version)} ${esc(ev.action_label || ACTION_LABELS[ev.action] || "记录")}</strong> · ${esc(ev.actor)}（${esc(ev.role === "admin" ? "管理员" : "采购人")}）· ${esc(fmtDateTime(ev.created_at_beijing || ev.created_at))}
            ${ev.review_method ? ` · 方式：${esc(ev.review_method_label || REVIEW_METHOD_LABELS[ev.review_method] || ev.review_method)}` : ""}
            ${ev.note ? `<br>说明：${esc(ev.note)}` : ""}
            ${ev.reason ? `<br>原因：${esc(ev.reason)}` : ""}
            ${ev.basis ? `<br>依据：${esc(ev.basis)}` : ""}
            ${detailText ? `<br>更正内容：${esc(detailText)}` : ""}
          </li>`;
        }).join("")}</ul>`
      : `<p class="muted">暂无复核记录；当前默认为采购人自报复称，没有管理员核对效力。</p>`;

    const caseHtml = cases.length ? cases.map((c) => `
      <div class="case-box" data-testid="case-${esc(c.case_id)}">
        <strong>${esc(c.case_type === "conflict" ? "同号冲突" : c.case_type === "legacy_reimbursement" ? "旧单事项" : "追溯事项")} · ${esc(c.status === "resolved" ? "已处理" : "待处理")}</strong> · 单据 ${esc(c.order_no)}<br>
        ${esc(c.summary)}<br>
        <span class="muted">事项编号：${esc(c.case_id)} · 提交实付：${esc(c.details?.submitted?.paid ?? "—")} · 创建：${esc(fmtDateTime(c.created_at))}</span>
        ${c.status === "resolved" ? `<div>已处理：${esc(c.resolution_action)}；经办 ${esc(c.resolved_by)}；原因 ${esc(c.resolution_reason)}；依据 ${esc(c.resolution_basis)}</div>` : `
          <div class="form-grid" style="margin-top:8px">
            <label>处理动作<input class="case-action" value="keep_server_reject_submitted"></label>
            <label>原因<input class="case-reason" placeholder="如：与已保存原单不一致，保留原单"></label>
            <label class="full">依据<input class="case-basis" placeholder="如：012 冲突追溯"></label>
          </div>
          <div class="inline-actions"><button type="button" class="primary small case-resolve-btn" data-case-id="${esc(c.case_id)}" data-testid="case-resolve">处理冲突事项</button></div>`}
        <div class="feedback case-feedback"></div>
      </div>`).join("") : "";

    const requestsHtml = renderCorrectionRequests(review);

    $("#drawer-content").innerHTML = `
      <section class="detail-block compare-block" data-testid="detail-compare">
        <div class="compare-head">
          <h3>现场对照</h3>
          ${d.voided ? pill("已作废", "red") : visibleReviewPill(review.status, d.review_status_label || review.status_label || "")}
          ${pill(d.review_method_label || review.review_method_label || "采购人自报", (review.review_method || d.review_method) === "self_report" ? "gray" : "blue")}
          ${pill(correctionStatusLabel, correctionTone)}
        </div>
        <p class="compare-hint" data-testid="effective-version-banner"><strong>当前生效版本：${esc(effectiveVersionLabel)}</strong> · 应计 ${esc(subtotalEff)} 元（原单 ${esc(origSubtotal)} 元）${esc(latestCorrectionText)}</p>
        <p class="compare-hint">采购数、最新复称数、差异和凭证缩略图并列；复称差异不改变实际付款金额。</p>
        <div class="table-wrap" style="display:block;overflow-x:auto">
          <table class="compare-table">
            <thead><tr><th>品名 / 采购数</th><th class="amount">最新复称</th><th class="amount">差异</th><th>状态</th></tr></thead>
            <tbody>${compareRows || '<tr><td colspan="4" class="muted">无采购明细。</td></tr>'}</tbody>
          </table>
        </div>
        <div class="compare-total">
          <span>应计合计 <strong>${esc(subtotalEff)} 元</strong>${subtotalNote ? `<span class="muted">${esc(subtotalNote)}</span>` : ""}</span>
          <span>实付 <strong>${esc(paid)} 元</strong></span>
        </div>
        <h3 style="margin-top:10px">凭证缩略图（原图 / 水印图，点开看大图）</h3>
        ${photoTiles.length ? `<div class="photo-grid" data-testid="photo-grid">${photoTiles.join("")}</div>` : `<p class="muted">暂无佐证照片。</p>`}
        ${anomaliesHtml}
        <h3 style="margin-top:12px">复称历史</h3>
        ${historyLines ? `<ul class="history-list">${historyLines}</ul>` : `<p class="muted">暂无复称历史。</p>`}
      </section>

      <section class="detail-block" data-testid="review-section">
        <h3>复核与补证
          <span class="review-status">${visibleReviewPill(review.status, review.status_label || d.review_status_label)}
          ${pill(review.review_method_label || d.review_method_label || "采购人自报", (review.review_method || d.review_method) === "self_report" ? "gray" : "blue")}</span>
        </h3>
        <div class="muted">三类严格区分：采购人自报复称（无核对效力）、资料核对、本人现场抽查。已核对后内容变化会自动变为“需重新核对”。</div>
        ${latestNote ? `<p><strong>最新复核意见：</strong>${esc(latestNote)}</p>` : ""}
        ${historyHtml}

        <h3 style="margin-top:12px">采购人更正申请与复核</h3>
        ${requestsHtml}

        <div class="review-split" data-testid="review-methods">
          <div class="review-method-card">
            <h4>资料核对</h4>
            <p>核对小票、付款截图、复称记录与流水等书面资料，不代替现场抽查。</p>
            <label>复核意见（可选）
              <textarea id="review-accept-note" data-testid="review-accept-note" placeholder="如：补件齐全、金额一致"></textarea>
            </label>
            <label>复核依据（通过必填）
              <input id="review-accept-basis" data-testid="review-basis" placeholder="如：012 资料核对">
            </label>
            <button type="button" class="primary small" id="review-accept-doc" data-testid="review-accept-doc">资料核对通过</button>
          </div>
          <div class="review-method-card">
            <h4>本人现场抽查</h4>
            <p>管理员本人到现场抽查实物、秤面或凭证后单独留痕。</p>
            <label>抽查说明（可选）
              <textarea id="review-onsite-note" data-testid="review-onsite-note" placeholder="如：现场查看秤面读数一致"></textarea>
            </label>
            <label>抽查依据（通过必填）
              <input id="review-onsite-basis" data-testid="review-onsite-basis" placeholder="如：012 本人现场抽查">
            </label>
            <button type="button" class="primary small" id="review-accept-onsite" data-testid="review-accept-onsite">本人现场抽查通过</button>
          </div>
        </div>

        <div class="form-grid" style="margin-top:12px">
          <label class="full">退回补证问题说明
            <textarea id="review-return-note" data-testid="review-return-note" placeholder="说明需补充的资料或需回应的问题"></textarea>
          </label>
          <label>退回依据
            <input id="review-return-basis" data-testid="review-return-basis" placeholder="如：012 退回补证">
          </label>
          <div class="inline-actions" style="align-items:end"><button type="button" class="secondary small" id="review-return-submit" data-testid="review-return-submit">退回补证</button></div>
        </div>
        <div id="review-feedback" data-testid="review-feedback" class="feedback"></div>

        <details style="margin-top:12px">
          <summary style="cursor:pointer;font-weight:600;color:var(--pressed);min-height:32px">追加更正说明 / 作废单据（只追加版本，原件不可覆盖）</summary>
          <div class="form-grid" style="margin-top:8px">
            <label>更正商户<input id="corr-merchant" placeholder="仅更正说明字段，可选"></label>
            <label>更正差额说明<input id="corr-diff" placeholder="可选"></label>
            <label>更正采购时间（北京时间，可选）<input id="corr-purchased-at" type="datetime-local" data-testid="correction-purchased-at"></label>
            <label>更正原因<input id="corr-reason" placeholder="必填"></label>
            <label>更正依据<input id="corr-basis" placeholder="必填"></label>
            <div class="inline-actions full"><button type="button" class="secondary small" id="review-corr-submit" data-testid="review-correction-submit">追加更正版本</button></div>
            <hr class="section-divider full">
            <div class="full muted">作废前系统会检查已登记流水；带流水单据禁止直接作废，并显示服务端原因。</div>
            <label>作废原因<input id="void-reason" placeholder="必填"></label>
            <label>作废依据<input id="void-basis" placeholder="必填"></label>
            <div class="inline-actions full"><button type="button" class="danger small" id="review-void-submit" data-testid="review-void-submit">作废单据（保留原件）</button></div>
          </div>
          <div id="change-feedback" class="feedback"></div>
        </details>
      </section>

      <section class="detail-block" data-testid="detail-basic">
        <h3>基础信息 ${d.voided ? pill("已作废", "red") : ""}</h3>
        ${basic}
      </section>

      <section class="detail-block">
        <h3>冲突与追溯事项</h3>
        ${caseHtml || '<p class="muted">无同号冲突追溯事项。</p>'}
      </section>`;

    hydratePhotos($("#drawer-content"));
    bindDetailActions(d);
  }

  const PHOTO_CONCURRENCY = 4;

  async function loadOnePhoto(img) {
    const url = img.getAttribute("data-auth-src");
    img.alt = "照片加载中";
    try {
      const resp = await authFetch(url);
      const blob = await resp.blob();
      const objectUrl = URL.createObjectURL(blob);
      state.objectUrls.push(objectUrl);
      img.src = objectUrl;
      img.addEventListener("click", () => openLightbox(objectUrl));
    } catch (err) {
      const status = err.status;
      if (status === 401) return;
      img.alt = status === 403 ? "无权限查看该照片" : status === 404 ? "照片不存在或已被清理" : (err.message || "照片加载失败");
      img.style.opacity = "0.35";
    }
  }

  async function hydratePhotos(root) {
    const images = $$("img[data-auth-src]", root);
    for (let i = 0; i < images.length; i += PHOTO_CONCURRENCY) {
      const batch = images.slice(i, i + PHOTO_CONCURRENCY);
      await Promise.all(batch.map((img) => loadOnePhoto(img)));
    }
  }

  function openLightbox(src) {
    $("#lightbox-img").src = src;
    $("#lightbox").hidden = false;
  }

  function closeLightbox() {
    $("#lightbox").hidden = true;
    $("#lightbox-img").removeAttribute("src");
  }

  function setFeedback(selector, message, kind = "") {
    const el = $(selector);
    if (!el) return;
    el.textContent = message;
    el.className = `feedback ${kind}`;
  }

  function bindDetailActions(d) {
    const orderNo = d.order_no;
    const encoded = encodeURIComponent(orderNo);

    async function postReview(payload, feedbackSelector = "#review-feedback", successText = "", btn = null) {
      if (btn) btn.disabled = true;
      setFeedback(feedbackSelector, "提交中…");
      try {
        const result = await apiFetch(`/api/v1/admin/orders/${encoded}/review-events`, {
          method: "POST",
          body: payload,
        });
        toast(successText || `复核已保存：${result.status_label}`);
        await reloadCurrentOrder();
      } catch (err) {
        const prefix = payload.action === "admin_void" ? "作废未执行：" : "";
        setFeedback(feedbackSelector, prefix + (err.message || "提交失败"), "err");
        const el = $(feedbackSelector);
        if (el && el.scrollIntoView) el.scrollIntoView({ block: "nearest" });
      } finally {
        if (btn) btn.disabled = false;
      }
    }

    $("#review-return-submit")?.addEventListener("click", (ev) => {
      const note = $("#review-return-note").value.trim();
      const basis = $("#review-return-basis").value.trim();
      if (!note) {
        setFeedback("#review-feedback", "请填写退回补证问题说明", "err");
        return;
      }
      postReview({
        event_id: newEventId("WEB-RETURN"),
        action: "return_for_supplement",
        note,
        basis: basis || "012 退回补证",
      }, "#review-feedback", "", ev.currentTarget);
    });

    $("#review-accept-doc")?.addEventListener("click", (ev) => {
      const basis = $("#review-accept-basis").value.trim();
      const note = $("#review-accept-note").value.trim();
      if (!basis) {
        setFeedback("#review-feedback", "资料核对通过必须填写依据", "err");
        return;
      }
      postReview({
        event_id: newEventId("WEB-ACCEPT"),
        action: "admin_accept",
        review_method: "document_check",
        note,
        basis,
      }, "#review-feedback", "", ev.currentTarget);
    });

    $("#review-accept-onsite")?.addEventListener("click", (ev) => {
      const basis = $("#review-onsite-basis").value.trim();
      const note = $("#review-onsite-note").value.trim();
      if (!basis) {
        setFeedback("#review-feedback", "本人现场抽查通过必须填写依据", "err");
        return;
      }
      postReview({
        event_id: newEventId("WEB-ACCEPT"),
        action: "admin_accept",
        review_method: "onsite_check",
        note,
        basis,
      }, "#review-feedback", "", ev.currentTarget);
    });

    $$(".req-approve", $("#drawer-content")).forEach((btn) => {
      btn.addEventListener("click", async () => {
        const box = btn.closest(".correction-box");
        const requestId = btn.dataset.requestId;
        const reason = $(".req-reason", box).value.trim();
        const basis = $(".req-basis", box).value.trim();
        const fb = $(".req-feedback", box);
        if (!reason || !basis) {
          fb.textContent = "通过更正申请必须填写复核原因和依据";
          fb.className = "feedback req-feedback err";
          return;
        }
        const buttons = $$("button", box);
        buttons.forEach((b) => { b.disabled = true; });
        fb.textContent = "正在追加更正版本…";
        fb.className = "feedback req-feedback";
        try {
          await apiFetch(`/api/v1/admin/orders/${encoded}/review-events`, {
            method: "POST",
            body: {
              event_id: newEventId("WEB-REQ-APPROVE"),
              action: "admin_correction",
              request_event_id: requestId,
              reason,
              basis,
            },
          });
          toast("已通过更正申请：已追加生效版本并按新日期/数量重算；受影响旧周确认失效、新周需采购人重新确认，无数据周不得确认零采购");
          await reloadCurrentOrder();
        } catch (err) {
          fb.textContent = err.message || "复核失败";
          fb.className = "feedback req-feedback err";
          buttons.forEach((b) => { b.disabled = false; });
        }
      });
    });

    $$(".req-reject", $("#drawer-content")).forEach((btn) => {
      btn.addEventListener("click", async () => {
        const box = btn.closest(".correction-box");
        const requestId = btn.dataset.requestId;
        const reason = $(".req-reason", box).value.trim();
        const basis = $(".req-basis", box).value.trim();
        const fb = $(".req-feedback", box);
        if (!reason || !basis) {
          fb.textContent = "驳回更正申请必须填写复核原因和依据";
          fb.className = "feedback req-feedback err";
          return;
        }
        const buttons = $$("button", box);
        buttons.forEach((b) => { b.disabled = true; });
        fb.textContent = "正在驳回申请…";
        fb.className = "feedback req-feedback";
        try {
          await apiFetch(`/api/v1/admin/orders/${encoded}/review-events`, {
            method: "POST",
            body: {
              event_id: newEventId("WEB-REQ-REJECT"),
              action: "admin_correction_reject",
              request_event_id: requestId,
              reason,
              basis,
            },
          });
          toast("已驳回更正申请：原有效采购时间、数量、单价与金额保持不变");
          await reloadCurrentOrder();
        } catch (err) {
          fb.textContent = err.message || "驳回失败";
          fb.className = "feedback req-feedback err";
          buttons.forEach((b) => { b.disabled = false; });
        }
      });
    });

    $("#review-corr-submit")?.addEventListener("click", (ev) => {
      const changes = {};
      const merchant = $("#corr-merchant").value.trim();
      const diff = $("#corr-diff").value.trim();
      const purchasedAt = beijingInputToIso($("#corr-purchased-at")?.value || "");
      if (merchant) changes.merchant = merchant;
      if (diff) changes.difference_reason = diff;
      if (purchasedAt) changes.purchased_at = purchasedAt;
      const reason = $("#corr-reason").value.trim();
      const basis = $("#corr-basis").value.trim();
      if (!Object.keys(changes).length || !reason || !basis) {
        setFeedback("#change-feedback", "追加更正需填写至少一个更正字段、原因和依据", "err");
        return;
      }
      postReview({
        event_id: newEventId("WEB-CORR"),
        action: "admin_correction",
        reason,
        basis,
        changes,
      }, "#change-feedback", "更正版本已追加，原单与历史保留", ev.currentTarget);
    });

    $("#review-void-submit")?.addEventListener("click", (ev) => {
      const reason = $("#void-reason").value.trim();
      const basis = $("#void-basis").value.trim();
      if (!reason || !basis) {
        setFeedback("#change-feedback", "作废必须填写原因和依据", "err");
        return;
      }
      if (!window.confirm("确认作废该采购单？原件与历史会保留，作废单不再计入有效汇总。已登记流水的单据将被拒绝作废。")) return;
      postReview({
        event_id: newEventId("WEB-VOID"),
        action: "admin_void",
        reason,
        basis,
      }, "#change-feedback", "采购单已作废，原件与历史保留", ev.currentTarget);
    });

    $$(".case-resolve-btn", $("#drawer-content")).forEach((btn) => {
      btn.addEventListener("click", async () => {
        const box = btn.closest(".case-box");
        const feedback = $(".case-feedback", box);
        const action = $(".case-action", box).value.trim();
        const reason = $(".case-reason", box).value.trim();
        const basis = $(".case-basis", box).value.trim();
        if (!action || !reason || !basis) {
          feedback.textContent = "请填写处理动作、原因和依据";
          feedback.className = "feedback err";
          return;
        }
        feedback.textContent = "提交中…";
        feedback.className = "feedback";
        try {
          await apiFetch(`/api/v1/admin/cases/${encodeURIComponent(btn.dataset.caseId)}/resolve`, {
            method: "POST",
            body: { action, reason, basis },
          });
          toast("冲突追溯事项已处理");
          await reloadCurrentOrder();
        } catch (err) {
          feedback.textContent = err.message || "处理失败";
          feedback.className = "feedback err";
        }
      });
    });
  }

  async function loadClosings() {
    const week = $("#week-start").value;
    if (!week) return;
    const data = await apiFetch(`/api/v1/admin/weekly-closings?week_start=${encodeURIComponent(week)}`);
    state.closings = data.closings || [];
    renderClosings();
  }

  function renderClosings() {
    const list = state.closings || [];
    const el = $("#closings-list");
    if (!list.length) {
      el.innerHTML = `<p class="muted">该周尚无封账版本。先完成封账前检查，再创建封账版本。</p>`;
      return;
    }
    el.innerHTML = list.map((c) => `
      <div class="closing-card" data-testid="closing-card-v${c.version}">
        <div class="head">
          <strong>第 ${c.version} 版 · ${esc(c.closing_id)}</strong>
          ${pill(c.snapshot_sha256.slice(0, 12), "gray")}
        </div>
        <div class="meta">封账时间 ${esc(fmtDateTime(c.closed_at_beijing))} · 经办 ${esc(c.closed_by)} · ${esc(c.scope_label)}</div>
        <div class="meta">有效单 ${c.summary.active_order_count} · 缺项 ${c.missing_items.length} 项 · 异常 ${c.anomaly_count} 条</div>
        ${c.note ? `<div class="meta">备注：${esc(c.note)}</div>` : ""}
        <div class="actions">
          <button type="button" class="secondary small closing-export-excel" data-closing-id="${esc(c.closing_id)}" data-testid="closing-excel-${esc(c.closing_id)}">导出封账版 Excel</button>
          <button type="button" class="secondary small closing-export-zip" data-closing-id="${esc(c.closing_id)}" data-testid="closing-zip-${esc(c.closing_id)}">导出封账版照片 ZIP</button>
        </div>
        <details>
          <summary>版本详情与校验码</summary>
          <div>快照 SHA-256：<code>${esc(c.snapshot_sha256)}</code></div>
          <div>范围：${esc(c.scope_label)}</div>
        </details>
      </div>`).join("");
    $$(".closing-export-excel", el).forEach((btn) => {
      btn.addEventListener("click", () => exportClosing(btn.dataset.closingId, "excel", btn));
    });
    $$(".closing-export-zip", el).forEach((btn) => {
      btn.addEventListener("click", () => exportClosing(btn.dataset.closingId, "photos.zip", btn));
    });
  }

  function setPrecheckFeedback(message, kind = "") {
    const el = $("#closing-feedback");
    el.textContent = message;
    el.className = "form-error";
    if (kind === "ok") el.style.color = "var(--success)";
    else el.style.color = "";
  }

  async function precheckClosing() {
    setPrecheckFeedback("");
    const week = $("#week-start").value;
    if (!week) throw new Error("请选择自然周");
    let path = `/api/v1/admin/weekly-closings/precheck?week_start=${encodeURIComponent(week)}`;
    const source = $("#source-filter").value;
    if (source) path += `&source=${encodeURIComponent(source)}`;
    const pre = await apiFetch(path);
    state.precheck = pre;
    $("#ack-issues").checked = false;
    $("#ack-unreceived").checked = false;
    renderPrecheck(pre);
    updateCloseButtonState();
  }

  function renderPrecheck(pre) {
    const parts = [];
    // D5：预检提示中不展示纯财务口径（报销/结清/余额等）；后端封账门禁与快照口径保留。
    const financeText = /报销|已报|待报|未报|结清|余额/;
    const blockers = (pre.blockers || []).filter((b) => !financeText.test(b));
    const warnings = (pre.warnings || []).filter((w) => !financeText.test(w));
    parts.push(`<div><strong>${pre.can_close ? "可以封账" : "暂不可封账"}</strong> · 所属周 ${esc(pre.week_start)} 至 ${esc(pre.week_end)} · ${esc(pre.source ? sourceOptionLabel(pre.source) : "全部来源")}</div>`);
    if (blockers.length) {
      parts.push(`<div class="blocker"><strong>阻塞项：</strong><ul>${blockers.map((b) => `<li>${esc(b)}</li>`).join("")}</ul></div>`);
    }
    if (warnings.length) {
      parts.push(`<div class="warning"><strong>需核对并确认：</strong><ul>${warnings.map((w) => `<li>${esc(w)}</li>`).join("")}</ul></div>`);
    }
    if (pre.unreceived_purchasers.length) {
      parts.push(`<div class="warning">未收到资料采购人：${pre.unreceived_purchasers.map((u) => esc(u.display_name || u.username)).join("、")}（不代表零采购）</div>`);
    }
    if (pre.required_acknowledgements.length) {
      parts.push(`<div class="muted">需勾选确认：${pre.required_acknowledgements.map((x) => x === "issues" ? "缺项/异常" : "未收资料不代表零采购").join("、")}</div>`);
    }
    $("#precheck-result").innerHTML = parts.join("");
  }

  function updateCloseButtonState() {
    const pre = state.precheck;
    if (!pre) {
      $("#close-btn").disabled = true;
      return;
    }
    const issuesOk = !pre.requires_issues_ack || $("#ack-issues").checked;
    const unreceivedOk = !pre.requires_unreceived_ack || $("#ack-unreceived").checked;
    $("#close-btn").disabled = !(pre.can_close && issuesOk && unreceivedOk);
  }

  async function createClosing() {
    const pre = state.precheck;
    if (!pre) return;
    setPrecheckFeedback("");
    const week = $("#week-start").value;
    const source = $("#source-filter").value || null;
    const btn = $("#close-btn");
    btn.disabled = true;
    try {
      const result = await apiFetch("/api/v1/admin/weekly-closings", {
        method: "POST",
        body: {
          week_start: week,
          source,
          note: $("#closing-note").value.trim(),
          acknowledge_issues: $("#ack-issues").checked,
          acknowledge_unreceived: $("#ack-unreceived").checked,
        },
      });
      setPrecheckFeedback(`封账成功：第 ${result.version} 版 ${result.closing_id}，快照 SHA-256 ${result.snapshot_sha256}`, "ok");
      toast(`封账成功：${result.closing_id}`);
      await loadClosings();
    } catch (err) {
      setPrecheckFeedback(err.message || "封账失败");
    } finally {
      updateCloseButtonState();
    }
  }

  function setExportStatus(message, isError = false) {
    const el = $("#export-status");
    el.textContent = message;
    const pending = !isError && message.startsWith("正在");
    el.className = `export-status${isError ? " error" : pending ? " loading" : ""}`;
  }

  function exportParamsFromState() {
    const range = state.exportRange || {};
    if (!isValidDateRange(range.start, range.end)) return null;
    const params = new URLSearchParams();
    params.set("start_date", range.start);
    params.set("end_date", range.end);
    if (range.source) params.set("source", range.source);
    return params;
  }

  function exportPreviewKey() {
    const r = state.exportRange || {};
    return `${r.start}|${r.end}|${r.source || ""}`;
  }

  function updateExportControls() {
    const presets = $("#export-range-presets");
    if (!presets) return;
    const range = state.exportRange || { start: "", end: "", preset: "custom" };
    $$(".preset-btn", presets).forEach((btn) => {
      const active = btn.dataset.preset === range.preset;
      btn.classList.toggle("active", active);
      btn.classList.toggle("ghost", !active);
      btn.classList.toggle("primary", active);
      btn.setAttribute("aria-pressed", active ? "true" : "false");
    });
    const valid = isValidDateRange(range.start, range.end);
    if (valid) {
      clearRangeError();
      const preview = $("#export-date-range");
      if (preview) preview.textContent = `已选：${range.start} 至 ${range.end}（含首尾，按北京时间采购日期归入）· ${range.source ? sourceOptionLabel(range.source) : "全部来源"}`;
    } else {
      const start = range.start || "";
      const end = range.end || "";
      if (start && end && start > end) {
        showRangeError("结束日期不能早于开始日期，请重新选择（保留当前输入）。");
      } else if (start || end) {
        showRangeError("请补全开始日期和结束日期（保留当前输入）。");
      } else {
        showRangeError("请选择开始日期和结束日期。");
      }
      const preview = $("#export-date-range");
      if (preview) preview.textContent = "日期范围无效时不会触发导出，修正后自动刷新预览。";
    }
    renderExportPreview();
    const canDownload = valid && state.exportPreview &&
      state.exportPreview.key === exportPreviewKey() &&
      Number(state.exportPreview.report.summary.active_order_count) > 0 && !state.exportBusy;
    $("#export-excel-btn").disabled = !canDownload;
    $("#export-zip-btn").disabled = !canDownload;
  }

  function renderExportPreview() {
    const box = $("#export-preview");
    if (!box) return;
    const range = state.exportRange || {};
    const valid = isValidDateRange(range.start, range.end);
    if (!valid) {
      box.innerHTML = `<div class="preview-head">等待有效的日期范围</div><div class="muted">开始和结束日期都有效后自动刷新材料预览，无需再点查询。</div>`;
      return;
    }
    if (!state.exportPreview || state.exportPreview.key !== exportPreviewKey()) {
      box.innerHTML = `<div class="preview-head">正在刷新材料预览…</div><div class="muted">${esc(range.start)} 至 ${esc(range.end)} · ${esc(range.source || "全部来源")}</div>`;
      return;
    }
    const report = state.exportPreview.report;
    const s = report.summary;
    const sourceLabel = range.source ? sourceOptionLabel(range.source) : "全部来源";
    const head = `当前资料 · ${esc(sourceLabel)} · ${esc(range.start)} 至 ${esc(range.end)} · 实时资料（未封账）`;
    const activeCount = Number(s.active_order_count || 0);
    if (activeCount === 0) {
      const extra = [];
      if (Number(s.voided_order_count || 0) > 0) extra.push(`另有作废 ${s.voided_order_count} 单（保留原件但不计入有效汇总）`);
      if (unreceivedUserCount(s) > 0) extra.push(`未收到资料 ${unreceivedUserCount(s)} 人（不代表零采购）`);
      const scopeMsgs = (report.purchasers || []).map((p) => p.scope_message).filter(Boolean);
      let emptyText = "所选范围没有采购单";
      if (range.source) {
        emptyText = "所选期间该来源没有采购单。";
      } else if (scopeMsgs.length) {
        emptyText = scopeMsgs.join("；");
      }
      box.innerHTML = `<div class="preview-head">${head}</div>` +
        `<div class="preview-empty" data-testid="export-preview-empty">${esc(emptyText)}</div>` +
        (extra.length ? `<div class="muted">${esc(extra.join("；"))}</div>` : "") +
        `<div class="muted">下载按钮已停用；请调整范围或来源。</div>`;
      return;
    }
    const missingItems = s.missing_items || [];
    const missingHtml = missingItems.length
      ? `<details class="preview-missing" data-testid="export-preview-missing"><summary>缺证/缺项 ${missingItems.length} 项（点开核对）</summary><ul>${missingItems.slice(0, 30).map((m) => `<li>${esc(humanizeText(m))}</li>`).join("")}${missingItems.length > 30 ? `<li>…共 ${missingItems.length} 项，完整清单见导出文件</li>` : ""}</ul></details>`
      : "";
    const unreceivedUsers = unreceivedByWeek(s);
    const unreceived = unreceivedUsers.length;
    const unreceivedWeekCount = unreceivedUsers.reduce((acc, u) => acc + u.weeks.length, 0);
    const unreceivedText = unreceived > 0
      ? `未收到资料 ${unreceived} 人 · ${unreceivedWeekCount} 人周（不代表零采购）`
      : "采购人各周资料均已收到";
    box.innerHTML = `<div class="preview-head">${head}</div>
      <div class="preview-stats" data-testid="export-preview-stats">有效 <strong>${activeCount}</strong> 单 · 实付 <strong>${esc(s.paid_total)}</strong> 元 · 照片 <strong>${esc(s.photo_count || 0)}</strong> 张 · 缺证/缺项 <strong>${esc(s.missing_count || 0)}</strong> 项</div>
      <div class="muted">含作废 ${esc(s.voided_order_count || 0)} 单（不计入有效汇总）；${esc(unreceivedText)}。</div>
      <div class="muted">目录示例：${esc(range.start)}至${esc(range.end)}/按采购月/自然周/采购日/单号/</div>
      ${missingHtml}`;
  }

  async function refreshExportPreview() {
    const seq = ++state.exportPreviewSeq;
    state.exportPreview = null;
    updateExportControls();
    const params = exportParamsFromState();
    if (!params) return;
    const key = exportPreviewKey();
    try {
      const report = await apiFetch(`/api/v1/admin/dashboard?${params.toString()}`);
      if (seq !== state.exportPreviewSeq || key !== exportPreviewKey()) return;
      state.exportPreview = { key, report };
      updateExportControls();
    } catch (err) {
      if (seq !== state.exportPreviewSeq) return;
      state.exportPreview = null;
      const box = $("#export-preview");
      if (box) {
        box.innerHTML = `<div class="preview-head">预览加载失败</div><div class="inline-error">${esc(err.message || "请稍后重试")}，可修改范围后重试。</div>`;
      }
      $("#export-excel-btn").disabled = true;
      $("#export-zip-btn").disabled = true;
    }
  }

  async function exportCurrent(kind) {
    if (state.exportBusy) return;
    const params = exportParamsFromState();
    if (!params) {
      setExportStatus("请先选择有效的开始和结束日期（开始不得晚于结束）", true);
      return;
    }
    await refreshExportPreview();
    const preview = state.exportPreview;
    if (!preview || preview.key !== exportPreviewKey()) {
      setExportStatus("材料预览尚未刷新完成，或范围/来源已变更，请稍候再试", true);
      return;
    }
    if (Number(preview.report.summary.active_order_count) === 0) {
      setExportStatus("所选范围没有采购单，下载已停用；请调整范围或来源。", true);
      return;
    }
    const range = state.exportRange;
    const btn = kind === "excel" ? $("#export-excel-btn") : $("#export-zip-btn");
    state.exportBusy = true;
    $("#export-excel-btn").disabled = true;
    $("#export-zip-btn").disabled = true;
    setExportStatus("正在生成导出文件，请勿重复点击…");
    try {
      const safeSource = (range.source ? sourceOptionLabel(range.source) : "").replace(/[\\/:*?"<>|]/g, "_");
      const base = `食堂采购账目_${range.start}_至_${range.end}${safeSource ? "_" + safeSource : ""}`;
      const fallback = kind === "excel" ? `${base}.xlsx` : `食堂采购照片_${range.start}_至_${range.end}${safeSource ? "_" + safeSource : ""}.zip`;
      const result = await downloadFrom(`/api/v1/admin/exports/${kind}?${params.toString()}`, fallback);
      setExportStatus(`已生成：${result.filename}；范围：${range.start} 至 ${range.end}；来源：${range.source ? sourceOptionLabel(range.source) : "全部来源"}；状态：${result.mode === "closed" ? "封账版" : "未封账"}；版本：${result.version || "—"}；缺项：${result.missing}${result.scope ? `；导出记录范围：${result.scope}` : ""}`);
      toast("导出文件已生成");
    } catch (err) {
      setExportStatus(`导出失败：${err.message || "未知错误"}；范围与输入已保留，可点击对应按钮重试。`, true);
    } finally {
      state.exportBusy = false;
      updateExportControls();
    }
  }

  async function exportArchiveSelected(kind) {
    const closingId = $("#export-archive-version").value;
    if (!closingId) {
      setExportStatus("请先查找该月封账版本并选择一个历史版本", true);
      return;
    }
    const btn = kind === "excel" ? $("#export-archive-excel-btn") : $("#export-archive-zip-btn");
    await exportClosing(closingId, kind, btn);
  }

  async function exportClosing(closingId, kind, btn) {
    setExportStatus("正在生成封账版导出文件…");
    btn.disabled = true;
    try {
      const result = await downloadFrom(
        `/api/v1/admin/exports/${kind}?closing_id=${encodeURIComponent(closingId)}`,
        kind === "excel" ? "食堂采购账目_封账版.xlsx" : "食堂采购照片_封账版.zip"
      );
      setExportStatus(`已下载封账版：${result.filename}；版本：${result.version}；缺项：${result.missing}`);
      toast("封账版导出文件已下载");
    } catch (err) {
      setExportStatus(err.message || "封账版导出失败", true);
    } finally {
      btn.disabled = false;
    }
  }

  // ---------- R6 导航与账号管理 ----------
  const NAV_PANELS = { confirm: "#panel-confirm", ledger: "#panel-ledger", accounts: "#panel-accounts" };

  function switchNav(tab) {
    if (!NAV_PANELS[tab]) tab = "confirm";
    state.nav = tab;
    $$(".nav-btn").forEach((b) => b.classList.toggle("active", b.dataset.nav === tab));
    Object.entries(NAV_PANELS).forEach(([key, sel]) => { $(sel).hidden = key !== tab; });
    if (tab === "ledger") loadClosings().catch(showLoadError);
    if (tab === "accounts") loadAccounts().catch(showLoadError);
    window.scrollTo(0, 0);
  }

  function roleLabel(role) {
    return role === "admin" ? "管理员" : "采购人";
  }

  async function loadAccounts() {
    const params = new URLSearchParams();
    const role = $("#account-role").value;
    const status = $("#account-status").value;
    const q = $("#account-q").value.trim();
    if (role) params.set("role", role);
    if (status) params.set("status", status);
    if (q) params.set("q", q);
    const data = await apiFetch(`/api/v1/admin/accounts?${params.toString()}`);
    renderAccounts(data.accounts || []);
  }

  function renderAccounts(list) {
    const tbody = $("#accounts-tbody");
    const mobile = $("#accounts-mobile");
    if (!list.length) {
      tbody.innerHTML = `<tr><td colspan="6" class="muted">当前筛选下没有账号。</td></tr>`;
      mobile.innerHTML = `<p class="muted">当前筛选下没有账号。</p>`;
      return;
    }
    tbody.innerHTML = list.map((a) => `
      <tr data-account="${esc(a.username)}" data-testid="account-row-${esc(a.username)}">
        <td>${esc(a.display_name)}</td>
        <td>${esc(a.username)}</td>
        <td>${roleLabel(a.role)}</td>
        <td>${a.is_active ? pill("启用", "") : pill("停用", "gray")}</td>
        <td>${a.active_session_count}</td>
        <td>${a.owned_order_count}</td>
      </tr>`).join("");
    $$("#accounts-tbody tr[data-account]").forEach((tr) => {
      tr.addEventListener("click", () => openAccount(tr.dataset.account));
    });
    mobile.innerHTML = list.map((a) => `
      <article class="order-mobile-card" data-account="${esc(a.username)}">
        <div class="head"><div class="order-no">${esc(a.display_name)}</div><div>${a.is_active ? pill("启用", "") : pill("停用", "gray")}</div></div>
        <div class="muted">${esc(a.username)} · ${roleLabel(a.role)} · 有效会话 ${a.active_session_count} · 归属单据 ${a.owned_order_count}</div>
      </article>`).join("");
    $$("#accounts-mobile [data-account]").forEach((c) => {
      c.addEventListener("click", () => openAccount(c.dataset.account));
    });
  }

  function openDrawerForAccount(title) {
    if ($("#order-drawer").hidden) state.savedScrollY = window.scrollY;
    $("#drawer-title").textContent = title;
    document.body.style.overflow = "hidden";
    $("#order-drawer").hidden = false;
    $("#drawer-backdrop").hidden = false;
  }

  async function openAccount(username) {
    openDrawerForAccount("账号详情");
    $("#drawer-content").innerHTML = `<p class="muted">正在加载账号…</p>`;
    try {
      const detail = await apiFetch(`/api/v1/admin/accounts/${encodeURIComponent(username)}`);
      state.currentAccount = detail;
      $("#drawer-title").textContent = `账号详情 · ${detail.display_name}`;
      $("#drawer-content").innerHTML = accountDetailHtml(detail);
      bindAccountActions(detail);
    } catch (err) {
      $("#drawer-content").innerHTML = `<div class="feedback err">${esc(err.message)}</div>`;
    }
  }

  function accountDetailHtml(a) {
    const ops = (a.recent_operations || []).map((op) => `
      <li>${esc(fmtDateTime(op.created_at_beijing || op.created_at))} · ${esc(op.action || "")} · ${esc(op.actor || "")}${op.target ? ` · 目标 ${esc(op.target)}` : ""}${op.detail ? ` · ${esc(op.detail)}` : ""}</li>`).join("");
    const toggleLabel = a.is_active ? "停用账号" : "启用账号";
    return `
      <section class="detail-block">
        <div class="kv">
          <div><span class="k">显示名</span><span class="v">${esc(a.display_name)}</span></div>
          <div><span class="k">登录账号</span><span class="v">${esc(a.username)}</span></div>
          <div><span class="k">角色</span><span class="v">${roleLabel(a.role)}</span></div>
          <div><span class="k">状态</span><span class="v">${a.is_active ? "启用" : "停用"}</span></div>
          <div><span class="k">有效会话</span><span class="v">${a.active_session_count}</span></div>
          <div><span class="k">归属单据</span><span class="v">${a.owned_order_count}</span></div>
        </div>
      </section>
      <section class="detail-block">
        <h3>账号操作</h3>
        <div class="form-grid">
          <label>新显示名<input id="account-rename-input" value="${esc(a.display_name)}"></label>
          <div class="inline-actions"><button type="button" class="secondary small" id="account-rename-btn" data-testid="account-rename">保存显示名</button></div>
          <label>新密码（至少 8 位）<input id="account-reset-input" type="password" autocomplete="new-password"></label>
          <div class="inline-actions">
            <button type="button" class="secondary small" id="account-reset-btn" data-testid="account-reset-password">重置密码</button>
            <button type="button" class="secondary small" id="account-toggle-btn" data-testid="account-toggle">${esc(toggleLabel)}</button>
            <button type="button" class="danger small" id="account-revoke-btn" data-testid="account-revoke-sessions">撤销全部会话</button>
          </div>
        </div>
        <div id="account-feedback" class="feedback"></div>
      </section>
      <section class="detail-block">
        <h3>审计记录</h3>
        ${ops ? `<ul class="history-list">${ops}</ul>` : `<p class="muted">暂无审计记录。</p>`}
      </section>`;
  }

  function accountFeedback(message, kind) {
    const el = $("#account-feedback");
    if (!el) return;
    el.textContent = message;
    el.className = `feedback ${kind || ""}`;
  }

  async function accountReloadAfter(detail) {
    await loadAccounts().catch(() => {});
    const fresh = await apiFetch(`/api/v1/admin/accounts/${encodeURIComponent(detail.username)}`);
    state.currentAccount = fresh;
    $("#drawer-title").textContent = `账号详情 · ${fresh.display_name}`;
    $("#drawer-content").innerHTML = accountDetailHtml(fresh);
    bindAccountActions(fresh);
  }

  function bindAccountActions(a) {
    $("#account-rename-btn")?.addEventListener("click", async () => {
      const name = $("#account-rename-input").value.trim();
      if (!name) { accountFeedback("请填写显示名", "err"); return; }
      try {
        await apiFetch(`/api/v1/admin/accounts/${encodeURIComponent(a.username)}`, {
          method: "PATCH",
          body: { display_name: name },
        });
        toast("显示名已更新");
        await accountReloadAfter(a);
      } catch (err) { accountFeedback(err.message || "更新失败", "err"); }
    });
    $("#account-reset-btn")?.addEventListener("click", async () => {
      const pwd = $("#account-reset-input").value;
      if (pwd.length < 8) { accountFeedback("新密码至少 8 位", "err"); return; }
      try {
        await apiFetch(`/api/v1/admin/accounts/${encodeURIComponent(a.username)}/reset-password`, {
          method: "POST",
          body: { new_password: pwd },
        });
        toast("密码已重置，旧会话已失效");
        await accountReloadAfter(a);
      } catch (err) { accountFeedback(err.message || "重置失败", "err"); }
    });
    $("#account-toggle-btn")?.addEventListener("click", async () => {
      try {
        await apiFetch(`/api/v1/admin/accounts/${encodeURIComponent(a.username)}`, {
          method: "PATCH",
          body: { is_active: !a.is_active },
        });
        toast(a.is_active ? "账号已停用" : "账号已启用");
        await accountReloadAfter(a);
      } catch (err) { accountFeedback(err.message || "操作失败", "err"); }
    });
    $("#account-revoke-btn")?.addEventListener("click", async () => {
      try {
        await apiFetch(`/api/v1/admin/accounts/${encodeURIComponent(a.username)}/revoke-sessions`, { method: "POST" });
        toast("已撤销该账号全部会话");
        await accountReloadAfter(a);
      } catch (err) { accountFeedback(err.message || "操作失败", "err"); }
    });
  }

  function openAccountCreate() {
    openDrawerForAccount("新增采购人");
    $("#drawer-content").innerHTML = `
      <section class="detail-block">
        <div class="form-grid">
          <label>登录账号<input id="account-new-username" autocomplete="off"></label>
          <label>显示名<input id="account-new-display" autocomplete="off"></label>
          <label>初始密码（至少 8 位）<input id="account-new-password" type="password" autocomplete="new-password"></label>
        </div>
        <div class="inline-actions" style="margin-top:10px">
          <button type="button" class="primary small" id="account-create-submit" data-testid="account-create-submit">保存账号</button>
        </div>
        <div id="account-feedback" class="feedback"></div>
      </section>`;
    $("#account-create-submit").addEventListener("click", async () => {
      const username = $("#account-new-username").value.trim();
      const display = $("#account-new-display").value.trim();
      const pwd = $("#account-new-password").value;
      if (!username || !display || pwd.length < 8) { accountFeedback("请填写账号、显示名，密码至少 8 位", "err"); return; }
      try {
        await apiFetch("/api/v1/admin/accounts", {
          method: "POST",
          body: { username, password: pwd, display_name: display, role: "purchaser" },
        });
        toast("采购人账号已创建");
        closeDrawer();
        loadAccounts().catch(showLoadError);
      } catch (err) { accountFeedback(err.message || "创建失败", "err"); }
    });
  }

  function togglePasswordVisibility() {
    const input = $("#login-password");
    const btn = $("#login-password-toggle");
    const show = input.type === "password";
    input.type = show ? "text" : "password";
    btn.setAttribute("aria-pressed", String(show));
    btn.setAttribute("aria-label", show ? "隐藏密码" : "显示密码");
  }

  window.addEventListener("DOMContentLoaded", init);
})();