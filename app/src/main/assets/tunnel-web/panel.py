#!/usr/bin/env python3
# Maximus Tunnel web panel (part of MAXIMUS VPN, AGPL-3.0).
#
# A small, dependency-free dashboard for the Iran side of a Maximus Tunnel. The app installs it
# with the tunnel (TunnelWeb in the app) and keeps its settings in /etc/maximus/tunnel-web/panel.env.
#
# Security model (see docs in the app's TunnelWeb):
#   * listens on 127.0.0.1 by default; the app reaches it through an SSH port forward. Public mode
#     serves HTTPS only (self-signed certificate made on the server, fingerprint shown in the app);
#   * one sign-in token, made on the phone; only its SHA-256 is stored here;
#   * failed sign-ins are rate limited per address and in total; sessions are random 256-bit ids in
#     an HttpOnly, SameSite=Strict cookie that expire after 1 h idle / 12 h total;
#   * every state-changing request needs the session's CSRF token in a header, a JSON body and a
#     matching Origin; the Host header must be one the app configured (DNS rebinding);
#   * actions are a fixed list mapped to fixed commands (no shell, no user input reaches a command).
import hashlib
import hmac
import http.server
import json
import os
import re
import secrets
import socketserver
import ssl
import subprocess
import sys
import threading
import time
import urllib.parse

VERSION = "2"
CONF_PATH = os.environ.get("MX_WEB_CONF", "/etc/maximus/tunnel-web/panel.env")

SESSION_IDLE = 3600
SESSION_MAX = 12 * 3600
MAX_SESSIONS = 16
FAIL_WINDOW = 600
FAIL_PER_IP = 5
FAIL_TOTAL = 50
MAX_BODY = 4096
HISTORY_MAX = 2880
SAMPLE_EVERY = 30
PROBE_URL = "https://www.gstatic.com/generate_204"
SPEED_DOWN = "https://speed.cloudflare.com/__down?bytes=%d"
SPEED_UP = "https://speed.cloudflare.com/__up"
TAG = re.compile(r"^(t-|fw-)[a-z0-9-]{1,40}$")


