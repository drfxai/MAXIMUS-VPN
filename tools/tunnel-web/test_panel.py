"""Tests of the Maximus Tunnel web panel (app/src/main/assets/tunnel-web/panel.py): sign-in, rate limit,
sessions, CSRF, Host checks and the fixed action list, against a real HTTP server on loopback."""
import hashlib
import http.client
import importlib.util
import json
import os
import shutil
import tempfile
import threading
import unittest

ROOT = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "..", "app", "src", "main", "assets", "tunnel-web")
TOKEN = "a" * 24 + "B" * 24


def load_panel(tmp, extra=""):
    conf = os.path.join(tmp, "panel.env")
    with open(conf, "w") as f:
        f.write("BIND=127.0.0.1\nPORT=1\nTLS=0\nTOKEN_SHA256=%s\nALLOWED_HOSTS=127.0.0.1 localhost\nSTATE_DIR=%s\nTUNNEL_DIR=%s\n%s"
                % (hashlib.sha256(TOKEN.encode()).hexdigest(), tmp, tmp, extra))
    os.environ["MX_WEB_CONF"] = conf
    for name in ("index.html", "app.js", "app.css"):
        shutil.copy(os.path.join(ROOT, name), tmp)
    shutil.copy(os.path.join(ROOT, "panel.py"), tmp)
    spec = importlib.util.spec_from_file_location("mxpanel_%d" % id(tmp), os.path.join(tmp, "panel.py"))
    mod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(mod)
    return mod


class PanelTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.p = load_panel(self.tmp)
        self.calls = []
        self.p.status = lambda: {"ok": True}
        self.p.ACTIONS = {"restart": lambda: self.calls.append("restart") or True}
        self.srv = self.p.make_server("127.0.0.1", 0)
        self.port = self.srv.server_address[1]
        threading.Thread(target=self.srv.serve_forever, daemon=True).start()

    def tearDown(self):
        self.srv.shutdown()
        self.srv.server_close()
        shutil.rmtree(self.tmp, ignore_errors=True)

    def req(self, method, path, body=None, headers=None, host=None):
        c = http.client.HTTPConnection("127.0.0.1", self.port, timeout=10)
        h = {"Host": host or "127.0.0.1:%d" % self.port}
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            h["Content-Type"] = "application/json"
        h.update(headers or {})
        c.request(method, path, body=data, headers=h)
        r = c.getresponse()
        raw = r.read()
        c.close()
        try:
            j = json.loads(raw)
        except ValueError:
            j = None
        return r, j

    def login(self, token=TOKEN, ip_headers=None):
        r, j = self.req("POST", "/api/login", {"token": token}, ip_headers)
        cookie = (r.getheader("Set-Cookie") or "").split(";")[0]
        return r, j, cookie

    def test_static_pages_carry_security_headers(self):
        r, _ = self.req("GET", "/")
        self.assertEqual(200, r.status)
        self.assertIn("frame-ancestors 'none'", r.getheader("Content-Security-Policy"))
        self.assertIn("script-src 'self'", r.getheader("Content-Security-Policy"))
        self.assertEqual("DENY", r.getheader("X-Frame-Options"))
        self.assertEqual("no-store", r.getheader("Cache-Control"))
        self.assertEqual("maximus", r.getheader("Server").strip())

    def test_status_needs_a_session(self):
        r, _ = self.req("GET", "/api/status")
        self.assertEqual(401, r.status)

    def test_login_sets_strict_http_only_cookie(self):
        r, j, cookie = self.login()
        self.assertEqual(200, r.status)
        sc = r.getheader("Set-Cookie")
        self.assertIn("HttpOnly", sc)
        self.assertIn("SameSite=Strict", sc)
        self.assertTrue(len(j["csrf"]) >= 32)
        r, j = self.req("GET", "/api/status", headers={"Cookie": cookie})
        self.assertEqual(200, r.status)
        self.assertEqual({"ok": True}, j)

    def test_wrong_tokens_are_rate_limited(self):
        real = self.p.time.sleep
        self.p.time.sleep = lambda s: None
        self.addCleanup(setattr, self.p.time, "sleep", real)
        for _ in range(self.p.FAIL_PER_IP):
            r, _, _ = self.login("wrong-token")
            self.assertEqual(401, r.status)
        r, _, _ = self.login()  # even the right token waits out the window
        self.assertEqual(429, r.status)

    def test_actions_need_csrf_and_origin(self):
        _, j, cookie = self.login()
        r, _ = self.req("POST", "/api/action", {"action": "restart"}, {"Cookie": cookie})
        self.assertEqual(403, r.status)
        r, _ = self.req("POST", "/api/action", {"action": "restart"},
                        {"Cookie": cookie, "X-CSRF-Token": j["csrf"], "Origin": "http://evil.example"})
        self.assertEqual(403, r.status)
        self.assertEqual([], self.calls)
        r, _ = self.req("POST", "/api/action", {"action": "restart"},
                        {"Cookie": cookie, "X-CSRF-Token": j["csrf"], "Origin": "http://127.0.0.1:%d" % self.port})
        self.assertEqual(200, r.status)
        self.assertEqual(["restart"], self.calls)

    def test_unknown_actions_and_bodies_are_refused(self):
        _, j, cookie = self.login()
        h = {"Cookie": cookie, "X-CSRF-Token": j["csrf"]}
        r, _ = self.req("POST", "/api/action", {"action": "rm -rf /"}, h)
        self.assertEqual(400, r.status)
        r, _ = self.req("POST", "/api/action", {"action": "x" * 5000}, h)
        self.assertEqual(400, r.status)

    def test_unknown_host_is_refused(self):
        r, _ = self.req("GET", "/", host="rebind.example:%d" % self.port)
        self.assertEqual(421, r.status)

    def test_logout_ends_the_session(self):
        _, j, cookie = self.login()
        r, _ = self.req("POST", "/api/logout", {}, {"Cookie": cookie, "X-CSRF-Token": j["csrf"]})
        self.assertEqual(200, r.status)
        r, _ = self.req("GET", "/api/status", headers={"Cookie": cookie})
        self.assertEqual(401, r.status)

    def test_sessions_expire_and_are_capped(self):
        g = self.p.Guard(hashlib.sha256(TOKEN.encode()).hexdigest())
        sid, _ = g.login("1.1.1.1", TOKEN, now=1000)
        self.assertIsNotNone(g.session(sid, now=1000 + self.p.SESSION_IDLE - 1))
        self.assertIsNone(g.session(sid, now=1000 + 2 * self.p.SESSION_IDLE + 1))
        for i in range(self.p.MAX_SESSIONS + 5):
            g.login("1.1.1.1", TOKEN, now=5000 + i)
        self.assertLessEqual(len(g.sessions), self.p.MAX_SESSIONS)

    def test_refuses_to_start_without_a_token(self):
        tmp = tempfile.mkdtemp()
        try:
            with open(os.path.join(tmp, "panel.env"), "w") as f:
                f.write("PORT=8080\n")
            os.environ["MX_WEB_CONF"] = os.path.join(tmp, "panel.env")
            shutil.copy(os.path.join(ROOT, "panel.py"), tmp)
            spec = importlib.util.spec_from_file_location("mxpanel_empty", os.path.join(tmp, "panel.py"))
            mod = importlib.util.module_from_spec(spec)
            spec.loader.exec_module(mod)
            self.assertEqual(2, mod.main())
        finally:
            shutil.rmtree(tmp, ignore_errors=True)


