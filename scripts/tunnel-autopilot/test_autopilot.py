"""Unit tests of maximus-autopilot: quarantine backoff ladder and reset, family quarantine, crash-loop
watch and the bulk-test verdicts. No network, no systemd: probes and systemctl are stubbed.

Run: python3 -m unittest discover -s scripts/tunnel-autopilot -p 'test_*.py' -v
"""
import importlib.machinery
import importlib.util
import os
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))


def load():
    tmp = tempfile.mkdtemp()
    os.environ['MAXIMUS_AP_ENV'] = os.path.join(tmp, 'none.env')
    os.environ['MAXIMUS_AP_RUN'] = os.path.join(tmp, 'run')
    os.environ['MAXIMUS_AP_VAR'] = os.path.join(tmp, 'var')
    loader = importlib.machinery.SourceFileLoader('maximus_autopilot', os.path.join(HERE, 'maximus-autopilot'))
    spec = importlib.util.spec_from_loader('maximus_autopilot', loader)
    mod = importlib.util.module_from_spec(spec)
    loader.exec_module(mod)
    return mod


AP = load()


class Events(list):
    def __call__(self, msg):
        self.append(msg)


def pilot(tags=('m-hytun', 'm-hyfast', 'm-paqet', 'm-frtls', 'm-bal')):
    p = AP.Pilot(load=False)
    for t in tags:
        p.paths[t] = AP.Path(t, 'socks5h://127.0.0.1:1')
    p.cur = tags[-1]
    return p


class Base(unittest.TestCase):
    def setUp(self):
        self.ev = Events()
        self._log = AP.log
        AP.log = self.ev

    def tearDown(self):
        AP.log = self._log


class BackoffTest(Base):
    def test_ladder_grows_and_caps(self):
        p = AP.Path('m-hytun', 'x')
        t, got = 1000.0, []
        for _ in range(6):
            p.quarantine(t, 'test')
            got.append(p.quar_until - t)
            t = p.quar_until + 1
        self.assertEqual(got, [180, 360, 900, 1800, 1800, 1800])
        self.assertIn('quarantined 180 s', self.ev[0])
        self.assertIn('next probe in 6 min', self.ev[1])

    def test_no_reset_without_a_passing_bulk_test(self):
        # the old code forgot the backoff after 30 min of answering tiny probes, so a path whose bulk
        # test kept failing was quarantined for the base time forever
        p = AP.Path('m-frtls', 'x')
        p.quarantine(0, 'a'); p.quarantine(200, 'b')
        self.assertEqual(p.quar_k, 2)
        for t in range(600, 5000, 15):
            p.record_live(True, t)
        self.assertEqual(p.quar_k, 2)

    def test_reset_after_healthy_time(self):
        p = AP.Path('m-frtls', 'x')
        p.quarantine(0, 'a')
        p.record_live(True, 200)
        p.record_bulk({'ok': True, 'bps': 900000, 'ttfb': 0.3}, 300)
        p.record_live(True, 800)
        self.assertEqual(p.quar_k, 1)  # 500 s healthy: not yet
        p.record_live(True, 901)
        self.assertEqual(p.quar_k, 0)
        self.assertTrue(any('backoff reset' in e for e in self.ev))

    def test_failure_restarts_the_healthy_clock(self):
        p = AP.Path('m-frtls', 'x')
        p.quarantine(0, 'a')
        p.record_bulk({'ok': True, 'bps': 900000, 'ttfb': 0.3}, 300)
        p.record_bulk({'ok': False, 'bps': 0, 'ttfb': 0, 'verdict': 'failed'}, 600)
        p.record_live(True, 1000)
        self.assertEqual(p.quar_k, 1)


