"use strict";
(function () {
  var T = {
    en: { signin: "Sign in", signinText: "Paste the token the MAXIMUS VPN app shows for this tunnel.", logout: "Sign out",
      latency: "Latency", throughput: "Throughput", server: "Iran server", watchdog: "Watchdog", paths: "Paths",
      services: "Services", actions: "Actions", speedtest: "Speed test", checkNow: "Check now", restart: "Restart tunnel",
      logs: "Logs", load: "Load", appOnly: "Moving ports, updating and removing the tunnel change both servers, so they stay in the app.",
      wrong: "Wrong token", limited: "Too many attempts. Wait 10 minutes.", confirm: "Restart the tunnel? Connections drop for a few seconds.",
      running: "Running…", passing: "passing", failing: "failing", waiting: "waiting", restarts: "restarts", cpu: "CPU", ram: "RAM",
      load1: "Load", uptime: "Up", disk: "Disk", pick: "in use", down: "Download", up: "Upload", idle: "Idle", loaded: "Under load",
      failover: "BackPack failover active", lastRotation: "Last port change", copyAll: "Copy all", copy: "Copy", copied: "Copied", fAll: "All", fErr: "Errors", fWarn: "Warnings", fAp: "Quarantine",
      logHint: "Tap a line to see all of it.", topCpu: "Top CPU", crashLoop: "crash-looping", restartsN: "restarts", lastError: "Last error",
      quarantined: "quarantined", nextProbe: "next probe in", familyDown: "family quarantined", via: "via", held: "held with its family",
      warning: "warning", stopped: "stopped, retry in" },
    fa: { signin: "ورود", signinText: "توکنی را که اپ MAXIMUS VPN برای این تونل نشان می‌دهد وارد کنید.", logout: "خروج",
      latency: "تأخیر", throughput: "سرعت عبور", server: "سرور ایران", watchdog: "نگهبان", paths: "مسیرها",
      services: "سرویس‌ها", actions: "کارها", speedtest: "تست سرعت", checkNow: "بررسی الان", restart: "راه‌اندازی دوباره تونل",
      logs: "لاگ‌ها", load: "نمایش", appOnly: "جابه‌جایی پورت‌ها، به‌روزرسانی و حذف تونل هر دو سرور را تغییر می‌دهند و فقط در اپ انجام می‌شوند.",
      wrong: "توکن اشتباه است", limited: "تلاش‌های زیاد. ۱۰ دقیقه صبر کنید.", confirm: "تونل دوباره راه‌اندازی شود؟ اتصال‌ها چند ثانیه قطع می‌شوند.",
      running: "در حال اجرا…", passing: "سالم", failing: "خطا", waiting: "در انتظار", restarts: "بار راه‌اندازی", cpu: "پردازنده", ram: "رم",
      load1: "بار", uptime: "روشن", disk: "دیسک", pick: "در حال استفاده", down: "دانلود", up: "آپلود", idle: "بی‌بار", loaded: "زیر بار",
      failover: "مسیر پشتیبان BackPack فعال است", lastRotation: "آخرین تغییر پورت", copyAll: "کپی همه", copy: "کپی", copied: "کپی شد", fAll: "همه", fErr: "خطاها", fWarn: "هشدارها", fAp: "قرنطینه",
      logHint: "برای دیدن کامل هر خط روی آن بزنید.", topCpu: "پرمصرف‌ترین پردازش‌ها", crashLoop: "در چرخهٔ کرش", restartsN: "بار راه‌اندازی", lastError: "آخرین خطا",
      quarantined: "قرنطینه", nextProbe: "بررسی بعدی تا", familyDown: "کل خانواده قرنطینه است", via: "با", held: "همراه خانواده‌اش متوقف",
      warning: "هشدار", stopped: "متوقف شد، تلاش دوباره تا" },
    ru: { signin: "Войти", signinText: "Вставьте токен, который приложение MAXIMUS VPN показывает для этого туннеля.", logout: "Выйти",
      latency: "Задержка", throughput: "Скорость", server: "Сервер в Иране", watchdog: "Сторож", paths: "Пути",
      services: "Службы", actions: "Действия", speedtest: "Тест скорости", checkNow: "Проверить", restart: "Перезапустить туннель",
      logs: "Журнал", load: "Показать", appOnly: "Смена портов, обновление и удаление туннеля меняют оба сервера, поэтому они остаются в приложении.",
      wrong: "Неверный токен", limited: "Слишком много попыток. Подождите 10 минут.", confirm: "Перезапустить туннель? Соединения прервутся на несколько секунд.",
      running: "Выполняется…", passing: "в норме", failing: "ошибки", waiting: "ожидание", restarts: "перезапусков", cpu: "ЦП", ram: "ОЗУ",
      load1: "Нагрузка", uptime: "Работает", disk: "Диск", pick: "используется", down: "Загрузка", up: "Отдача", idle: "Без нагрузки", loaded: "Под нагрузкой",
      failover: "Резерв BackPack активен", lastRotation: "Последняя смена портов", copyAll: "Копировать всё", copy: "Копировать", copied: "Скопировано", fAll: "Все", fErr: "Ошибки", fWarn: "Предупреждения", fAp: "Карантин",
      logHint: "Нажмите на строку, чтобы увидеть её целиком.", topCpu: "Топ по ЦП", crashLoop: "цикл падений", restartsN: "перезапусков", lastError: "Последняя ошибка",
      quarantined: "карантин", nextProbe: "следующая проверка через", familyDown: "семейство на карантине", via: "через", held: "ждёт вместе с семейством",
      warning: "предупреждение", stopped: "остановлена, повтор через" }
  };
  var lang = (localStorage.getItem("mx_lang") || (navigator.language || "en").slice(0, 2));
  if (!T[lang]) lang = "en";
  var csrf = "";
  function t(k) { return (T[lang] && T[lang][k]) || T.en[k] || k; }
  function el(id) { return document.getElementById(id); }
  function text(node, v) { node.textContent = v; return node; }
  function make(tag, cls, v) { var n = document.createElement(tag); if (cls) n.className = cls; if (v !== undefined) n.textContent = v; return n; }
  function clear(n) { while (n.firstChild) n.removeChild(n.firstChild); }

  function applyLang() {
    document.documentElement.lang = lang;
    document.documentElement.dir = lang === "fa" ? "rtl" : "ltr";
    el("lang").value = lang;
    Array.prototype.forEach.call(document.querySelectorAll("[data-t]"), function (n) { n.textContent = t(n.getAttribute("data-t")); });
  }

  function api(method, path, body) {
    var opts = { method: method, credentials: "same-origin", headers: {} };
    if (body !== undefined) { opts.headers["Content-Type"] = "application/json"; opts.body = JSON.stringify(body); }
    if (method !== "GET") opts.headers["X-CSRF-Token"] = csrf;
    return fetch(path, opts).then(function (r) { return r.json().then(function (j) { j._status = r.status; return j; }); });
  }

  function bytes(b) {
    if (b == null) return "—";
    var u = ["B", "KB", "MB", "GB", "TB"], i = 0;
    while (b >= 1024 && i < u.length - 1) { b /= 1024; i++; }
    return (i ? b.toFixed(1) : b) + " " + u[i];
  }
  function bits(bps) {
    if (bps == null) return "—";
    if (bps >= 1e6) return (bps / 1e6).toFixed(1) + " Mbps";
    if (bps >= 1e3) return (bps / 1e3).toFixed(0) + " kbps";
    return bps + " bps";
  }
  function ago(ts) {
    if (!ts) return "—";
    var s = Math.max(0, Math.floor(Date.now() / 1000 - ts));
    return s < 60 ? s + " s" : s < 3600 ? Math.floor(s / 60) + " min" : Math.floor(s / 3600) + " h";
  }

  function chart(svg, values, color) {
    clear(svg);
    var pts = values.filter(function (v) { return v != null; });
    if (pts.length < 2) return;
    var max = Math.max.apply(null, pts) || 1, n = values.length, d = "", started = false;
    values.forEach(function (v, i) {
      if (v == null) { started = false; return; }
      var x = (i / (n - 1)) * 300, y = 58 - (v / max) * 54;
      d += (started ? "L" : "M") + x.toFixed(1) + " " + y.toFixed(1);
      started = true;
    });
    var p = document.createElementNS("http://www.w3.org/2000/svg", "path");
    p.setAttribute("d", d); p.setAttribute("fill", "none"); p.setAttribute("stroke", color); p.setAttribute("stroke-width", "1.6");
    svg.appendChild(p);
  }

  function render(s) {
    var h = s.history || [];
    var last = h.length ? h[h.length - 1] : null;
    text(el("lat"), last && last.ms != null ? last.ms + " ms" : "—");
    chart(el("latChart"), h.map(function (x) { return x.ms; }), "#60a5fa");
    var rates = [];
    for (var i = 1; i < h.length; i++) {
      var dt = h[i].t - h[i - 1].t, du = (h[i].up + h[i].down) - (h[i - 1].up + h[i - 1].down);
      rates.push(dt > 0 && du >= 0 ? (du * 8) / dt : null);
    }
    text(el("thr"), rates.length && rates[rates.length - 1] != null ? bits(Math.round(rates[rates.length - 1])) : "—");
    chart(el("thrChart"), rates, "#34d399");

    var sys = s.system || {}, box = el("sys");
    clear(box);
    var mem = sys.memTotalKb ? Math.round(100 - (100 * sys.memAvailKb) / sys.memTotalKb) : 0;
    [[t("cpu"), (sys.cpu || 0) + "% · " + (sys.cores || 1) + " cores"], [t("ram"), mem + "%"], [t("load1"), (sys.load || []).join(" ")],
     [t("disk"), bytes(sys.diskFree) + " / " + bytes(sys.diskTotal)], [t("uptime"), ago(s.time - (sys.uptime || 0))],
     ["rx/tx", bytes((s.net || {}).rx) + " / " + bytes((s.net || {}).tx)]].forEach(function (r) {
      var row = make("div", "kv"); row.appendChild(make("span", "muted", r[0])); row.appendChild(make("span", "", r[1])); box.appendChild(row);
    });

    var top = sys.top || [];
    if (top.length) {
      box.appendChild(make("div", "label", t("topCpu")));
      var tt = make("table", "top");
      top.forEach(function (p) {
        var tr = make("tr");
        tr.appendChild(make("td", "", p.name + (p.unit ? " · " + p.unit.replace(/\.service$/, "") : "")));
        tr.appendChild(make("td", "num", p.cpu + "%"));
        tt.appendChild(tr);
      });
      box.appendChild(tt);
    }

    var w = s.watch || {}, wb = el("watch");
    clear(wb);
    var state = w.state === "ok" ? t("passing") : w.state === "fail" ? t("failing") + " (" + w.fails + ")" : t("waiting");
    wb.appendChild(make("div", w.state === "fail" ? "bad" : "good", state + " · " + ago(w.at)));
    wb.appendChild(make("div", "muted", (w.restarts || []).length + " " + t("restarts")));
    (w.restarts || []).slice(-5).reverse().forEach(function (ts) { wb.appendChild(make("div", "muted small", new Date(ts * 1000).toLocaleString())); });
    if (w.failover === "on") wb.appendChild(make("div", "warn", t("failover")));
    wb.appendChild(make("div", "muted small", t("lastRotation") + ": " + ago(s.rotatedAt)));

    var tb = el("paths");
    clear(tb);
    Object.keys(s.traffic || {}).sort().forEach(function (tag) {
      var tr = make("tr"), v = s.traffic[tag];
      tr.appendChild(make("td", tag === s.balancer ? "good" : "", tag + (tag === s.balancer ? " · " + t("pick") : "")));
      tr.appendChild(make("td", "num", "↑ " + bytes(v.up)));
      tr.appendChild(make("td", "num", "↓ " + bytes(v.down)));
      tb.appendChild(tr);
    });

    var sv = el("svc");
    clear(sv);
    var ok = true;
    Object.keys(s.services || {}).forEach(function (u) {
      var st = s.services[u];
      if (st === "off") return;
      if (st !== "active") ok = false;
      sv.appendChild(make("span", "chip " + (st === "active" ? "good" : "bad"), u.replace("maximus-", "") + " · " + st));
    });
    var se = el("svcErr");
    clear(se);
    Object.keys(s.units || {}).forEach(function (u) {
      var h = s.units[u];
      if (!h.crashLoop && !h.lastError) return;
      var head = u.replace("maximus-", "") + (h.crashLoop ? " · " + t("crashLoop") : "") + " · " + h.restarts + " " + t("restartsN");
      se.appendChild(make("div", h.crashLoop ? "bad small" : "warn small", head));
      if (h.lastError) se.appendChild(make("div", "errline", t("lastError") + ": " + h.lastError));
    });
    renderAutopilot(s.autopilot || {});
    el("health").className = "dot " + (ok && last && last.ms != null ? "on" : "off");
    text(el("sub"), (s.balancer || "") + "  " + (s.ports || []).join(" "));

    var sp = s.speed || {}, out = el("speed");
    if (sp.running) text(out, t("running"));
    else if (sp.at) text(out, sp.error ? sp.error : t("idle") + " " + (sp.idleMs != null ? sp.idleMs + " ms" : "—") + " · " + t("loaded") + " " +
      (sp.loadedMs != null ? sp.loadedMs + " ms" : "—") + " · " + t("down") + " " + bits(sp.downBps) + " · " + t("up") + " " + bits(sp.upBps));
  }

  function dur(sec) {
    sec = Math.max(0, Math.round(sec || 0));
    return sec < 120 ? sec + " s" : sec < 5400 ? Math.round(sec / 60) + " min" : (sec / 3600).toFixed(1) + " h";
  }

  function renderAutopilot(ap) {
    var box = el("apPaths");
    clear(box);
    var paths = ap.paths || {};
    var tags = Object.keys(paths).sort();
    if (!tags.length) return;
    Object.keys(ap.families || {}).forEach(function (c) {
      var f = ap.families[c];
      if (f.quarantined) box.appendChild(make("div", "warn small", c.toUpperCase() + " " + t("familyDown") + " · " + t("nextProbe") + " " +
        dur(f.next_probe_s) + (f.representative ? " " + t("via") + " " + f.representative : "")));
    });
    var tb = make("table");
    tags.forEach(function (tag) {
      var p = paths[tag], st, cls = "";
      if (p.crash) { st = t("crashLoop") + (p.crash.stopped ? " · " + t("stopped") + " " + dur(p.crash.retry_at - ap.ts) : ""); cls = "bad"; }
      else if (p.family_hold) { st = t("held"); cls = "warn"; }
      else if (p.quarantined_s > 0) { st = t("quarantined") + " · " + t("nextProbe") + " " + dur(p.quarantined_s); cls = "warn"; }
      else if (p.last_bulk_verdict === "degraded") { st = t("warning") + " · " + Math.round((p.reliability || 0) * 100) + "%"; cls = "warn"; }
      else { st = tag === ap.current ? t("pick") : Math.round((p.score || 0) / 1000) + "k"; cls = tag === ap.current ? "good" : ""; }
      var tr = make("tr");
      tr.appendChild(make("td", cls, tag + (p.family ? " · " + p.family : "")));
      tr.appendChild(make("td", "num " + cls, st));
      tb.appendChild(tr);
      var detail = p.crash ? (p.crash.last_error ? t("lastError") + " (" + (p.unit || "") + "): " + p.crash.last_error : "") :
        (p.last_bulk_verdict === "degraded" && p.last_bulk_reason ? p.last_bulk_reason : "");
      if (detail) {
        var dr = make("tr"), td = make("td", "", "");
        td.colSpan = 2; td.appendChild(make("div", p.crash ? "errline" : "muted small", detail));
        dr.appendChild(td); tb.appendChild(dr);
      }
    });
    box.appendChild(tb);
  }

  // Logs: every line whole (tap to expand), per-line and whole-list copy, filter chips.
  var logLines = [], logFilter = "all";
  var RE_ERR = /\b(FATAL|fatal|panic|ERROR|error|Error|FAILED|failed|Failed|crash-looping)\b/;
  var RE_WARN = /\b(WARN|WARNING|warn|warning|Warning|below target|inconclusive)\b/;
  var RE_AP = /(quarantin|family|backoff|crash-loop|answers again|retry)/i;
  function kind(l) { return RE_ERR.test(l) ? "err" : RE_WARN.test(l) ? "warn" : ""; }
  function keep(l) {
    if (logFilter === "err") return kind(l) === "err";
    if (logFilter === "warn") return kind(l) === "warn";
    if (logFilter === "ap") return RE_AP.test(l);
    return true;
  }
  function copyText(v, btn) {
    var done = function () { if (btn) { var o = btn.textContent; btn.textContent = t("copied"); setTimeout(function () { btn.textContent = o; }, 1200); } };
    if (navigator.clipboard && window.isSecureContext) { navigator.clipboard.writeText(v).then(done, function () { fallbackCopy(v); done(); }); return; }
    fallbackCopy(v); done();
  }
  function fallbackCopy(v) {
    var ta = document.createElement("textarea");
    ta.value = v; ta.setAttribute("readonly", ""); ta.style.position = "fixed"; ta.style.opacity = "0";
    document.body.appendChild(ta); ta.select();
    try { document.execCommand("copy"); } catch (e) { /* nothing else to try */ }
    document.body.removeChild(ta);
  }
  function renderLogs() {
    var box = el("logs");
    clear(box);
    logLines.filter(keep).forEach(function (l) {
      var row = make("div", "logrow " + kind(l));
      row.appendChild(make("span", "msg", l));
      var b = make("button", "copy", t("copy"));
      b.type = "button";
      b.addEventListener("click", function (e) { e.stopPropagation(); copyText(l, b); });
      row.appendChild(b);
      row.title = l;
      row.addEventListener("click", function () { row.classList.toggle("open"); });
      box.appendChild(row);
    });
  }

  var timer = null;
  function refresh() {
    api("GET", "/api/status").then(function (s) {
      if (s._status === 401) return showLogin();
      render(s);
    }).catch(function () {});
  }
  function showDash() {
    el("login").classList.add("hidden"); el("dash").classList.remove("hidden"); el("logout").classList.remove("hidden");
    refresh(); if (!timer) timer = setInterval(refresh, 10000);
  }
  function showLogin() {
    if (timer) { clearInterval(timer); timer = null; }
    el("dash").classList.add("hidden"); el("logout").classList.add("hidden"); el("login").classList.remove("hidden");
  }
  function login(token) {
    return api("POST", "/api/login", { token: token }).then(function (r) {
      if (r._status === 200) { csrf = r.csrf; text(el("loginError"), ""); showDash(); }
      else text(el("loginError"), r._status === 429 ? t("limited") : t("wrong"));
    });
  }

  document.addEventListener("DOMContentLoaded", function () {
    applyLang();
    el("lang").addEventListener("change", function () { lang = el("lang").value; localStorage.setItem("mx_lang", lang); applyLang(); });
    el("loginForm").addEventListener("submit", function (e) { e.preventDefault(); login(el("token").value); el("token").value = ""; });
    el("logout").addEventListener("click", function () { api("POST", "/api/logout", {}).then(showLogin); });
    Array.prototype.forEach.call(document.querySelectorAll("[data-action]"), function (b) {
      b.addEventListener("click", function () {
        if (b.getAttribute("data-confirm") && !window.confirm(t("confirm"))) return;
        b.disabled = true;
        api("POST", "/api/action", { action: b.getAttribute("data-action") }).then(function () { b.disabled = false; refresh(); });
      });
    });
    el("logBtn").addEventListener("click", function () {
      api("GET", "/api/logs?unit=" + encodeURIComponent(el("logUnit").value)).then(function (r) { logLines = r.lines || []; renderLogs(); });
    });
    el("logCopyAll").addEventListener("click", function () { copyText(logLines.filter(keep).join("\n"), el("logCopyAll")); });
    Array.prototype.forEach.call(document.querySelectorAll("#logFilter [data-f]"), function (c) {
      c.addEventListener("click", function () {
        logFilter = c.getAttribute("data-f");
        Array.prototype.forEach.call(document.querySelectorAll("#logFilter [data-f]"), function (o) { o.classList.toggle("on", o === c); });
        renderLogs();
      });
    });
    // The app opens the panel as http://127.0.0.1:PORT/#t=TOKEN; the fragment never reaches the server.
    var m = /(?:^#|&)t=([A-Za-z0-9]{16,128})/.exec(location.hash);
    if (m) { history.replaceState(null, "", location.pathname); login(m[1]); return; }
    api("GET", "/api/session").then(function (r) { if (r.signedIn) { csrf = r.csrf; showDash(); } else showLogin(); });
  });
})();