class DiagnosticsTest(unittest.TestCase):
    """Crash-loop details, the autopilot state and the top-CPU list (no systemd, a fake /proc)."""

    def setUp(self):
        self.tmp = tempfile.mkdtemp()
        self.proc = os.path.join(self.tmp, "proc")
        os.makedirs(self.proc)
        self.ap = os.path.join(self.tmp, "ap-state.json")
        self.p = load_panel(self.tmp, "PROC=%s\nAUTOPILOT_STATE=%s\n" % (self.proc, self.ap))

    def tearDown(self):
        shutil.rmtree(self.tmp, ignore_errors=True)

    def _proc(self, pid, name, utime, stime, unit=""):
        d = os.path.join(self.proc, str(pid))
        os.makedirs(d, exist_ok=True)
        fields = ["S"] + ["0"] * 10 + [str(utime), str(stime)] + ["0"] * 10
        with open(os.path.join(d, "stat"), "w") as f:
            f.write("%d (%s) %s\n" % (pid, name, " ".join(fields)))
        with open(os.path.join(d, "cgroup"), "w") as f:
            f.write("0::/system.slice/%s\n" % unit if unit else "0::/user.slice\n")

    def test_top_processes_by_cpu(self):
        self._proc(10, "xray", 1000, 0, "maximus-tunnel.service")
        self._proc(11, "hysteria", 50, 0, "maximus-tunnel-hy.service")
        self._proc(12, "python3 (x)", 0, 0)
        a = self.p.proc_times()
        self._proc(10, "xray", 1000 + 160, 10, "maximus-tunnel.service")
        self._proc(11, "hysteria", 60, 0, "maximus-tunnel-hy.service")
        self._proc(12, "python3 (x)", 5, 0)
        b = self.p.proc_times()
        top = self.p.top_procs((0, a[1]), (400, b[1]), cores=2)
        self.assertEqual(["xray", "hysteria", "python3 (x)"], [r["name"] for r in top])
        self.assertEqual(85.0, top[0]["cpu"])          # 170 jiffies of 200 per core
        self.assertEqual("maximus-tunnel.service", top[0]["unit"])
        self.assertLessEqual(len(self.p.top_procs((0, a[1]), (400, b[1]), cores=2, n=1)), 1)

    def test_last_error_keeps_the_whole_fatal_line(self):
        long = "tunnel-hy: FATAL failed to initialize client: " + "x" * 300
        j = "\n".join(["tunnel-hy: starting", long,
                       "maximus-tunnel-hy.service: Main process exited, code=exited, status=1/FAILURE",
                       "maximus-tunnel-hy.service: Scheduled restart job, restart counter is at 321."])
        self.assertEqual(long, self.p.last_error("maximus-tunnel-hy", j))

    def test_unit_health_flags_a_crash_loop(self):
        def run(argv, timeout=20):
            if argv[0] == "systemctl":
                return 0, "NRestarts=321\nResult=exit-code\nSubState=auto-restart\n"
            return 0, "tunnel-hy: FATAL failed to initialize client\n"
        self.p.run = run
        h = self.p.unit_health({"maximus-tunnel": "active", "maximus-tunnel-hy": "activating", "maximus-tunnel-watch.timer": "inactive"})
        self.assertEqual(["maximus-tunnel-hy"], list(h))
        self.assertTrue(h["maximus-tunnel-hy"]["crashLoop"])
        self.assertEqual(321, h["maximus-tunnel-hy"]["restarts"])
        self.assertIn("FATAL failed to initialize", h["maximus-tunnel-hy"]["lastError"])

    def test_autopilot_state_is_passed_through(self):
        self.assertEqual({}, self.p.autopilot())
        with open(self.ap, "w") as f:
            json.dump({"current": "m-bal", "ts": 100, "families": {"udp": {"quarantined": True, "next_probe_s": 360}},
                       "paths": {"m-hytun": {"family": "quic", "crash": {"last_error": "FATAL x"}, "proxy": "secret"}}}, f)
        ap = self.p.autopilot()
        self.assertEqual("m-bal", ap["current"])
        self.assertTrue(ap["families"]["udp"]["quarantined"])
        self.assertEqual("FATAL x", ap["paths"]["m-hytun"]["crash"]["last_error"])
        self.assertNotIn("proxy", ap["paths"]["m-hytun"])


if __name__ == "__main__":
    unittest.main()
