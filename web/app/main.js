/* ============================================================
 * 食堂账目后台 · 启动与外壳装配
 * 负责登录态校验、登录/退出、导航切换与当前用户展示。
 * 四个业务页面由 page-*.js 注册，本文件不实现业务。
 * ============================================================ */
(function () {
  "use strict";

  var C = window.Canteen;

  function $(id) { return document.getElementById(id); }

  function showLogin(message) {
    var appView = $("app-view");
    var loginView = $("login-view");
    if (appView) appView.hidden = true;
    if (loginView) loginView.hidden = false;
    var err = $("login-error");
    if (err) err.textContent = message || "";
    var pwd = $("login-password");
    if (pwd) { pwd.value = ""; pwd.type = "password"; }
    var toggle = $("login-password-toggle");
    toggle.setAttribute("aria-pressed", "false");
    toggle.setAttribute("aria-label", "显示密码");
  }

  function applyUser(user) {
    if (!user) return;
    var label = $("user-label");
    var role = $("user-role");
    var avatar = $("user-avatar");
    var name = user.display_name || user.username || "管理员";
    if (label) label.textContent = name;
    if (role) role.textContent = user.role === "admin" ? "管理员" : (user.role || "");
    if (avatar) avatar.textContent = name.charAt(0) || "管";
  }

  function enterApp() {
    var loginView = $("login-view");
    var appView = $("app-view");
    if (loginView) loginView.hidden = true;
    if (appView) appView.hidden = false;
    applyUser(C.auth.user);
    C.nav.go("review");
  }

  async function onLogin(ev) {
    ev.preventDefault();
    var username = $("login-username").value.trim();
    var password = $("login-password").value;
    var errEl = $("login-error");
    var submitBtn = $("login-submit");
    errEl.textContent = "";
    if (!username || !password) {
      errEl.textContent = "请输入账号和密码";
      return;
    }
    submitBtn.disabled = true;
    try {
      var user = await C.auth.login(username, password);
      var me = await C.auth.me();
      if (me) {
        // 以 me 返回的最新身份为准
        C.auth.user = me;
        user = me;
      }
      if (!user || user.role !== "admin") {
        await C.auth.logout();
        showLogin("本后台仅管理员账号可进入");
        return;
      }
      $("login-password").value = "";
      enterApp();
    } catch (err) {
      if (C.auth.user) await C.auth.logout();
      errEl.textContent = err.message || "登录失败";
    } finally {
      submitBtn.disabled = false;
    }
  }

  async function onLogout() {
    $("logout-btn").disabled = true;
    await C.auth.logout();
    location.reload();
  }

  function togglePasswordVisibility() {
    var input = $("login-password");
    var btn = $("login-password-toggle");
    if (!input || !btn) return;
    var show = input.type === "password";
    input.type = show ? "text" : "password";
    btn.setAttribute("aria-pressed", String(show));
    btn.setAttribute("aria-label", show ? "隐藏密码" : "显示密码");
  }

  function bindNav() {
    var items = document.querySelectorAll(".nav-item[data-page]");
    Array.prototype.forEach.call(items, function (item) {
      var go = function () { C.nav.go(item.getAttribute("data-page")); };
      item.addEventListener("click", go);
      item.addEventListener("keydown", function (ev) {
        if (ev.key === "Enter" || ev.key === " ") {
          ev.preventDefault();
          go();
        }
      });
    });
  }

  async function bootstrap() {
    bindNav();
    $("login-form").addEventListener("submit", onLogin);
    $("login-password-toggle").addEventListener("click", togglePasswordVisibility);
    $("logout-btn").addEventListener("click", onLogout);

    // 401 兜底：回到登录页
    C._hooks.onUnauthorized = function (message) {
      if (!$("app-view").hidden) {
        showLogin(message);
        location.reload();
      } else showLogin(message);
    };
    // 会话只存在当前文档内，首次加载时没有可供验证的令牌。
    showLogin();

  }

  // 未捕获 Promise 错误兜底提示；401 已由 http 层处理，不再重复 toast
  window.addEventListener("unhandledrejection", function (ev) {
    var err = ev.reason;
    if (err && err.status === 401) return;
    C.ui.toast(err && err.message ? err.message : "操作失败，请稍后重试", "err");
  });

  if (document.readyState === "loading") {
    document.addEventListener("DOMContentLoaded", bootstrap);
  } else {
    bootstrap();
  }
})();
