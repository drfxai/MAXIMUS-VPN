"""Tests for the usque patch (usque-pq.py): post-quantum key exchange and the fe515ae fail-closed pin backport. The Go side runs real TLS/QUIC handshakes in go-engines.yml."""
from __future__ import annotations

import importlib.util
import tempfile
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
spec = importlib.util.spec_from_file_location('usque_pq', HERE / 'usque-pq.py')
usque_pq = importlib.util.module_from_spec(spec)
spec.loader.exec_module(usque_pq)


class UsquePqPatchTest(unittest.TestCase):
    def tree(self, text: str) -> Path:
        root = Path(tempfile.mkdtemp())
        (root / 'api').mkdir()
        (root / 'api' / 'masque.go').write_text(text)
        return root

    def fixture(self) -> str:
        return '\n// ...\n'.join(old for old, _ in usque_pq.PATCHES)

    def test_every_anchor_is_patched_and_the_go_file_is_added(self):
        root = self.tree(self.fixture())
        usque_pq.patch(root)
        out = (root / 'api' / 'masque.go').read_text()
        self.assertIn('CurvePreferences: MaximusCurvePreferences(),', out)
        self.assertEqual(out.count('maximusReportTLSGroup("h3"'), 1)
        self.assertEqual(out.count('maximusReportTLSGroup("h2"'), 2)
        # The HTTPS proxy's own handshake is never reported as the MASQUE one.
        self.assertIn('if dialTLSConfig == tlsConfig {\n\t\t\t\tmaximusReportTLSGroup("h2"', out)
        # Backport of upstream fe515ae: the key pin fails closed without a certificate.
        self.assertIn('if len(rawCerts) == 0 {', out)
        self.assertIn('return errors.New("endpoint sent no certificate")', out)
        self.assertNotIn('if len(rawCerts) == 0 {\n\t\t\t\treturn nil', out)
        self.assertTrue((root / 'api' / 'maximus_pq.go').is_file())
        self.assertFalse((root / 'api' / 'maximus_pq_test.go').exists())

    def test_with_tests_copies_the_go_tests(self):
        root = self.tree(self.fixture())
        usque_pq.patch(root, with_tests=True)
        self.assertTrue((root / 'api' / 'maximus_pq_test.go').is_file())

    def test_a_changed_upstream_fails_instead_of_shipping_unpatched(self):
        root = self.tree(self.fixture().replace('qtr.Dial(ctx', 'qtr.DialEarly(ctx'))
        with self.assertRaises(SystemExit):
            usque_pq.patch(root)

    def test_go_offers_hybrid_first_then_x25519(self):
        go = (HERE / 'usque-pq' / 'maximus_pq.go').read_text()
        self.assertIn('[]tls.CurveID{tls.X25519MLKEM768, tls.X25519, tls.CurveP256}', go)
        self.assertIn('MAXIMUS_USQUE_TLS_GROUP:', go)


if __name__ == '__main__':
    unittest.main()