def load_conf(path):
    conf = {}
    try:
        with open(path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line or line.startswith("#") or "=" not in line:
                    continue
                k, v = line.split("=", 1)
                conf[k.strip()] = v.strip().strip('"')
    except OSError:
        pass
    return conf


CONF = load_conf(CONF_PATH)


def conf(key, default=""):
    return CONF.get(key, default)


TUNNEL_DIR = conf("TUNNEL_DIR", "/etc/maximus/tunnel")
XRAY = conf("XRAY", "/usr/local/lib/maximus/tunnel/xray")
WATCH_SCRIPT = conf("WATCH", "/usr/local/lib/maximus/tunnel-watch")
STATE_DIR = conf("STATE_DIR", "/var/lib/maximus-tunnel-web")
WATCH_STATE = "/run/maximus-tunnel-watch"
AUTOPILOT_STATE = conf("AUTOPILOT_STATE", "/run/maximus-autopilot/state.json")
PROC = conf("PROC", "/proc")


# --------------------------------------------------------------------------- commands

def run(argv, timeout=20):
    """Runs a fixed command (never through a shell); returns (exit code, stdout)."""
    try:
        p = subprocess.run(argv, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=timeout, check=False)
        return p.returncode, p.stdout.decode("utf-8", "replace")
    except (OSError, subprocess.SubprocessError):
        return 127, ""


def read(path, default=""):
    try:
        with open(path, encoding="utf-8") as f:
            return f.read().strip()
    except OSError:
        return default


def api_port():
    for line in read(os.path.join(TUNNEL_DIR, "rotate.env")).splitlines():
        if line.startswith("API="):
            v = line[4:].strip()
            if v.isdigit():
                return v
    return ""


def watch_port():
    for line in read(os.path.join(TUNNEL_DIR, "watch.env")).splitlines():
        if line.startswith("PORT="):
            v = line[5:].strip()
            if v.isdigit():
                return v
    return ""


UNITS = ["maximus-tunnel", "maximus-tunnel-hy", "maximus-spoof", "maximus-tunnel-watch.timer",
         "maximus-tunnel-rotate.timer", "backpack-maximus-bp", "backpack-maximus-bp-backup"]


def services():
    out = {}
    for u in UNITS:
        _, state = run(["systemctl", "is-active", u], 5)
        state = state.strip() or "unknown"
        if state != "active":
            code, _ = run(["systemctl", "is-enabled", "--quiet", u], 5)
            if code != 0:
                state = "off"
        out[u] = state
    return out


CRASH_RESTARTS = 5
ANSI = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")
FATAL = re.compile(r"\b(FATAL|fatal|panic|PANIC)\b")
ERROR = re.compile(r"\b(ERROR|error|Error|failed|FAILED|Failed)\b")


def last_error(unit, journal=None):
    """The unit's last fatal (else error) line from its own output, whole, without systemd's bookkeeping."""
    if journal is None:
        _, journal = run(["journalctl", "-u", unit, "-n", "120", "-o", "cat", "--no-pager"], 15)
    lines = [ANSI.sub("", l).strip() for l in journal.splitlines()]
    own = [l for l in lines if l and not l.startswith(unit + ".service:")
           and not l.startswith(("Started ", "Stopped ", "Starting ", "Stopping ")) and "Scheduled restart job" not in l]
    for pat in (FATAL, ERROR):
        for l in reversed(own):
            if pat.search(l):
                return l[:2000]
    return own[-1][:2000] if own else ""


def unit_health(states):
    """Crash-loop details of units that are not simply active: restarts, systemd's result, last error line."""
    out = {}
    for u, st in states.items():
        if st in ("active", "off") or u.endswith(".timer"):
            continue
        _, show = run(["systemctl", "show", u, "-p", "NRestarts", "-p", "Result", "-p", "SubState"], 5)
        kv = dict(l.split("=", 1) for l in show.splitlines() if "=" in l)
        n = int(kv.get("NRestarts", "0") or 0) if (kv.get("NRestarts", "0") or "0").isdigit() else 0
        looping = n >= CRASH_RESTARTS or kv.get("Result") == "start-limit-hit" or kv.get("SubState") == "auto-restart"
        out[u] = {"restarts": n, "result": kv.get("Result", ""), "sub": kv.get("SubState", ""),
                  "crashLoop": looping, "lastError": last_error(u)}
    return out


def autopilot():
    """What maximus-autopilot (scripts/tunnel-autopilot) reports on this relay, when it runs here."""
    try:
        with open(AUTOPILOT_STATE, encoding="utf-8") as f:
            st = json.load(f)
    except (OSError, ValueError):
        return {}
    if not isinstance(st, dict) or not isinstance(st.get("paths"), dict):
        return {}
    keep = ("family", "class", "score", "live", "quarantined_s", "quarantine_step", "family_hold", "unit",
            "crash", "last_bulk_verdict", "last_bulk_reason", "reliability")
    return {"current": st.get("current"), "ts": st.get("ts"), "families": st.get("families") or {},
            "paths": {t: {k: v.get(k) for k in keep} for t, v in st["paths"].items() if isinstance(v, dict)}}


def proc_times():
    """(total jiffies, {pid: (jiffies, name, unit)}) for every process."""
    total, _ = cpu_times()
    procs = {}
    try:
        pids = [d for d in os.listdir(PROC) if d.isdigit()]
    except OSError:
        return total, procs
    for pid in pids:
        raw = read(os.path.join(PROC, pid, "stat"))
        r = raw.rfind(")")
        if r < 0:
            continue
        name = raw[raw.find("(") + 1:r]
        f = raw[r + 2:].split()
        if len(f) < 13 or not f[11].isdigit() or not f[12].isdigit():
            continue
        unit = ""
        for line in read(os.path.join(PROC, pid, "cgroup")).splitlines():
            m = re.search(r"/([A-Za-z0-9@_.:-]+\.service)", line)
            if m:
                unit = m.group(1)
        procs[int(pid)] = (int(f[11]) + int(f[12]), name[:40], unit)
    return total, procs


def top_procs(prev, cur, cores, n=5):
    """Top n processes by CPU between two proc_times() samples, in % of one core (like top)."""
    t0, p0 = prev
    t1, p1 = cur
    span = (t1 - t0) / max(1, cores)
    if span <= 0:
        return []
    rows = []
    for pid, (j, name, unit) in p1.items():
        if pid in p0 and j >= p0[pid][0]:
            pct = 100.0 * (j - p0[pid][0]) / span
            if pct > 0:
                rows.append({"pid": pid, "name": name, "unit": unit, "cpu": round(pct, 1)})
    rows.sort(key=lambda r: -r["cpu"])
    return rows[:n]


def traffic():
    port = api_port()
    if not port:
        return {}
    code, out = run([XRAY, "api", "statsquery", "--server=127.0.0.1:" + port], 10)
    if code != 0:
        return {}
    try:
        stats = json.loads(out).get("stat", [])
    except ValueError:
        return {}
    result = {}
    for s in stats:
        parts = str(s.get("name", "")).split(">>>")
        if len(parts) != 4 or not TAG.match(parts[1]):
            continue
        entry = result.setdefault(parts[1], {"up": 0, "down": 0})
        entry["up" if parts[3] == "uplink" else "down"] = int(s.get("value", 0) or 0)
    return result


def balancer():
    port = api_port()
    if not port:
        return ""
    code, out = run([XRAY, "api", "bi", "--server=127.0.0.1:" + port, "abroad"], 10)
    m = re.search(r"t-[a-z0-9-]{1,40}", out) if code == 0 else None
    return m.group(0) if m else ""


def watch():
    last = read(os.path.join(WATCH_STATE, "last"), "waiting").split()
    restarts = [int(x) for x in read(os.path.join(WATCH_STATE, "restarts")).split() if x.isdigit()]
    failover = read(os.path.join(WATCH_STATE, "failover")).split()
    return {
        "state": last[0] if last else "waiting",
        "at": int(last[1]) if len(last) > 1 and last[1].isdigit() else 0,
        "fails": int(last[2]) if len(last) > 2 and last[2].isdigit() else 0,
        "restarts": restarts[-20:],
        "failover": failover[0] if failover else "",
    }


def cpu_times():
    line = read("/proc/stat").splitlines()[0:1]
    if not line:
        return 0, 0
    v = [int(x) for x in line[0].split()[1:9] if x.isdigit()]
    if len(v) < 5:
        return 0, 0
    return sum(v), v[3] + v[4]


def sysinfo(prev_cpu=None):
    mem = {}
    for line in read("/proc/meminfo").splitlines():
        k, _, rest = line.partition(":")
        if k in ("MemTotal", "MemAvailable"):
            mem[k] = int(rest.split()[0])
    total, idle = cpu_times()
    cpu = 0
    if prev_cpu and total > prev_cpu[0]:
        cpu = int(100 * (1 - (idle - prev_cpu[1]) / (total - prev_cpu[0])))
    st = os.statvfs("/")
    return {
        "load": read("/proc/loadavg").split()[:3],
        "memTotalKb": mem.get("MemTotal", 0),
        "memAvailKb": mem.get("MemAvailable", 0),
        "uptime": int(float(read("/proc/uptime", "0").split()[0])),
        "diskTotal": st.f_blocks * st.f_frsize,
        "diskFree": st.f_bavail * st.f_frsize,
        "cpu": max(0, min(100, cpu)),
        "cores": os.cpu_count() or 1,
    }, (total, idle)


def net_bytes():
    rx = tx = 0
    for line in read("/proc/net/dev").splitlines()[2:]:
        name, _, rest = line.partition(":")
        if name.strip() in ("lo",) or name.strip().startswith(("docker", "veth", "br-")):
            continue
        v = rest.split()
        if len(v) >= 9:
            rx += int(v[0])
            tx += int(v[8])
    return rx, tx


def probe():
    port = watch_port()
    if not port:
        return None
    code, out = run(["curl", "-s", "-o", "/dev/null", "-w", "%{http_code} %{time_total}", "--max-time", "10",
                     "-x", "socks5h://127.0.0.1:" + port, PROBE_URL], 15)
    parts = out.split()
    if code == 0 and len(parts) == 2 and parts[0] == "204":
        return int(float(parts[1]) * 1000)
    return None


# --------------------------------------------------------------------------- history and speed test

class State:
    def __init__(self):
        self.lock = threading.Lock()
        self.history = []
        self.prev_cpu = None
        self.prev_procs = None
        self.top = []
        self.speed = {"running": False}
        self.action = ""

    def load(self):
        try:
            with open(os.path.join(STATE_DIR, "history.json"), encoding="utf-8") as f:
                data = json.load(f)
            if isinstance(data, list):
                self.history = [h for h in data if isinstance(h, dict)][-HISTORY_MAX:]
        except (OSError, ValueError):
            pass

    def save(self):
        try:
            os.makedirs(STATE_DIR, mode=0o700, exist_ok=True)
            tmp = os.path.join(STATE_DIR, "history.json.tmp")
            fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_TRUNC, 0o600)
            with os.fdopen(fd, "w", encoding="utf-8") as f:
                with self.lock:
                    json.dump(self.history, f)
            os.replace(tmp, os.path.join(STATE_DIR, "history.json"))
        except OSError:
            pass

    def sample(self):
        info, self.prev_cpu = sysinfo(self.prev_cpu)
        procs = proc_times()
        if self.prev_procs is not None:
            self.top = top_procs(self.prev_procs, procs, info["cores"])
        self.prev_procs = procs
        t = traffic()
        rx, tx = net_bytes()
        s = {
            "t": int(time.time()), "ms": probe(),
            "up": sum(v["up"] for k, v in t.items() if k.startswith("t-")),
            "down": sum(v["down"] for k, v in t.items() if k.startswith("t-")),
            "rx": rx, "tx": tx, "cpu": info["cpu"],
            "mem": 100 - int(100 * info["memAvailKb"] / info["memTotalKb"]) if info["memTotalKb"] else 0,
            "pick": balancer(),
        }
        with self.lock:
            self.history.append(s)
            del self.history[:-HISTORY_MAX]
        return s