class FamilyTest(Base):
    def test_udp_family_parks_and_probes_one_member(self):
        pl = pilot()
        now = 1000.0
        for t in ('m-hytun', 'm-hyfast', 'm-paqet'):
            pl.paths[t].quarantine(now, 'dead')
        probes = []
        pl.family_tick(now, probe=lambda tag, px: probes.append(tag) or (False, 0))
        st = pl.families['udp']
        self.assertTrue(st['active'])
        self.assertEqual(probes, [])
        self.assertTrue(any('UDP family quarantined' in e and 'next probe in 3 min' in e for e in self.ev))
        self.assertTrue(all(pl.paths[t].fam_hold for t in ('m-hytun', 'm-hyfast', 'm-paqet')))
        self.assertFalse(pl.paths['m-frtls'].fam_hold)
        # at the step: exactly one probe, failing -> next step 6 min, another representative
        pl.family_tick(now + 181, probe=lambda tag, px: probes.append(tag) or (False, 0))
        self.assertEqual(len(probes), 1)
        self.assertEqual(st['k'], 2)
        self.assertIn('next probe in 6 min', self.ev[-1])
        pl.family_tick(now + 181 + 361, probe=lambda tag, px: probes.append(tag) or (False, 0))
        self.assertEqual(len(probes), 2)
        self.assertNotEqual(probes[0], probes[1])
        self.assertIn('next probe in 15 min', self.ev[-1])

    def test_family_release_when_representative_answers(self):
        pl = pilot()
        for t in ('m-hytun', 'm-hyfast', 'm-paqet'):
            pl.paths[t].quarantine(0, 'dead')
        pl.family_tick(0, probe=lambda *a: (False, 0))
        pl.family_tick(200, probe=lambda *a: (True, 0.2))
        self.assertFalse(pl.families['udp']['active'])
        self.assertTrue(all(not pl.paths[t].fam_hold and pl.paths[t].quar_until <= 200 for t in ('m-hytun', 'm-hyfast', 'm-paqet')))
        self.assertIn('answers again', self.ev[-1])

    def test_no_family_quarantine_while_one_member_is_up(self):
        pl = pilot()
        pl.paths['m-hytun'].quarantine(0, 'dead'); pl.paths['m-paqet'].quarantine(0, 'dead')
        pl.family_tick(10, probe=lambda *a: (False, 0))
        self.assertFalse(pl.families.get('udp', {}).get('active', False))

    def test_state_reports_family(self):
        pl = pilot()
        for t in ('m-hytun', 'm-hyfast', 'm-paqet'):
            pl.paths[t].quarantine(0, 'dead')
        pl.family_tick(0, probe=lambda *a: (False, 0))
        pl.pinned = lambda: None
        st = pl.state(10)
        self.assertTrue(st['families']['udp']['quarantined'])
        self.assertEqual(st['families']['udp']['next_probe_s'], 170)
        self.assertTrue(st['paths']['m-hytun']['family_hold'])


class CrashTest(Base):
    def test_crash_loop_stops_unit_and_keeps_last_fatal_line(self):
        pl = pilot()
        n = {'v': 300}
        stopped, started = [], []

        def show(u):
            if u == 'maximus-tunnel-hy':
                return {'LoadState': 'loaded', 'NRestarts': str(n['v']), 'ActiveState': 'activating', 'Result': 'exit-code'}
            return {'LoadState': 'loaded', 'NRestarts': '0', 'ActiveState': 'active', 'Result': 'success'}
        fatal = lambda u: 'tunnel-hy: FATAL failed to initialize client: no route to host'
        for i in range(6):
            pl.crash_tick(1000 + 30 * i, show=show, stop=stopped.append, start=started.append, fatal=fatal)
            n['v'] += 1
        self.assertEqual(stopped, ['maximus-tunnel-hy'])
        cr = pl.paths['m-hytun'].crash
        self.assertEqual(cr['state'], 'crash-looping')
        self.assertIn('FATAL failed to initialize', cr['last_error'])
        self.assertEqual(pl.paths['m-hytun'].score(1200), 0)
        self.assertTrue(any('crash-looping' in e and 'last error: tunnel-hy: FATAL' in e for e in self.ev))
        # maximus-tunnel (m-bal) is never stopped
        self.assertNotIn('maximus-tunnel', stopped)
        # retry after CRASH_RETRY
        n['v'] = 0
        pl.crash_tick(1150 + 1800, show=show, stop=stopped.append, start=started.append, fatal=fatal)
        self.assertEqual(started, ['maximus-tunnel-hy'])
        self.assertEqual(cr['state'], 'retrying')

    def test_recovers_after_stable_window(self):
        pl = pilot()
        pl.units['maximus-ap-paqet'] = {'samples': [], 'retry_k': 1,
                                        'crash': {'unit': 'maximus-ap-paqet', 'state': 'retrying', 'retry_started': 0,
                                                  'stopped': True, 'retry_at': 0, 'last_error': 'x'}}
        pl.paths['m-paqet'].crash = pl.units['maximus-ap-paqet']['crash']
        show = lambda u: {'LoadState': 'loaded', 'NRestarts': '0', 'ActiveState': 'active', 'Result': 'success'}
        pl.crash_tick(100, show=show, stop=lambda u: None, start=lambda u: None, fatal=lambda u: '')
        self.assertIsNotNone(pl.paths['m-paqet'].crash)
        pl.crash_tick(400, show=show, stop=lambda u: None, start=lambda u: None, fatal=lambda u: '')
        self.assertIsNone(pl.paths['m-paqet'].crash)

    def test_start_limit_hit_counts_as_crash_loop(self):
        pl = pilot(('m-paqet', 'm-bal'))
        show = lambda u: ({'LoadState': 'loaded', 'NRestarts': '10', 'ActiveState': 'failed', 'Result': 'start-limit-hit'}
                          if u == 'maximus-ap-paqet' else {'LoadState': 'loaded', 'NRestarts': '0', 'ActiveState': 'active'})
        pl.crash_tick(0, show=show, stop=lambda u: None, start=lambda u: None, fatal=lambda u: 'paqet: fatal: bind')
        self.assertIsNotNone(pl.paths['m-paqet'].crash)
        self.assertTrue(any('start limit' in e for e in self.ev))

    def test_missing_unit_is_ignored(self):
        pl = pilot(('m-hyfast', 'm-bal'))
        show = lambda u: {'LoadState': 'not-found', 'NRestarts': '', 'ActiveState': 'inactive'}
        pl.crash_tick(0, show=show, stop=lambda u: None, start=lambda u: None, fatal=lambda u: '')
        self.assertIsNone(pl.paths['m-hyfast'].crash)

    def test_last_fatal_skips_systemd_lines(self):
        j = '\n'.join([
            'tunnel-hy: starting',
            'tunnel-hy: FATAL failed to initialize client: dial udp 1.2.3.4:443: no route to host',
            'maximus-tunnel-hy.service: Main process exited, code=exited, status=1/FAILURE',
            'maximus-tunnel-hy.service: Failed with result \'exit-code\'.',
            'maximus-tunnel-hy.service: Scheduled restart job, restart counter is at 321.',
        ])
        self.assertTrue(AP.last_fatal('maximus-tunnel-hy', j).startswith('tunnel-hy: FATAL failed to initialize client: dial udp'))


