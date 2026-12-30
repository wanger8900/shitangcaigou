/* ============================================================
 * 4 号 · 管理账号（仅本文件；专属样式注入 #page-accounts 作用域）
 * 接口：
 *   GET    /api/v1/admin/accounts?q=
 *   POST   /api/v1/admin/accounts/{username}/password
 *   PATCH  /api/v1/admin/accounts/{username}
 *   DELETE /api/v1/admin/accounts/{username}
 *   GET    /api/v1/admin/accounts/{username}/operations
 * ============================================================ */
(function () {
  "use strict";

  var C = window.Canteen;
  var esc = C.ui.esc;

  var state = {
    accounts: [],
    me: null,
    q: "",
    loading: false,
    loaded: false,
    lastError: null,
    busy: false, // 危险/提交操作防连点
  };

  var els = { host: null, body: null, count: null, actions: null };

  /* ---------------- 专属样式（#page-accounts 作用域） ---------------- */
  function injectStyle() {
    if (document.getElementById("page-accounts-style")) return;
    var style = document.createElement("style");
    style.id = "page-accounts-style";
    style.textContent =
      "#page-accounts .acct-wrap{display:flex;flex-direction:column;gap:16px;min-height:100%}" +
      "#page-accounts .acct-panel{display:grid;grid-template-rows:auto 1fr auto}" +
      "#page-accounts .list-head{height:54px;padding:0 18px;display:flex;align-items:center;justify-content:space-between;border-bottom:1px solid var(--line)}" +
      "#page-accounts .list-head b{font-size:16px}" +
      "#page-accounts .list-head span{font-size:13px;color:var(--sub)}" +
      "#page-accounts .acct-body{padding:14px 18px}" +
      "#page-accounts .acct-grid .item-row{grid-template-columns:.9fr .8fr .7fr .6fr 1fr 1.9fr;min-height:56px}" +
      "#page-accounts .acct-actions{display:flex;gap:12px;flex-wrap:wrap;align-items:center}" +
      "#page-accounts .acct-search{height:42px;border:1px solid var(--line-strong);background:#fff;border-radius:13px;padding:0 14px;color:var(--ink);font-size:14px;width:220px}" +
      "#page-accounts .acct-search::placeholder{color:var(--sub)}" +
      "#page-accounts .acct-field{margin-bottom:14px}" +
      "#page-accounts .acct-field label{display:block;font-size:13px;color:var(--sub);margin-bottom:6px}" +
      "#page-accounts .acct-field input{width:100%;height:42px;border:1px solid var(--line-strong);border-radius:12px;padding:0 14px;font-size:14px;color:var(--ink)}" +
      "#page-accounts .acct-error{color:var(--red);font-size:13px;margin:8px 0 0;min-height:18px;line-height:1.5}" +
      "#page-accounts .perm-block{margin-bottom:14px}" +
      "#page-accounts .perm-block b{display:block;font-size:14px;margin-bottom:6px}" +
      "#page-accounts .perm-block ul{margin:0;padding-left:18px;color:var(--sub);font-size:13px;line-height:1.7}" +
      "#page-accounts .perm-note{margin-top:10px;font-size:12.5px;color:var(--sub);background:var(--blue-bg);border-radius:12px;padding:10px 12px;line-height:1.6}" +
      "#page-accounts .op-chips{display:flex;gap:8px;margin-bottom:12px;flex-wrap:wrap}" +
      "#page-accounts .op-chip{border:1px solid var(--line);background:#fff;border-radius:10px;padding:6px 12px;font-size:13px;color:var(--sub);cursor:pointer}" +
      "#page-accounts .op-chip.on{background:var(--blue-bg);color:var(--blue);border-color:#C9D7FF;font-weight:700}" +
      "#page-accounts .op-list{display:flex;flex-direction:column;gap:10px;max-height:320px;overflow-y:auto}" +
      "#page-accounts .op-item{border:1px solid var(--line);border-radius:12px;padding:10px 12px}" +
      "#page-accounts .op-item .op-top{display:flex;justify-content:space-between;gap:10px;font-size:13px;font-weight:700}" +
      "#page-accounts .op-item .op-meta{font-size:12px;color:var(--sub);margin-top:3px}" +
      "#page-accounts .op-item .op-detail{font-size:12px;color:var(--sub);margin-top:4px;line-height:1.5}" +
      "#page-accounts .op-go{display:flex;justify-content:flex-end;margin-top:4px}" +
      "#page-accounts .op-open{border:0;background:transparent;color:var(--blue);font-size:18px;cursor:pointer;padding:0 4px}" +
      "#page-accounts .op-item.linkable:hover{background:#FAFBFE}" +
      "#page-accounts .op-empty{color:var(--sub);font-size:13px;padding:18px 0;text-align:center}" +
      "#page-accounts .acct-empty{padding:34px 0;text-align:center;color:var(--sub);font-size:14px}" +
      "#page-accounts .acct-loading{padding:34px 0;text-align:center;color:var(--sub);font-size:14px}";
    document.head.appendChild(style);
  }

  /* ---------------- 工具 ---------------- */
  function me() {
    return C.auth.user || state.me;
  }

  function roleLabel(role) {
    return role === "admin" ? "管理员" : "采购人";
  }

  function roleBadge(role) {
    var cls = role === "admin" ? "amber" : "blue";
    return '<span class="badge ' + cls + '">' + esc(roleLabel(role)) + "</span>";
  }

  function statusBadge(acc) {
    if (acc.is_deleted) return '<span class="badge gray">已删除</span>';
    if (acc.is_active === false) return '<span class="badge gray">停用</span>';
    return '<span class="badge green">启用</span>';
  }

  function lastLoginText(acc) {
    return acc.last_login_at ? C.fmt.datetimeCN(acc.last_login_at) : "—";
  }

  function filteredAccounts() {
    var q = state.q.trim().toLowerCase();
    if (!q) return state.accounts;
    return state.accounts.filter(function (a) {
      return (
        String(a.username || "").toLowerCase().indexOf(q) >= 0 ||
        String(a.display_name || "").toLowerCase().indexOf(q) >= 0
      );
    });
  }

  /* ---------------- 骨架 ---------------- */
  function buildSkeleton() {
    els.host.innerHTML =
      '<div class="acct-wrap">' +
      '<div class="notice">权限边界：管理员可复核单据、填写复核备注、导出账目和管理账号；不能代替采购人员新增、修改采购单或上传采购凭证。删除账号需输入管理员密码确认。</div>' +
      '<div class="acct-columns"><section class="panel acct-panel">' +
      '<div class="list-head"><b>账号列表</b><span id="acct-count"></span><button type="button" class="btn primary" id="acct-create">＋ 新建账号</button></div>' +
      '<div class="table-wrap acct-body" id="acct-body"></div>' +
      '<div class="detail-foot">' +
      '<div class="foot-tip">停用后该账号无法登录；删除需管理员密码确认，历史账目保留并标注“账号已删除”。</div>' +
      '<div class="foot-actions"><button type="button" class="btn text" id="acct-opens">刷新活动</button></div>' +
      "</div>" +
      '</section><aside class="panel acct-activity"><div class="list-head"><b>最近活动</b></div><div id="acct-activity-content"></div></aside></div>' +
      "</div>";
    els.body = document.getElementById("acct-body");
    els.count = document.getElementById("acct-count");
    document.getElementById("acct-create").onclick = openCreateModal;
    var opens = document.getElementById("acct-opens");
    if (opens) opens.addEventListener("click", function () { renderActivityPanel(); });
  }

  /* ---------------- 顶栏操作区（仅搜索框） ---------------- */
  function fillActions() {
    if (!els.actions) return;
    els.actions.innerHTML = "";
    var input = document.createElement("input");
    input.type = "search";
    input.id = "acct-search";
    input.className = "acct-search";
    input.placeholder = "搜索姓名 / 账号";
    input.value = state.q;
    input.addEventListener("input", function () {
      state.q = input.value;
      render();
    });
    els.actions.appendChild(input);
  }

  /* ---------------- 列表渲染 ---------------- */
  function render() {
    if (!els.body) return;
    if (state.loading) {
      els.body.innerHTML = '<div class="acct-loading">账号加载中…</div>';
      return;
    }
    if (state.lastError) {
      els.body.innerHTML =
        '<div class="acct-empty">加载失败：' + esc(state.lastError) +
        ' <button type="button" class="link" id="acct-retry">重试</button></div>';
      var retry = document.getElementById("acct-retry");
      if (retry) retry.addEventListener("click", function () { refresh(); });
      return;
    }
    var list = filteredAccounts();
    if (!list.length) {
      els.body.innerHTML =
        '<div class="acct-empty">' + (state.accounts.length ? "未匹配到账号" : "暂无账号") + "</div>";
      if (els.count) els.count.textContent = "共 " + state.accounts.length + " 个账号";
      return;
    }

    var rows = list.map(function (acc) {
      var isMe = me() && acc.username === me().username;
      var isAdmin = acc.role === "admin";
      var deleted = !!acc.is_deleted;
      var actions = [];

      // 修改密码 / 权限：所有非删除账号可用
      if (!deleted) {
        actions.push('<button type="button" class="link" data-act="pwd" data-username="' + esc(acc.username) + '">修改密码</button>');
      }
      actions.push('<button type="button" class="link" data-act="perm" data-username="' + esc(acc.username) + '">权限</button>');

      if (isMe) {
        // 当前登录管理员：不提供停用 / 删除
        actions.push('<span class="link gray" style="cursor:default">当前登录</span>');
      } else if (!deleted && !isAdmin) {
        // 采购人：停用 / 启用 + 删除
        var toggleText = acc.is_active === false ? "启用" : "停用";
        actions.push('<button type="button" class="link" data-act="toggle" data-username="' + esc(acc.username) + '">' + toggleText + "</button>");
        actions.push('<button type="button" class="link red" data-act="del" data-username="' + esc(acc.username) + '">删除</button>');
      }
      // 其他管理员行：不提供停用 / 删除（本期固定一个管理员；删除按钮仅对采购人显示）

      return (
        '<div class="item-row" style="min-height:56px">' +
        "<span>" + esc(acc.username || "—") + "</span>" +
        "<span>" + esc(acc.display_name || "—") + "</span>" +
        "<span>" + roleBadge(acc.role) + "</span>" +
        "<span>" + statusBadge(acc) + "</span>" +
        "<span>" + esc(lastLoginText(acc)) + "</span>" +
        '<span><div class="acct-actions">' + actions.join("") + "</div></span>" +
        "</div>"
      );
    }).join("");

    els.body.innerHTML =
      '<div class="item-grid acct-grid">' +
      '<div class="item-row head"><span>账号</span><span>姓名</span><span>角色</span><span>状态</span><span>最近登录</span><span>操作</span></div>' +
      rows +
      "</div>";

    if (els.count) els.count.textContent = "共 " + state.accounts.length + " 个账号";
  }

  function findAccount(username) {
    for (var i = 0; i < state.accounts.length; i++) {
      if (state.accounts[i].username === username) return state.accounts[i];
    }
    return null;
  }

  /* ---------------- 数据加载 ---------------- */
  async function refresh() {
    if (state.loading) return;
    state.loading = true;
    state.lastError = null;
    render();
    try {
      if (!me()) {
        try { state.me = await C.auth.me(); } catch (_) { state.me = null; }
      }
      var data = await C.http.get("/api/v1/admin/accounts");
      state.accounts = (data && Array.isArray(data.accounts)) ? data.accounts : [];
      renderActivityPanel();
      state.loading = false;
      render();
    } catch (err) {
      state.loading = false;
      state.lastError = err && err.message ? err.message : "请求失败";
      render();
    }
  }

  /* ---------------- 修改密码弹窗 ---------------- */
  function openCreateModal() {
    if (state.busy) return;
    C.ui.modal({
      title: "新建账号",
      bodyHTML: '<form id="new-account" autocomplete="off">' +
        '<div class="acct-field"><label for="new-login">登录账号</label><input id="new-login" name="username" required pattern="[a-zA-Z0-9._\\-]{3,64}" placeholder="3–64 位字母、数字、点、短横线或下划线"></div>' +
        '<div class="acct-field"><label for="new-name">姓名</label><input id="new-name" name="display_name" required maxlength="200"></div>' +
        '<div class="acct-field"><label for="new-role">角色</label><select style="height:42px;width:100%;border:1px solid var(--line-strong);border-radius:12px;padding:0 10px" id="new-role" name="role"><option value="purchaser">采购人</option><option value="admin">管理员</option></select></div>' +
        '<div class="acct-field"><label for="new-password">初始密码</label><input id="new-password" type="password" name="password" minlength="8" required placeholder="至少 8 位" autocomplete="new-password"></div>' +
        '<div class="acct-field"><label for="new-repeat">确认密码</label><input id="new-repeat" type="password" name="repeat" required autocomplete="new-password"></div>' +
        '<div class="acct-error" role="alert"></div></form>',
      buttons: [
        {text:"取消", kind:"", onClick: function(close) { if (!state.busy) close(); }},
        {text:"创建账号", kind:"primary", onClick: async function(close) {
          var form = document.getElementById("new-account");
          if (state.busy || !form.reportValidity()) return;
          var fields = form.elements;
          var error = form.querySelector(".acct-error");
          if (!fields.display_name.value.trim()) { error.textContent = "请填写姓名"; return; }
          if (fields.password.value !== fields.repeat.value) { error.textContent = "两次密码不一致"; return; }
          state.busy = true;
          error.textContent = "正在创建…";
          try {
            await C.http.post("/api/v1/admin/accounts", {
              username: fields.username.value, display_name: fields.display_name.value.trim(),
              role: fields.role.value, password: fields.password.value
            });
            close();
            state.q = "";
            fillActions();
            C.ui.toast("账号已创建", "ok");
            await refresh();
          } catch (err) {
            error.textContent = err.message || "创建失败，请重试";
          } finally { state.busy = false; }
        }}
      ]
    });
    document.getElementById("new-account").onsubmit = function(e) { e.preventDefault(); };
  }

  function openPasswordModal(acc) {
    var isMe = me() && acc.username === me().username;
    var bodyHTML =
      (isMe
        ? '<div class="acct-field"><label>旧密码</label><input type="password" id="acct-pwd-old" autocomplete="current-password"></div>'
        : "") +
      '<div class="acct-field"><label>新密码</label><input type="password" id="acct-pwd-new" autocomplete="new-password"></div>' +
      '<div class="acct-field"><label>确认新密码</label><input type="password" id="acct-pwd-confirm" autocomplete="new-password"></div>' +
      '<div class="acct-error" id="acct-pwd-error"></div>';

    var m = C.ui.modal({
      title: isMe ? "修改我的密码" : "修改密码",
      bodyHTML: bodyHTML,
      buttons: [
        { text: "取消", kind: "", onClick: function (close) { close(); } },
        {
          text: "确认修改",
          kind: "primary",
          onClick: function (close) {
            if (state.busy) return;
            var oldEl = document.getElementById("acct-pwd-old");
            var newEl = document.getElementById("acct-pwd-new");
            var confirmEl = document.getElementById("acct-pwd-confirm");
            var errEl = document.getElementById("acct-pwd-error");
            var oldPwd = oldEl ? oldEl.value : "";
            var newPwd = newEl ? newEl.value : "";
            var confirmPwd = confirmEl ? confirmEl.value : "";

            function showError(msg) { if (errEl) errEl.textContent = msg; }

            if (isMe && !oldPwd) { showError("请输入旧密码"); return; }
            if (newPwd.length < 8) { showError("新密码长度至少 8 位"); return; }
            if (newPwd !== confirmPwd) { showError("两次输入的新密码不一致"); return; }

            state.busy = true;
            var payload = { new_password: newPwd };
            if (isMe) payload.old_password = oldPwd;

            C.http.post("/api/v1/admin/accounts/" + encodeURIComponent(acc.username) + "/password", payload)
              .then(function () {
                state.busy = false;
                close();
                C.ui.toast("密码已修改", "ok");
                refresh();
              })
              .catch(function (err) {
                state.busy = false;
                showError(err && err.message ? err.message : "修改失败");
              });
          },
        },
      ],
    });
    var focus = document.getElementById("acct-pwd-old") || document.getElementById("acct-pwd-new");
    if (focus) focus.focus();
  }

  /* ---------------- 权限弹窗（只读说明） ---------------- */
  function openPermissionModal(acc) {
    var isAdmin = acc.role === "admin";
    var bodyHTML;
    if (isAdmin) {
      bodyHTML =
        '<div class="perm-block"><b>管理员权限</b><ul>' +
        "<li>复核单据（通过 / 不通过）</li>" +
        "<li>填写复核备注，可附备注照片</li>" +
        "<li>导出账目</li>" +
        "<li>管理账号（修改密码、停用 / 启用、删除）</li>" +
        "</ul></div>" +
        '<div class="perm-block"><b>不能做</b><ul>' +
        "<li>不能代替采购人员新增、修改采购单</li>" +
        "<li>不能代替采购人员上传采购凭证</li>" +
        "</ul></div>";
    } else {
      bodyHTML =
        '<div class="perm-block"><b>采购人权限</b><ul>' +
        "<li>手机端记账（新增采购单）</li>" +
        "<li>复称与更正历史</li>" +
        "<li>上传采购凭证照片</li>" +
        "<li>周确认等本人操作</li>" +
        "</ul></div>" +
        '<div class="perm-block"><b>不能做</b><ul>' +
        "<li>不能复核单据、填写复核备注或导出账目</li>" +
        "<li>以上操作仅限本人账号，管理员不可代办</li>" +
        "</ul></div>";
    }
    bodyHTML += '<div class="perm-note">本期固定一个采购人 + 一个管理员，不支持角色变更；本弹窗仅为权限边界说明，不可在页面内修改角色。</div>';

    C.ui.modal({
      title: "权限说明",
      bodyHTML: bodyHTML,
      buttons: [{ text: "关闭", kind: "", onClick: function (close) { close(); } }],
    });
  }

  /* ---------------- 停用 / 启用 ---------------- */
  async function toggleAccount(acc) {
    if (state.busy) return;
    var activating = acc.is_active === false;
    var html = activating
      ? "启用后该账号可重新登录。确定启用 <b>" + esc(acc.display_name || acc.username) + "</b>？"
      : "停用后该账号无法登录并立即退出其会话。确定停用 <b>" + esc(acc.display_name || acc.username) + "</b>？";
    var confirmed = await C.ui.confirmDanger({
      title: activating ? "启用账号" : "停用账号",
      html: html,
      password: false,
      confirmText: activating ? "启用" : "停用",
    });
    if (confirmed === null || state.busy) return;

    state.busy = true;
    try {
      var result = await C.http.patch("/api/v1/admin/accounts/" + encodeURIComponent(acc.username), { is_active: activating });
      if (!result.account || result.account.is_active !== activating) {
        throw new Error("账号状态未更新，请刷新后重试");
      }
      C.ui.toast(activating ? "账号已启用" : "账号已停用", "ok");
      refresh();
    } catch (err) {
      C.ui.toast(err && err.message ? err.message : "操作失败", "err");
    } finally {
      state.busy = false;
    }
  }

  /* ---------------- 删除账号弹窗（密码校验，失败不关闭） ---------------- */
  function openDeleteModal(acc) {
    if (state.busy) return;
    var bodyHTML =
      '<div class="modal-body-text">即将删除采购人账号 <b>' +
      esc(acc.username) + "（" + esc(acc.display_name || "—") + "）</b>。" +
      "历史账目与照片将保留并标注“账号已删除”。此操作不可撤销，请输入<b>管理员密码</b>确认。</div>" +
      '<div class="pwd"><input type="password" id="acct-del-pwd" autocomplete="current-password" placeholder="请输入管理员密码"></div>' +
      '<div class="acct-error" id="acct-del-error"></div>';

    var m = C.ui.modal({
      title: "删除账号",
      bodyHTML: bodyHTML,
      buttons: [
        { text: "取消", kind: "", onClick: function (close) { close(); } },
        {
          text: "确认删除",
          kind: "danger-solid",
          onClick: function (close) {
            if (state.busy) return;
            var pwdEl = document.getElementById("acct-del-pwd");
            var errEl = document.getElementById("acct-del-error");
            var pwd = pwdEl ? pwdEl.value.trim() : "";
            function showError(msg) { if (errEl) errEl.textContent = msg; }
            if (!pwd) { showError("请输入管理员密码"); return; }

            state.busy = true;
            var btn = m.root.querySelector(".btn.danger-solid");
            if (btn) btn.disabled = true;

            C.http.del("/api/v1/admin/accounts/" + encodeURIComponent(acc.username), { admin_password: pwd })
              .then(function () {
                state.busy = false;
                close();
                C.ui.toast("账号已删除", "ok");
                refresh();
              })
              .catch(function (err) {
                state.busy = false;
                if (btn) btn.disabled = false;
                // 403 密码错误 / 409 冲突：弹窗内提示，不关闭
                showError(err && err.message ? err.message : "删除失败");
                if (pwdEl) pwdEl.value = "";
                if (pwdEl) pwdEl.focus();
              });
          },
        },
      ],
    });
    var pwdInput = document.getElementById("acct-del-pwd");
    if (pwdInput) pwdInput.focus();
  }

  /* ---------------- 登录记录弹窗 ---------------- */
  var OP_LABELS = {
    "auth.login": "登录",
    "auth.logout": "退出登录",
    "order.submit": "提交采购单",
    "reweigh.submit": "提交复称",
    "photo.upload": "上传凭证",
    "review.submit": "复核结论",
    "review.note": "复核备注",
    "review.event": "复核记录",
    "account.create": "新增账号",
    "account.update": "更新账号",
    "account.reset_password": "重置密码",
    "account.delete": "删除账号",
  };

  function opLabel(action) {
    return OP_LABELS[action] || action || "操作";
  }

  function isLoginAction(action) {
    return action === "auth.login" || action === "auth.logout";
  }

  function renderActivityPanel() {
    var pool = state.accounts.filter(function (a) { return !a.is_deleted; });
    if (!pool.length) pool = state.accounts;
    var current = me() && pool.some(function (a) { return a.username === me().username; })
      ? me().username
      : (pool[0] && pool[0].username);

    var activity = [];
    var filter = "all"; // all | login

    var bodyHTML =
      '<div class="op-chips" id="acct-op-chips"></div>' +
      '<div class="op-chips" id="acct-filter-chips">' +
        '<button type="button" class="op-chip on" data-filter="all">全部活动</button>' +
        '<button type="button" class="op-chip" data-filter="login">仅登录</button>' +
      "</div>" +
      '<div class="op-list" id="acct-op-list"><div class="op-empty">加载中…</div></div>';

    var container = document.getElementById("acct-activity-content");
    if (!container) return;
    container.innerHTML = bodyHTML;
    var activitySeq = 0;

    function renderChips(active) {
      var chips = document.getElementById("acct-op-chips");
      if (!chips) return;
      chips.innerHTML = "";
      pool.forEach(function (a) {
        var chip = document.createElement("button");
        chip.type = "button";
        chip.className = "op-chip" + (a.username === active ? " on" : "");
        chip.textContent = a.display_name || a.username;
        chip.addEventListener("click", function () { loadActivity(a.username); });
        chips.appendChild(chip);
      });
    }

    function renderList() {
      var list = document.getElementById("acct-op-list");
      if (!list) return;
      var rows = activity.filter(function (a) {
        return filter === "login" ? isLoginAction(a.activity_type) : true;
      });
      if (!rows.length) {
        list.innerHTML = '<div class="op-empty">暂无活动记录</div>';
        return;
      }
      list.innerHTML = rows.map(function (a) {
        var ok = a.result === "success";
        var resultBadge = ok
          ? '<span class="badge green">成功</span>'
          : '<span class="badge red">失败</span>';
        var time = a.occurred_at ? C.fmt.datetimeCN(a.occurred_at) : "—";
        var target = a.order_no ? esc(a.order_no) : "—";
        var go = a.can_open && a.order_no
          ? '<button type="button" class="op-open" data-order="' + esc(a.order_no) + '" aria-label="查看单据">›</button>'
          : '<span class="op-open" style="color:var(--line-strong)">—</span>';
        return (
          '<div class="op-item' + (a.can_open && a.order_no ? " linkable" : "") + '">' +
          '<div class="op-top"><span>' + esc(opLabel(a.activity_type)) + "</span>" + resultBadge + "</div>" +
          '<div class="op-meta">' + esc(time) + " · " + target + "</div>" +
          (a.summary ? '<div class="op-detail">' + esc(a.summary) + "</div>" : "") +
          '<div class="op-go">' + go + "</div>" +
          "</div>"
        );
      }).join("");

      Array.prototype.forEach.call(list.querySelectorAll(".op-open[data-order]"), function (btn) {
        btn.addEventListener("click", function () {
          var orderNo = btn.getAttribute("data-order");
          if (orderNo) C.nav.go("review", { order_no: orderNo });
        });
      });
    }

    async function loadActivity(username) {
      var seq = ++activitySeq;
      activity = [];
      renderChips(username);
      var list = document.getElementById("acct-op-list");
      if (list) list.innerHTML = '<div class="op-empty">加载中…</div>';
      try {
        var data = await C.http.get(
          "/api/v1/admin/workbench/accounts/" + encodeURIComponent(username) + "/activity",
          { limit: 50 }
        );
        if (seq !== activitySeq || !list || !list.isConnected) return;
        activity = (data && data.activity) || [];
      } catch (_) {
        if (seq !== activitySeq || !list || !list.isConnected) return;
        list.textContent = "活动加载失败，请刷新重试";
        return;
      }
      renderList();
    }

    Array.prototype.forEach.call(
      document.querySelectorAll("#acct-filter-chips .op-chip"),
      function (btn) {
        btn.addEventListener("click", function () {
          filter = btn.getAttribute("data-filter") || "all";
          Array.prototype.forEach.call(
            document.querySelectorAll("#acct-filter-chips .op-chip"),
            function (b) { b.classList.toggle("on", b === btn); }
          );
          renderList();
        });
      }
    );

    if (current) loadActivity(current);
  }

  /* ---------------- 注册 ---------------- */
  C.page("accounts", {
    title: "管理账号",
    mount: function (host, actionsEl) {
      injectStyle();
      els.host = host;
      els.actions = actionsEl;
      buildSkeleton();
      fillActions();

      // 行内操作委托
      host.addEventListener("click", function (ev) {
        var btn = ev.target.closest("[data-act]");
        if (!btn) return;
        var username = btn.getAttribute("data-username");
        var act = btn.getAttribute("data-act");
        var acc = findAccount(username);
        if (!acc) return;
        if (act === "pwd") openPasswordModal(acc);
        else if (act === "perm") openPermissionModal(acc);
        else if (act === "toggle") toggleAccount(acc);
        else if (act === "del") openDeleteModal(acc);
      });

      refresh();
    },
    onShow: function () {
      fillActions();
      refresh();
    },
  });
})();
