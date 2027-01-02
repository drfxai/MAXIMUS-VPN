"""Owner controls of maximus-autopilot from the app's Tunnels tab (build 229): the park file holds paths like a tier
park (never the only live current path, lifted as a last resort, shown as 'owner' in the state), and the bulk file
queues bulk tests and is consumed when read. No network, no root."""
import importlib.machinery
import importlib.util
import json
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def load_autopilot():
    tmp = tempfile.mkdtemp()
    os.environ["MAXIMUS_AP_ENV"] = os.path.join(tmp, "none.env")
    os.environ["MAXIMUS_AP_RUN"] = os.path.join(tmp, "run")
    os.environ["MAXIMUS_AP_VAR"] = os.path.join(tmp, "var")
    os.makedirs(os.path.join(tmp, "run"), exist_ok=True)
    os.makedirs(os.path.join(tmp, "var"), exist_ok=True)
    loader = importlib.machinery.SourceFileLoader("maximus_autopilot_owner", os.path.join(HERE, "maximus-autopilot"))
    spec = importlib.util.spec_from_loader("maximus_autopilot_owner", loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


AP = load_autopilot()
NOW = 200000.0


class OwnerControlsTest(unittest.TestCase):
    TAGS = ("m-rv", "m-bal", "m-frtls", "m-xdrive", "m-dns")

    def setUp(self):
        self.ev = []
        self._log = AP.log
        AP.log = self.ev.append
        self.p = AP.Pilot(load=False)
        for t in self.TAGS:
            self.p.paths[t] = AP.Path(t, "socks5h://127.0.0.1:1")
            self.p.paths[t].live_ok = True
        self.p.cur = "m-rv"
        for f in (AP.PARK, AP.BULKQ):
            if os.path.exists(f):
                os.remove(f)

    def tearDown(self):
        AP.log = self._log
        for f in (AP.PARK, AP.BULKQ):
            if os.path.exists(f):
                os.remove(f)

    def write(self, path, lines):
        with open(path, "w") as f:
            f.write("\n".join(lines) + "\n")

    def test_owner_park_holds_the_path_and_counts_as_quarantined(self):
        self.write(AP.PARK, ["m-bal", "m-unknown", "not a tag"])
        self.p.tier_tick(NOW, None, read=False)
        self.assertEqual(self.p.paths["m-bal"].tier_hold, "owner")
        self.assertTrue(self.p.paths["m-bal"].quarantined(NOW))
        self.assertEqual(self.p.paths["m-bal"].score(NOW), 0.0)
        self.assertTrue(any("m-bal parked by the owner" in e for e in self.ev))
        st = self.p.state(NOW)
        self.assertEqual(st["owner_parked"], ["m-bal"])
        self.assertEqual(st["paths"]["m-bal"]["tier_hold"], "owner")

    def test_unpark_releases_it(self):
        self.write(AP.PARK, ["m-bal"])
        self.p.tier_tick(NOW, None, read=False)
        os.remove(AP.PARK)
        self.p.tier_tick(NOW + 15, None, read=False)
        self.assertEqual(self.p.paths["m-bal"].tier_hold, "")
        self.assertTrue(any("m-bal released by the owner" in e for e in self.ev))

    def test_only_live_current_path_is_never_parked(self):
        for t in self.TAGS:
            if t != "m-rv":
                self.p.paths[t].live_ok = False
        self.write(AP.PARK, ["m-rv"])
        self.p.tier_tick(NOW, None, read=False)
        self.assertEqual(self.p.paths["m-rv"].tier_hold, "")

    def test_bulk_requests_are_consumed_in_order_without_duplicates(self):
        self.write(AP.BULKQ, ["m-xdrive", "m-bal", "m-xdrive", "m-nope"])
        self.assertEqual(self.p.take_bulk_requests(), ["m-xdrive", "m-bal"])
        self.assertFalse(os.path.exists(AP.BULKQ))
        self.assertEqual(self.p.take_bulk_requests(), [])

    def test_state_is_json_serialisable_with_owner_fields(self):
        self.write(AP.PARK, ["m-dns"])
        self.p.tier_tick(NOW, None, read=False)
        json.dumps(self.p.state(NOW))


if __name__ == "__main__":
    unittest.main()