class BulkVerdictTest(Base):
    def test_slow_path_that_answers_is_a_warning(self):
        pl = pilot()
        r = {'ok': False, 'bps': 180000, 'min_bps': 60000, 'ttfb': 1.1, 'done': 1, 'of': 2, 'got': 700000,
             'codes': ['206', '206'], 'url': 'proof.ovh.net'}
        pl.classify('m-frtls', r, probe=lambda *a: (True, 0.3))
        self.assertEqual(r['verdict'], 'degraded')
        self.assertIn('1/2 streams cut', r['reason'])
        self.assertIn('slowest stream 60 KB/s < target 150 KB/s', r['reason'])
        p = pl.paths['m-frtls']
        for t in (10, 20, 30):
            p.record_bulk(dict(r), t)
        self.assertEqual(p.bulk_fails, 0)
        self.assertEqual(p.quar_until, 0)

    def test_dead_path_fails(self):
        pl = pilot()
        r = {'ok': False, 'bps': 0, 'min_bps': 0, 'ttfb': 0, 'done': 0, 'of': 2, 'got': 0, 'codes': ['000', '000'], 'url': 'x'}
        pl.classify('m-hytun', r, probe=lambda *a: (False, 0))
        self.assertEqual(r['verdict'], 'failed')
        self.assertIn('no data moved', r['reason'])
        self.assertIn('liveness check also failed', r['reason'])
        p = pl.paths['m-hytun']
        p.record_bulk(dict(r), 1); p.record_bulk(dict(r), 2)
        self.assertGreater(p.quar_until, 2)

    def test_bulk_logs_warning_not_failed(self):
        pl = pilot()
        AP_bulk = AP.bulk_probe
        try:
            AP.bulk_probe = lambda tag, px: {'ok': False, 'bps': 200000, 'min_bps': 90000, 'ttfb': 0.8, 'done': 2, 'of': 2,
                                             'got': 1048576, 'codes': ['206', '206'], 'url': 'x'}
            live = AP.live_probe
            AP.live_probe = lambda tag, px: (True, 0.2)
            pl.bulk('m-frtls')
        finally:
            AP.bulk_probe = AP_bulk
            AP.live_probe = live
        self.assertTrue(self.ev[-1].startswith('autopilot: WARNING bulk test of m-frtls below target'))
        self.assertNotIn('FAILED', self.ev[-1])


class DurTest(unittest.TestCase):
    def test_dur(self):
        self.assertEqual(AP.dur(90), '90 s')
        self.assertEqual(AP.dur(180), '3 min')
        self.assertEqual(AP.dur(360), '6 min')
        self.assertEqual(AP.dur(1800), '30 min')
        self.assertEqual(AP.dur(14400), '4 h')


if __name__ == '__main__':
    unittest.main()