STATE = State()


def sampler():
    n = 0
    while True:
        try:
            STATE.sample()
            n += 1
            if n % 10 == 0:
                STATE.save()
        except Exception as e:  # keep sampling whatever one round hit
            print("sample failed: %s" % type(e).__name__, file=sys.stderr)
        time.sleep(SAMPLE_EVERY)


def speed_test(size=10_000_000):
    port = watch_port()
    result = {"running": False, "at": int(time.time())}
    if not port:
        result["error"] = "no watchdog port; update the tunnel with the watchdog on"
    else:
        proxy = "socks5h://127.0.0.1:" + port
        idle = [p for p in (probe() for _ in range(5)) if p is not None]
        result["idleMs"] = sorted(idle)[len(idle) // 2] if idle else None
        loaded = []
        stop = threading.Event()

        def load_probe():
            while not stop.is_set():
                p = probe()
                if p is not None:
                    loaded.append(p)
                stop.wait(0.5)

        th = threading.Thread(target=load_probe, daemon=True)
        th.start()
        code, out = run(["curl", "-s", "-o", "/dev/null", "-w", "%{speed_download} %{size_download}", "--max-time", "30",
                         "-x", proxy, SPEED_DOWN % size], 40)
        stop.set()
        th.join(12)
        parts = out.split()
        result["downBps"] = int(float(parts[0]) * 8) if code in (0, 28) and len(parts) == 2 and float(parts[1]) > 0 else None
        result["loadedMs"] = sorted(loaded)[len(loaded) // 2] if loaded else None
        up_size = size // 2
        try:
            p = subprocess.run(["curl", "-s", "-o", "/dev/null", "-w", "%{speed_upload}", "--max-time", "30", "-x", proxy,
                                "-H", "Content-Type: application/octet-stream", "--data-binary", "@-", SPEED_UP],
                               input=b"\0" * up_size, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, timeout=40, check=False)
            v = float(p.stdout.decode().strip() or 0)
            result["upBps"] = int(v * 8) if v > 0 else None
        except (OSError, subprocess.SubprocessError, ValueError):
            result["upBps"] = None
    with STATE.lock:
        STATE.speed = result


def action_restart():
    units = ["maximus-tunnel"]
    for u in ("maximus-tunnel-hy", "maximus-spoof"):
        if run(["systemctl", "is-enabled", "--quiet", u], 5)[0] == 0:
            units.append(u)
    code, _ = run(["systemctl", "restart"] + units, 60)
    return code == 0


def action_watchdog():
    return run([WATCH_SCRIPT], 90)[0] == 0


def action_speedtest():
    with STATE.lock:
        if STATE.speed.get("running"):
            return True
        STATE.speed = {"running": True, "at": int(time.time())}
    threading.Thread(target=speed_test, daemon=True).start()
    return True


ACTIONS = {"restart": action_restart, "watchdog": action_watchdog, "speedtest": action_speedtest}
LOG_UNITS = {
    "tunnel": ["-u", "maximus-tunnel", "-u", "maximus-tunnel-hy", "-u", "maximus-tunnel-rotate"],
    "watch": ["-u", "maximus-tunnel-watch"],
    "backpack": ["-u", "backpack-maximus-bp", "-u", "backpack-maximus-bp-backup"],
    "autopilot": ["-u", "maximus-autopilot", "-u", "maximus-pool", "-u", "maximus-ap-frps", "-u", "maximus-ap-paqet"],
}


def status():
    info, _ = sysinfo(STATE.prev_cpu)
    with STATE.lock:
        hist = list(STATE.history[-720:])
        speed = dict(STATE.speed)
    rx, tx = net_bytes()
    svc = services()
    info["top"] = list(STATE.top)
    return {
        "version": VERSION, "time": int(time.time()), "services": svc, "units": unit_health(svc),
        "autopilot": autopilot(), "traffic": traffic(),
        "balancer": balancer(), "watch": watch(), "system": info, "net": {"rx": rx, "tx": tx},
        "ports": read(os.path.join(TUNNEL_DIR, "ports")).split(),
        "rotatedAt": int(os.stat(os.path.join(TUNNEL_DIR, "ports")).st_mtime) if os.path.exists(os.path.join(TUNNEL_DIR, "ports")) else 0,
        "history": hist, "speed": speed,
    }


# --------------------------------------------------------------------------- authentication

class Guard:
    """Sessions and the sign-in rate limit. Thread safe."""

    def __init__(self, token_sha256):
        self.token = token_sha256.lower()
        self.sessions = {}
        self.fails = {}
        self.lock = threading.Lock()

    def _prune(self, now):
        for ip in list(self.fails):
            self.fails[ip] = [t for t in self.fails[ip] if now - t < FAIL_WINDOW]
            if not self.fails[ip]:
                del self.fails[ip]
        for sid in list(self.sessions):
            s = self.sessions[sid]
            if now - s["last"] > SESSION_IDLE or now - s["created"] > SESSION_MAX:
                del self.sessions[sid]

    def limited(self, ip, now=None):
        now = now or time.time()
        with self.lock:
            self._prune(now)
            total = sum(len(v) for v in self.fails.values())
            return len(self.fails.get(ip, [])) >= FAIL_PER_IP or total >= FAIL_TOTAL

    def login(self, ip, token, now=None):
        now = now or time.time()
        if self.limited(ip, now):
            return None
        given = hashlib.sha256(token.encode("utf-8", "replace")).hexdigest()
        ok = len(self.token) == 64 and hmac.compare_digest(given, self.token)
        with self.lock:
            if not ok:
                self.fails.setdefault(ip, []).append(now)
                return None
            self.fails.pop(ip, None)
            while len(self.sessions) >= MAX_SESSIONS:
                oldest = min(self.sessions, key=lambda k: self.sessions[k]["last"])
                del self.sessions[oldest]
            sid = secrets.token_urlsafe(32)
            self.sessions[sid] = {"csrf": secrets.token_urlsafe(32), "created": now, "last": now}
            return sid, self.sessions[sid]["csrf"]

    def session(self, sid, now=None):
        now = now or time.time()
        with self.lock:
            self._prune(now)
            s = self.sessions.get(sid or "")
            if s:
                s["last"] = now
            return s

    def logout(self, sid):
        with self.lock:
            self.sessions.pop(sid or "", None)


GUARD = Guard(conf("TOKEN_SHA256"))
TLS = conf("TLS") == "1"
ALLOWED_HOSTS = set(h.lower() for h in conf("ALLOWED_HOSTS", "127.0.0.1 localhost").split())

HEADERS = {
    "Content-Security-Policy": "default-src 'none'; script-src 'self'; style-src 'self'; img-src 'self' data:; "
                               "connect-src 'self'; form-action 'self'; frame-ancestors 'none'; base-uri 'none'",
    "X-Frame-Options": "DENY",
    "X-Content-Type-Options": "nosniff",
    "Referrer-Policy": "no-referrer",
    "Cache-Control": "no-store",
    "Cross-Origin-Opener-Policy": "same-origin",
    "Cross-Origin-Resource-Policy": "same-origin",
}


def host_allowed(host):
    host = (host or "").strip().lower()
    if not host:
        return False
    name = host
    if host.startswith("["):
        name = host[1:host.find("]")] if "]" in host else host
    elif host.count(":") == 1:
        name = host.split(":")[0]
    return host in ALLOWED_HOSTS or name in ALLOWED_HOSTS


STATIC_DIR = os.path.dirname(os.path.abspath(__file__))


class Handler(http.server.BaseHTTPRequestHandler):
    server_version = "maximus"
    sys_version = ""
    timeout = 20
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt, *args):  # no query strings or tokens in the journal
        pass

    def _send(self, code, body, ctype="application/json", extra=None):
        data = body if isinstance(body, bytes) else json.dumps(body).encode()
        self.send_response(code)
        for k, v in HEADERS.items():
            self.send_header(k, v)
        if TLS:
            self.send_header("Strict-Transport-Security", "max-age=31536000")
        self.send_header("Content-Type", ctype)
        self.send_header("Content-Length", str(len(data)))
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.end_headers()
        self.wfile.write(data)

    def _ip(self):
        return self.client_address[0]

    def _cookie(self):
        for part in (self.headers.get("Cookie") or "").split(";"):
            k, _, v = part.strip().partition("=")
            if k == "mx_s":
                return v
        return ""

    def _check_host(self):
        if not host_allowed(self.headers.get("Host")):
            self._send(421, {"error": "unknown host"})
            return False
        return True

    def _body(self):
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            n = -1
        if n < 0 or n > MAX_BODY:
            return None
        if (self.headers.get("Content-Type") or "").split(";")[0].strip() != "application/json":
            return None
        try:
            data = json.loads(self.rfile.read(n) or b"{}")
        except ValueError:
            return None
        return data if isinstance(data, dict) else None

    def _origin_ok(self):
        origin = self.headers.get("Origin")
        if origin is None:
            return True  # fetch() from the page always sends it; non-browser clients still need the CSRF token
        parsed = urllib.parse.urlparse(origin)
        return parsed.scheme == ("https" if TLS else "http") and host_allowed(parsed.netloc) and \
            parsed.netloc.lower() == (self.headers.get("Host") or "").lower()

    def _authed(self, csrf=False):
        s = GUARD.session(self._cookie())
        if not s:
            self._send(401, {"error": "sign in"})
            return None
        if csrf and not (self._origin_ok() and hmac.compare_digest(self.headers.get("X-CSRF-Token") or "", s["csrf"])):
            self._send(403, {"error": "csrf"})
            return None
        return s

    def do_GET(self):
        if not self._check_host():
            return
        path = urllib.parse.urlparse(self.path).path
        if path in ("/", "/index.html"):
            return self._static("index.html", "text/html; charset=utf-8")
        if path == "/app.js":
            return self._static("app.js", "text/javascript; charset=utf-8")
        if path == "/app.css":
            return self._static("app.css", "text/css; charset=utf-8")
        if path == "/api/session":
            s = GUARD.session(self._cookie())
            return self._send(200, {"signedIn": bool(s), "csrf": s["csrf"] if s else ""})
        if path == "/api/status":
            if self._authed() is not None:
                self._send(200, status())
            return
        if path == "/api/logs":
            if self._authed() is None:
                return
            which = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query).get("unit", ["tunnel"])[0]
            units = LOG_UNITS.get(which)
            if units is None:
                return self._send(400, {"error": "unknown log"})
            _, out = run(["journalctl"] + units + ["-n", "200", "--no-pager", "-o", "short-iso"], 15)
            return self._send(200, {"lines": out.splitlines()[-200:]})
        self._send(404, {"error": "not found"})

    def do_POST(self):
        if not self._check_host():
            return
        path = urllib.parse.urlparse(self.path).path
        if path == "/api/login":
            if not self._origin_ok():
                return self._send(403, {"error": "origin"})
            if GUARD.limited(self._ip()):
                return self._send(429, {"error": "too many attempts, wait 10 minutes"})
            body = self._body()
            token = body.get("token") if body else None
            if not isinstance(token, str) or len(token) > 200:
                return self._send(400, {"error": "bad request"})
            r = GUARD.login(self._ip(), token)
            if not r:
                time.sleep(1)
                return self._send(401, {"error": "wrong token"})
            sid, csrf = r
            cookie = "mx_s=%s; Path=/; HttpOnly; SameSite=Strict; Max-Age=%d%s" % (sid, SESSION_MAX, "; Secure" if TLS else "")
            return self._send(200, {"csrf": csrf}, extra={"Set-Cookie": cookie})
        if path == "/api/logout":
            if self._authed(csrf=True) is None:
                return
            GUARD.logout(self._cookie())
            return self._send(200, {"ok": True}, extra={"Set-Cookie": "mx_s=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"})
        if path == "/api/action":
            if self._authed(csrf=True) is None:
                return
            body = self._body()
            fn = ACTIONS.get(body.get("action")) if body else None
            if fn is None:
                return self._send(400, {"error": "unknown action"})
            return self._send(200, {"ok": bool(fn())})
        self._send(404, {"error": "not found"})

    def _static(self, name, ctype):
        try:
            with open(os.path.join(STATIC_DIR, name), "rb") as f:
                self._send(200, f.read(), ctype)
        except OSError:
            self._send(404, {"error": "missing"})


class Server(socketserver.ThreadingMixIn, http.server.HTTPServer):
    daemon_threads = True
    allow_reuse_address = True


def make_server(bind, port):
    srv = Server((bind, port), Handler)
    if TLS:
        ctx = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        ctx.minimum_version = ssl.TLSVersion.TLSv1_2
        ctx.load_cert_chain(conf("CERT"), conf("KEY"))
        srv.socket = ctx.wrap_socket(srv.socket, server_side=True)
    return srv


def main():
    if len(GUARD.token) != 64:
        print("no sign-in token configured; refusing to start", file=sys.stderr)
        return 2
    port = int(conf("PORT", "0") or 0)
    if not 1 <= port <= 65535:
        print("invalid port", file=sys.stderr)
        return 2
    STATE.load()
    threading.Thread(target=sampler, daemon=True).start()
    srv = make_server(conf("BIND", "127.0.0.1"), port)
    try:
        srv.serve_forever()
    finally:
        STATE.save()
    return 0


if __name__ == "__main__":
    sys.exit(main())
