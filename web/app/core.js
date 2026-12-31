/* ============================================================
 * 食堂账目后台 · 前端外壳内核（经典脚本，非 ES module）
 * 页面只允许通过 window.Canteen 暴露的能力与后端 / DOM 交互。
 * token 仅保存在内存，不写 localStorage / sessionStorage。
 * ============================================================ */
(function () {
  "use strict";

  // ---------- 内部状态（内存） ----------
  var state = {
    token: "",
    user: null,
  };

  // main.js 可注册的回调钩子（401 回到登录等）
  var hooks = {
    onUnauthorized: null, // function(message)
  };

  function $(selector, root) {
    return (root || document).querySelector(selector);
  }

  // ---------- 错误信息解析：detail 字符串 / 数组（FastAPI 校验格式） ----------
  function parseErrorBody(status, body) {
    var detail = body && body.detail;
    if (typeof detail === "string") return detail;
    if (Array.isArray(detail)) {
      return detail.map(function (x) {
        if (x == null) return "";
        if (typeof x === "string") return x;
        return x.msg || JSON.stringify(x);
      }).filter(Boolean).join("；");
    }
    if (detail != null) return JSON.stringify(detail);
    return "请求失败（HTTP " + status + "）";
  }

  async function parseError(resp) {
    var body = null;
    try {
      body = await resp.json();
    } catch (_) {
      body = null;
    }
    return parseErrorBody(resp.status, body);
  }

  function clearSession() {
    state.token = "";
    state.user = null;
    Object.keys(urlCache).forEach(function (path) { URL.revokeObjectURL(urlCache[path]); });
    urlCache = {};
  }

  function buildQuery(path, query) {
    if (!query || typeof query !== "object") return path;
    var parts = [];
    Object.keys(query).forEach(function (k) {
      var v = query[k];
      if (v === null || v === undefined || v === "") return;
      parts.push(encodeURIComponent(k) + "=" + encodeURIComponent(v));
    });
    if (!parts.length) return path;
    return path + (path.indexOf("?") >= 0 ? "&" : "?") + parts.join("&");
  }

  // ---------- 基础请求 ----------
  async function request(path, options) {
    options = options || {};
    var headers = {};
    if (state.token) headers.Authorization = "Bearer " + state.token;

    var body = options.body;
    if (body != null && !(body instanceof FormData) && typeof body !== "string") {
      headers["Content-Type"] = "application/json";
      body = JSON.stringify(body);
    }

    var resp = await fetch(path, {
      method: options.method || "GET",
      headers: headers,
      body: body,
    });

    if (resp.status === 401) {
      clearSession();
      if (typeof hooks.onUnauthorized === "function") {
        hooks.onUnauthorized("登录已失效，请重新登录");
      }
      var err401 = new Error("登录已失效，请重新登录");
      err401.status = 401;
      throw err401;
    }

    if (!resp.ok) {
      var err = new Error(await parseError(resp));
      err.status = resp.status;
      throw err;
    }

    if (options.raw) return resp;
    return resp.json();
  }

  var http = {
    get: function (path, query) {
      return request(buildQuery(path, query), { method: "GET" });
    },
    post: function (path, body) {
      return request(path, { method: "POST", body: body });
    },
    patch: function (path, body) {
      return request(path, { method: "PATCH", body: body });
    },
    del: function (path, body) {
      return request(path, { method: "DELETE", body: body });
    },
    upload: function (path, formData) {
      return request(path, { method: "POST", body: formData });
    },
    // 带鉴权下载；解析 filename*=UTF-8''，blob 触发浏览器下载
    download: async function (path, fallbackName) {
      var headers = {};
      if (state.token) headers.Authorization = "Bearer " + state.token;
      var resp = await fetch(path, { headers: headers });
      if (resp.status === 401) {
        clearSession();
        if (typeof hooks.onUnauthorized === "function") hooks.onUnauthorized("登录已失效，请重新登录");
        var err401 = new Error("登录已失效，请重新登录");
        err401.status = 401;
        throw err401;
      }
      if (!resp.ok) {
        var err = new Error(await parseError(resp));
        err.status = resp.status;
        throw err;
      }
      var blob = await resp.blob();
      var filename = fallbackName || "导出文件";
      var disposition = resp.headers.get("Content-Disposition") || "";
      var match = disposition.match(/filename\*=UTF-8''([^;]+)/i);
      if (match) {
        try { filename = decodeURIComponent(match[1]); } catch (_) { /* 保留默认文件名 */ }
      }
      var url = URL.createObjectURL(blob);
      var a = document.createElement("a");
      a.href = url;
      a.download = filename;
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(function () { URL.revokeObjectURL(url); }, 1500);
      return { filename: filename };
    },
  };

  // ---------- 鉴权 ----------
  var auth = {
    me: function () {
      return http.get("/api/v1/auth/me");
    },
    login: async function (username, password) {
      var resp = await fetch("/api/v1/auth/login", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ username: username, password: password }),
      });
      if (!resp.ok) {
        var err = new Error(await parseError(resp));
        err.status = resp.status;
        throw err;
      }
      var data = await resp.json();
      var token = data.token || data.access_token || "";
      var user = data.user || null;
      state.token = token;
      state.user = user;
      return user;
    },
    logout: async function () {
      try {
        if (state.token) await http.post("/api/v1/auth/logout", {});
      } catch (_) { /* 退出失败也清本地会话 */ }
      clearSession();
    },
    // 当前用户；读取走 getter，写入通过 setter（main.js 同步 me 时使用）
    get user() {
      return state.user;
    },
    set user(v) {
      state.user = v;
    },
  };

  // ---------- 页面注册与导航 ----------
  var defs = {};
  var mounted = {};
  var currentId = null;

  function pageHost(id) {
    return document.getElementById("page-" + id);
  }
  function actionsEl() {
    return $("#top-actions");
  }

  var nav = {
    page: function (id, def) {
      defs[id] = def;
    },
    go: function (id, params) {
      var def = defs[id];
      if (!def) return;
      currentId = id;

      // 显隐对应容器（DOM 保留不销毁）
      Object.keys(defs).forEach(function (key) {
        var host = pageHost(key);
        if (host) host.hidden = key !== id;
      });

      // 导航高亮
      var navItems = document.querySelectorAll(".nav-item[data-page]");
      Array.prototype.forEach.call(navItems, function (item) {
        item.classList.toggle("active", item.getAttribute("data-page") === id);
      });

      // 标题
      var titleEl = $("#page-title");
      if (titleEl) titleEl.textContent = def.title || "";

      // 顶栏操作区每次切换清空，由页面 mount / onShow 重新填充
      var actions = actionsEl();
      if (actions) actions.innerHTML = "";

      var host = pageHost(id);
      if (!mounted[id]) {
        mounted[id] = true;
        if (typeof def.mount === "function") def.mount(host, actions);
      } else if (typeof def.onShow === "function") {
        def.onShow(params || {});
      }
    },
    current: function () {
      return currentId;
    },
  };

  // ---------- UI 工具 ----------
  function esc(s) {
    if (s === null || s === undefined) return "";
    return String(s)
      .replace(/&/g, "&amp;")
      .replace(/</g, "&lt;")
      .replace(/>/g, "&gt;")
      .replace(/"/g, "&quot;")
      .replace(/'/g, "&#39;");
  }

  var toastTimer = null;
  function toast(message, tone) {
    var el = $("#toast");
    if (!el) return;
    el.textContent = message == null ? "" : String(message);
    el.className = "toast tone-" + (tone || "info");
    el.hidden = false;
    if (toastTimer) clearTimeout(toastTimer);
    toastTimer = setTimeout(function () { el.hidden = true; }, 2600);
  }

  function closeOverlay(root) {
    if (root && root.parentNode) root.parentNode.removeChild(root);
  }

  function bindOverlayEscape(root, onClose) {
    function onKey(ev) {
      if (ev.key === "Escape") {
        document.removeEventListener("keydown", onKey);
        onClose();
      }
    }
    document.addEventListener("keydown", onKey);
    root._onKey = onKey;
  }

  // 通用弹窗；bodyHTML 仅用于受信模板，外部动态文本请先用 ui.esc 转义
  function modal(options) {
    options = options || {};
    var root = document.createElement("div");
    root.className = "overlay";
    var buttons = options.buttons || [];
    var buttonsHTML = buttons.map(function (b, i) {
      var kind = b.kind || "";
      return '<button type="button" class="btn ' + esc(kind) + '" data-i="' + i + '">' + esc(b.text || "按钮") + "</button>";
    }).join("");
    root.innerHTML =
      '<div class="modal" role="dialog" aria-modal="true">' +
      (options.title ? "<h3>" + esc(options.title) + "</h3>" : "") +
      (options.bodyHTML ? '<div class="modal-body">' + options.bodyHTML + "</div>" : "") +
      '<div class="foot-actions">' + buttonsHTML + "</div>" +
      "</div>";

    var close = function () {
      if (root._onKey) document.removeEventListener("keydown", root._onKey);
      closeOverlay(root);
    };

    var modalEl = root.querySelector(".modal");
    root.addEventListener("mousedown", function (ev) {
      if (ev.target === root) close();
    });
    Array.prototype.forEach.call(root.querySelectorAll(".btn"), function (btn) {
      btn.addEventListener("click", function () {
        var b = buttons[Number(btn.getAttribute("data-i"))];
        if (b && typeof b.onClick === "function") b.onClick(close);
      });
    });
    bindOverlayEscape(root, close);

    var mount = $("#modal-root");
    mount.appendChild(root);
    return { close: close, root: modalEl };
  }

  // 危险确认；password=true 时含密码框，resolve 输入字符串（取消/关闭返回 null）
  function confirmDanger(options) {
    options = options || {};
    return new Promise(function (resolve) {
      var bodyHTML =
        (options.html ? '<div class="modal-body-text">' + options.html + "</div>" : "") +
        (options.password
          ? '<div class="pwd"><input type="password" id="canteen-confirm-pwd" autocomplete="current-password" placeholder="请输入管理员密码"></div>'
          : "");
      var m = modal({
        title: options.title,
        bodyHTML: bodyHTML,
        buttons: [
          { text: "取消", kind: "", onClick: function (close) { close(); resolve(null); } },
          {
            text: options.confirmText || "确认删除",
            kind: "danger-solid",
            onClick: function (close) {
              var value = "";
              var input = $("#canteen-confirm-pwd", m.root);
              if (input) value = input.value.trim();
              if (options.password && !value) {
                toast("请输入管理员密码", "err");
                return;
              }
              close();
              resolve(options.password ? value : "");
            },
          },
        ],
      });
      var input = $("#canteen-confirm-pwd", m.root);
      if (input) input.focus();
    });
  }

  // 大图查看
  function lightboxOpen(urls, index) {
      var list = Array.isArray(urls) ? urls : [urls];
      if (!list.length) return;
      var i = typeof index === "number" ? index : 0;
      var box = $("#lightbox");
      var img = $("#lightbox-img");
      if (!box || !img) return;
      img.src = list[i] || "";
      box.hidden = false;
      function onKey(ev) {
        if (ev.key === "Escape") close();
      }
      function close() {
        box.hidden = true;
        img.src = "";
        document.removeEventListener("keydown", onKey);
        var closeBtn = $("#lightbox-close");
        if (closeBtn) closeBtn.onclick = null;
      }
      document.addEventListener("keydown", onKey);
      box.onmousedown = function (ev) { if (ev.target === box) close(); };
      var closeBtn = $("#lightbox-close");
      if (closeBtn) closeBtn.onclick = close;
  }

  // ---------- 格式化 ----------
  function toBeijingDate(iso) {
    if (iso === null || iso === undefined || iso === "") return null;
    var d = new Date(iso);
    if (isNaN(d.getTime())) return null;
    // 统一按北京时间墙钟读取，不受本机时区影响
    return new Date(d.getTime() + 8 * 3600 * 1000);
  }

  var weekdayMap = ["星期日", "星期一", "星期二", "星期三", "星期四", "星期五", "星期六"];
  var numFmt = new Intl.NumberFormat("zh-CN", { minimumFractionDigits: 2, maximumFractionDigits: 2 });

  function money(v) {
    if (v === null || v === undefined || v === "") return "—";
    var n = typeof v === "number" ? v : Number(String(v).replace(/,/g, ""));
    if (isNaN(n)) return "—";
    return numFmt.format(n);
  }

  // 后台传回十进制字符串。单价至少展示两位，第三位起保留实际精度。
  function unitPrice(v) {
    var parts = /^(\d+)(?:\.(\d+))?$/.exec(String(v).trim());
    if (!parts) return "—";
    var whole = parts[1].replace(/\B(?=(\d{3})+(?!\d))/g, ",");
    return whole + "." + (parts[2] || "").padEnd(2, "0");
  }

  function qty(v, unit) {
    if (v === null || v === undefined || v === "") return "—";
    var n = typeof v === "number" ? v : Number(String(v).replace(/,/g, ""));
    if (isNaN(n)) return "—";
    var s = String(Math.round(n * 1000) / 1000);
    return unit ? s + " " + unit : s;
  }

  function pad2(n) { return n < 10 ? "0" + n : String(n); }

  function dateCN(iso) {
    var d = toBeijingDate(iso);
    if (!d) return "—";
    return (d.getUTCMonth() + 1) + "月" + d.getUTCDate() + "日";
  }
  function weekday(iso) {
    var d = toBeijingDate(iso);
    if (!d) return "—";
    return weekdayMap[d.getUTCDay()];
  }
  function datetimeCN(iso) {
    var d = toBeijingDate(iso);
    if (!d) return "—";
    return (d.getUTCMonth() + 1) + "月" + d.getUTCDate() + "日 " +
      pad2(d.getUTCHours()) + ":" + pad2(d.getUTCMinutes());
  }
  function dayKey(iso) {
    var d = toBeijingDate(iso);
    if (!d) return "—";
    return d.getUTCFullYear() + "-" + pad2(d.getUTCMonth() + 1) + "-" + pad2(d.getUTCDate());
  }

  // ---------- 照片 ----------
  var urlCache = {};
  var placeholderSvg =
    "data:image/svg+xml;charset=utf-8," + encodeURIComponent(
      '<svg xmlns="http://www.w3.org/2000/svg" width="120" height="90"><rect width="120" height="90" fill="#EEF2F7"/><text x="60" y="48" font-size="13" fill="#78869B" text-anchor="middle" font-family="sans-serif">照片不可用</text></svg>'
    );

  var photos = {
    objectUrl: function (path) {
      if (!path) return Promise.resolve(placeholderSvg);
      if (urlCache[path]) return Promise.resolve(urlCache[path]);
      // 外链不携带 Bearer，直接返回
      if (/^https?:\/\//i.test(path)) return Promise.resolve(path);
      var headers = {};
      if (state.token) headers.Authorization = "Bearer " + state.token;
      return fetch(path, { headers: headers })
        .then(function (resp) {
          if (!resp.ok) throw new Error("photo load failed");
          return resp.blob();
        })
        .then(function (blob) {
          var url = URL.createObjectURL(blob);
          urlCache[path] = url;
          return url;
        })
        .catch(function () { return placeholderSvg; });
    },
  };

  // lightbox 既可直接调用 Canteen.ui.lightbox(urls, index)，也可用 .open(...)
  var lightboxFn = function (urls, index) { lightboxOpen(urls, index); };
  lightboxFn.open = lightboxOpen;

  // ---------- 暴露 ----------
  window.Canteen = {
    http: http,
    auth: auth,
    nav: nav,
    ui: {
      esc: esc,
      toast: toast,
      modal: modal,
      confirmDanger: confirmDanger,
      lightbox: lightboxFn,
    },
    fmt: {
      money: money,
      unitPrice: unitPrice,
      qty: qty,
      dateCN: dateCN,
      weekday: weekday,
      datetimeCN: datetimeCN,
      dayKey: dayKey,
    },
    photos: photos,
    // 页面注册别名（与 nav.page 等价）
    page: function (id, def) { nav.page(id, def); },
    _hooks: hooks,
  };
})();
