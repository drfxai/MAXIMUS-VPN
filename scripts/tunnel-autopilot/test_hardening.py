"""Tests of the 2027-01-02 tunnel hardening: the tier detector's pure logic (classify, policy, hysteresis, DNS answer
parsing) and the files install-hardening.sh renders for both servers (frp TOML parses, units name the right commands,
nothing is rendered for a carrier whose variables are empty), and the autopilot's tier policy (parked/standby paths
count as quarantined, the DNS carrier only under nin, last resort, never park the only live current path).
No network, no root."""
import importlib.machinery
import json
import importlib.util
import os
import struct
import subprocess
import tempfile
import tomllib
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def load_tier():
    loader = importlib.machinery.SourceFileLoader("maximus_tier", os.path.join(HERE, "maximus-tier"))
    spec = importlib.util.spec_from_loader("maximus_tier", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


T = load_tier()


def sig(intl=(4, 4), udp=(3, 3), tls=(3, 3), dom=(3, 3), dns_ok=0, best=None):
    return {"intl_tcp": list(intl), "intl_udp": list(udp), "intl_tls": list(tls), "dom_tcp": list(dom),
            "dom_dns_answered": 4, "dom_dns_foreign_ok": dns_ok, "live_families": None, "best_bps": best}


class ClassifyTest(unittest.TestCase):
    def tier(self, s):
        return T.classify(s, 250000)[0]

    def test_normal(self):
        self.assertEqual(self.tier(sig()), 0)

    def test_heavy_when_tls_is_cut(self):
        self.assertEqual(self.tier(sig(tls=(1, 3))), 1)

    def test_udp_dead(self):
        self.assertEqual(self.tier(sig(udp=(0, 3))), 2)
        self.assertTrue(T.udp_dead(sig(udp=(0, 3))))

    def test_throttled_by_partial_reach_or_slow_paths(self):
        self.assertEqual(self.tier(sig(intl=(2, 4))), 3)
        self.assertEqual(self.tier(sig(best=90000)), 3)
        self.assertEqual(self.tier(sig(best=900000)), 0)
        # Throttled outranks UDP-dead; both reasons are kept.
        t, reasons = T.classify(sig(intl=(2, 4), udp=(0, 3)), 250000)
        self.assertEqual(t, 3)
        self.assertTrue(any("UDP" in r for r in reasons))

    def test_nin_whitelist_only(self):
        t, reasons = T.classify(sig(intl=(0, 4), udp=(0, 3), tls=(0, 3), dns_ok=2), 250000)
        self.assertEqual(t, 4)
        self.assertTrue(any("DNS carrier" in r for r in reasons))

    def test_local_outage_is_not_a_tier(self):
        self.assertEqual(self.tier(sig(intl=(0, 4), dom=(0, 3))), -1)


class PolicyTest(unittest.TestCase):
    c = T.load_conf("/nonexistent")

    def test_normal_keeps_dns_as_standby_only(self):
        p = T.policy(0, sig(), self.c)
        self.assertEqual(p["park"], [])
        self.assertEqual(p["standby"], ["dns"])

    def test_udp_dead_parks_udp_families(self):
        p = T.policy(2, sig(udp=(0, 3)), self.c)
        self.assertEqual(set(p["park"]), {"quic", "frp-quic"})
        self.assertTrue(p["udp_dead"])
        # UDP silence parks them even while another condition sets the tier.
        self.assertIn("quic", T.policy(1, sig(udp=(0, 3)), self.c)["park"])

    def test_nin_unparks_dns_and_parks_direct_foreign_paths(self):
        p = T.policy(4, sig(intl=(0, 4), udp=(0, 3)), self.c)
        self.assertEqual(p["standby"], [])
        self.assertNotIn("dns", p["park"])
        self.assertNotIn("reverse", p["park"])
        self.assertNotIn("frp-ws", p["park"])
        self.assertIn("kcp-raw", p["park"])


class TrackerTest(unittest.TestCase):
    def test_worsens_after_two_and_recovers_after_three_and_hold(self):
        tr = T.Tracker(worsen_n=2, recover_n=3, min_hold=300)
        self.assertFalse(tr.observe(2, 10))
        self.assertTrue(tr.observe(2, 20))
        self.assertEqual(tr.tier, 2)
        for now in (30, 40, 50):
            self.assertFalse(tr.observe(0, now))  # recovered signals, but the hold has not passed
        self.assertTrue(tr.observe(0, 400))
        self.assertEqual(tr.tier, 0)

    def test_local_outage_and_flapping_do_not_move_it(self):
        tr = T.Tracker(2, 3, 0)
        tr.observe(-1, 1)
        tr.observe(-1, 2)
        self.assertEqual(tr.tier, 0)
        tr.observe(3, 3); tr.observe(0, 4); tr.observe(3, 5)
        self.assertEqual(tr.tier, 0)


class DnsParseTest(unittest.TestCase):
    def test_a_records_and_foreign_ids(self):
        qid, q = T.dns_query("www.example.com")
        answer = struct.pack(">HHHHHH", qid, 0x8180, 1, 1, 0, 0) + q[12:] + \
            b"\xc0\x0c" + struct.pack(">HHIH", 1, 1, 60, 4) + bytes([93, 184, 215, 14])
        self.assertEqual(T.parse_a(answer, qid), ["93.184.215.14"])
        self.assertEqual(T.parse_a(answer, (qid + 1) & 0xFFFF), [])
        self.assertEqual(T.parse_a(b"\x00", qid), [])


ENV = """IRAN_HOST=relay.example.com
IRAN_IP=203.0.113.10
ABROAD_IP=198.51.100.20
FRP_TOKEN=tok
AP_SOCKS_USER=ap
AP_SOCKS_PASS=pw
FRP_MUX_PORT=2087
FRP_MUX_SOCKS=18104
FRP_WS_SOCKS=18105
FRP_CDN_HOST={cdn}
DNS_DOMAIN={dns}
DNS_SOCKS=18106
DNS_RESOLVERS="178.22.122.100:53 185.51.200.2:53"
DNS_PUBKEY=abcdef
"""


class InstallerTest(unittest.TestCase):
    def render(self, role, cdn="", dns="t.example.com"):
        d = tempfile.mkdtemp()
        etc, lib, units = (os.path.join(d, x) for x in ("etc", "lib", "units"))
        os.makedirs(etc)
        with open(os.path.join(etc, "ap.env"), "w") as f:
            f.write(ENV.format(cdn=cdn, dns=dns))
        env = dict(os.environ, AP_ETC=etc, AP_LIB=lib, AP_UNITS=units, AP_NO_SYSTEMD="1", AP_SKIP_FETCH="1")
        out = subprocess.run(["sh", os.path.join(HERE, "install-hardening.sh"), role], env=env,
                             capture_output=True, text=True)
        self.assertEqual(out.returncode, 0, out.stderr)
        return etc, units, out.stdout

    def read(self, *p):
        with open(os.path.join(*p)) as f:
            return f.read()

    def test_iran_renders_mux_server_dns_client_and_tier(self):
        etc, units, out = self.render("iran")
        frps = tomllib.loads(self.read(etc, "frps-mux.toml"))
        self.assertEqual(frps["bindPort"], 2087)
        self.assertTrue(frps["transport"]["tcpMux"])
        self.assertTrue(frps["transport"]["tls"]["force"])
        self.assertEqual(frps["allowPorts"], [{"start": 18104, "end": 18105}])
        self.assertEqual(frps["proxyBindAddr"], "127.0.0.1")
        dns = self.read(units, "maximus-hd-dnstt-client.service")
        self.assertIn("-udp 178.22.122.100:53 -udp 185.51.200.2:53", dns)
        self.assertIn("-alphabet default", dns)
        self.assertIn("t.example.com 127.0.0.1:18106", dns)
        self.assertIn("maximus-tier", self.read(units, "maximus-tier.service"))
        self.assertTrue(os.path.exists(os.path.join(etc, "tier.env")))
        self.assertIn("maximus-hd-frps-mux", out)

    def test_abroad_renders_mux_and_ws_clients(self):
        etc, units, _ = self.render("abroad")
        mux = tomllib.loads(self.read(etc, "frpc-mux.toml"))
        self.assertEqual((mux["serverAddr"], mux["serverPort"]), ("relay.example.com", 2087))
        self.assertEqual(mux["transport"]["protocol"], "tcp")
        self.assertTrue(mux["transport"]["tcpMux"])
        self.assertEqual(mux["proxies"][0]["remotePort"], 18104)
        self.assertEqual(mux["proxies"][0]["plugin"]["type"], "socks5")
        ws = tomllib.loads(self.read(etc, "frpc-ws.toml"))
        self.assertEqual(ws["transport"]["protocol"], "websocket")
        self.assertEqual(ws["serverPort"], 2087)
        srv = self.read(units, "maximus-hd-dnstt-server.service")
        self.assertIn("-udp :5300", srv)
        self.assertIn("t.example.com 127.0.0.1:18107", srv)
        self.assertIn("hd-dns53 add 5300", srv)
        self.assertEqual(self.read(etc, "dns-socks.auth").strip(), "ap:pw")

    def test_cdn_host_switches_ws_to_wss_on_443(self):
        etc, _, _ = self.render("abroad", cdn="cdn.example.net")
        ws = tomllib.loads(self.read(etc, "frpc-ws.toml"))
        self.assertEqual((ws["transport"]["protocol"], ws["serverAddr"], ws["serverPort"]), ("wss", "cdn.example.net", 443))
        self.assertEqual(ws["transport"]["tls"]["serverName"], "cdn.example.net")

    def test_empty_variables_render_no_carrier(self):
        etc, units, _ = self.render("abroad", dns="")
        self.assertFalse(os.path.exists(os.path.join(units, "maximus-hd-dnstt-server.service")))

    def test_pool_gen_knows_the_new_members(self):
        src = self.read(HERE, "pool-gen")
        for tag, key in (("m-frmux", "FRP_MUX_SOCKS"), ("m-frws", "FRP_WS_SOCKS"), ("m-dns", "DNS_SOCKS")):
            self.assertIn(f'("{tag}", \'{key}\')', src)


def load_autopilot():
    tmp = tempfile.mkdtemp()
    os.environ["MAXIMUS_AP_ENV"] = os.path.join(tmp, "none.env")
    os.environ["MAXIMUS_AP_RUN"] = os.path.join(tmp, "run")
    os.environ["MAXIMUS_AP_VAR"] = os.path.join(tmp, "var")
    loader = importlib.machinery.SourceFileLoader("maximus_autopilot_tier", os.path.join(HERE, "maximus-autopilot"))
    spec = importlib.util.spec_from_loader("maximus_autopilot_tier", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


AP = load_autopilot()
NOW = 100000.0


def tier_state(name, park=(), standby=("dns",), age=5):
    return {"tier": T.TIERS.index(name), "name": name, "ts": NOW - age,
            "policy": {"park": list(park), "standby": list(standby), "udp_dead": name != "normal"}}


class AutopilotTierTest(unittest.TestCase):
    TAGS = ("m-rv", "m-bal", "m-frmux", "m-frws", "m-hytun", "m-hyfast", "m-frquic", "m-paqet", "m-dns")

    def setUp(self):
        self.ev = []
        self._log = AP.log
        AP.log = self.ev.append
        self.p = AP.Pilot(load=False)
        for t in self.TAGS:
            self.p.paths[t] = AP.Path(t, "socks5h://127.0.0.1:1")
            self.p.paths[t].live_ok = True
        self.p.cur = "m-rv"

    def tearDown(self):
        AP.log = self._log

    def held(self):
        return {t for t, p in self.p.paths.items() if p.tier_hold}

    def test_new_families_and_units(self):
        self.assertEqual((AP.FAM["m-frmux"], AP.FAM["m-frws"], AP.FAM["m-dns"]), ("frp-mux", "frp-ws", "dns"))
        self.assertEqual(AP.CLS["frp-mux"], "tcp")
        self.assertEqual(AP.UNITS["m-dns"], "maximus-hd-dnstt-client")

    def test_udp_dead_parks_udp_paths_and_they_count_as_quarantined(self):
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        self.assertEqual(self.held(), {"m-hytun", "m-hyfast", "m-frquic", "m-dns"})
        self.assertEqual(self.p.paths["m-hytun"].tier_hold, "parked")
        self.assertEqual(self.p.paths["m-dns"].tier_hold, "standby")
        self.assertTrue(self.p.paths["m-hytun"].quarantined(NOW))
        self.assertEqual(self.p.paths["m-hytun"].score(NOW), 0.0)
        self.assertNotIn("m-hytun", self.p.warm(NOW))
        self.assertFalse(self.p.paths["m-paqet"].tier_hold)
        self.assertTrue(any("parked by tier udp-dead" in e for e in self.ev))

    def test_dns_counts_only_under_nin(self):
        # even a policy that forgets the standby list keeps the DNS carrier out outside nin
        self.p.tier_tick(NOW, tier_state("heavy", standby=()), read=False)
        self.assertEqual(self.p.paths["m-dns"].tier_hold, "standby")
        self.p.tier_tick(NOW, tier_state("nin", park=("quic", "frp-quic", "kcp-raw"), standby=()), read=False)
        self.assertEqual(self.p.paths["m-dns"].tier_hold, "")
        self.assertEqual(self.held(), {"m-hytun", "m-hyfast", "m-frquic", "m-paqet"})

    def test_current_path_not_parked_when_it_is_the_only_live_one(self):
        self.p.cur = "m-hytun"
        for t in self.TAGS:
            if t not in ("m-hytun", "m-dns"):
                self.p.paths[t].live_ok = False
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        self.assertEqual(self.p.paths["m-hytun"].tier_hold, "")

    def test_current_path_parked_when_another_lives(self):
        self.p.cur = "m-hytun"
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        self.assertEqual(self.p.paths["m-hytun"].tier_hold, "parked")
        self.assertTrue(self.p.paths["m-hytun"].quarantined(NOW))  # the run loop fails over from it

    def test_last_resort_lifts_holds_when_nothing_else_lives(self):
        for t in ("m-rv", "m-bal", "m-frmux", "m-frws", "m-paqet"):
            self.p.paths[t].live_ok = False
        self.p.cur = "m-rv"
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        self.assertEqual(self.held(), set())
        self.assertTrue(self.p.tier["last_resort"])
        self.assertTrue(any("last resort" in e for e in self.ev))
        # a free path answers again: holds come back
        self.p.paths["m-bal"].live_ok = True
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        self.assertIn("m-hytun", self.held())
        self.assertFalse(self.p.tier["last_resort"])

    def test_stale_or_missing_detector_keeps_only_the_dns_standby(self):
        self.p.tier_tick(NOW, None, read=False)
        self.assertEqual(self.held(), {"m-dns"})
        tmp = tempfile.mkdtemp()
        path = os.path.join(tmp, "state.json")
        with open(path, "w") as f:
            json.dump(tier_state("udp-dead", park=("quic",), age=3600), f)
        old = AP.C["TIER_STATE"]
        AP.C["TIER_STATE"] = path
        try:
            self.assertIsNone(self.p.read_tier(NOW))
            with open(path, "w") as f:
                json.dump(tier_state("udp-dead", park=("quic",)), f)
            self.assertEqual(self.p.read_tier(NOW)["name"], "udp-dead")
        finally:
            AP.C["TIER_STATE"] = old

    def test_parked_family_is_not_probed_by_family_quarantine(self):
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        for t in ("m-hytun", "m-hyfast", "m-frquic", "m-paqet"):
            self.p.paths[t].quar_until = NOW + 100
        probes = []
        self.p.family_tick(NOW, probe=lambda t, x: probes.append(t) or (False, 0))
        self.p.family_tick(NOW + 5000, probe=lambda t, x: probes.append(t) or (False, 0))
        self.assertNotIn("m-hytun", probes)
        self.assertNotIn("m-hyfast", probes)

    def test_state_reports_tier(self):
        self.p.tier_tick(NOW, tier_state("udp-dead", park=("quic", "frp-quic")), read=False)
        st = self.p.state(NOW)
        self.assertEqual(st["tier"]["name"], "udp-dead")
        self.assertEqual(st["paths"]["m-hytun"]["tier_hold"], "parked")
        self.assertIsNone(st["paths"]["m-rv"]["tier_hold"])


class FlatOutboundTest(unittest.TestCase):
    """Xray 26.12.x (server-tools-v7) refuses settings.servers (Xray-core #7505): pool-gen writes the flat form and
    the autopilot reads both."""

    def test_pool_gen_writes_flat_socks_members(self):
        src = open(os.path.join(HERE, "pool-gen")).read()
        self.assertNotIn('"servers"', src)

    def test_autopilot_reads_flat_and_nested_members(self):
        flat = {"address": "127.0.0.1", "port": 18104, "user": "ap", "pass": "pw"}
        nested = {"servers": [{"address": "127.0.0.1", "port": 18104, "users": [{"user": "ap", "pass": "pw"}]}]}
        self.assertEqual(AP.socks_url(flat), "socks5h://ap:pw@127.0.0.1:18104")
        self.assertEqual(AP.socks_url(nested), "socks5h://ap:pw@127.0.0.1:18104")
        self.assertEqual(AP.socks_url({"address": "127.0.0.1", "port": 12664}), "socks5h://127.0.0.1:12664")


if __name__ == "__main__":
    unittest.main()
