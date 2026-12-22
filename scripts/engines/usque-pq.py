#!/usr/bin/env python3
"""MAXIMUS patch for the pinned usque source (scripts/engines/usque.sh): post-quantum hybrid key exchange.

usque dials MASQUE with Go's crypto/tls (HTTP/2 over TLS) and quic-go (HTTP/3 over QUIC), and quic-go takes the same
crypto/tls config. This patch
  - sets the key exchanges every MASQUE handshake offers: X25519MLKEM768 (hybrid X25519 + ML-KEM-768) first, X25519 as
    the fallback, P-256 only as a last resort (api/maximus_pq.go, MaximusCurvePreferences);
  - prints the key exchange each MASQUE handshake actually negotiated (tls.ConnectionState.CurveID), one fixed line
    per handshake: MAXIMUS_USQUE_TLS_GROUP:<h2|h3>:<IANA id>. The app shows its post-quantum badge only from that line.
The proxy's own TLS (HTTP/2 through an HTTPS proxy from the environment) is not the MASQUE handshake and is not reported.

It also carries one upstream security fix, backported to v4.2.1:
  - usque fe515ae4d64d ("api: fix: Fail closed when endpoint sends no certificate", released in v5.0.0): the endpoint
    public-key pin refuses a handshake whose certificate list is empty instead of accepting it unchecked.

Usage: usque-pq.py <usque source dir> [--with-tests]
Every anchor must match exactly once, so a changed upstream fails the build instead of silently shipping unpatched.
"""
from __future__ import annotations

import shutil
import sys
from pathlib import Path

HERE = Path(__file__).resolve().parent / 'usque-pq'


def replace(path: Path, old: str, new: str) -> None:
    text = path.read_text()
    if text.count(old) != 1:
        raise SystemExit(f'usque PQ patch: anchor not found exactly once in {path.name}: {old.strip()[:80]!r}')
    path.write_text(text.replace(old, new))


PATCHES: list[tuple[str, str]] = [
    # 1. Key exchange offer: hybrid first, X25519 fallback.
    ('''		/*CurvePreferences: []tls.CurveID{
			tls.CurveP256,
		},*/
	}''', '''		/*CurvePreferences: []tls.CurveID{
			tls.CurveP256,
		},*/
		// MAXIMUS: post-quantum hybrid key exchange first (X25519MLKEM768), X25519 fallback.
		CurvePreferences: MaximusCurvePreferences(),
	}'''),
    # 2. HTTP/3: report after the QUIC handshake.
    ('''	conn, err := qtr.Dial(ctx, endpoint, tlsConfig, quicConfig)
	if err != nil {
		_ = udpConn.Close()
		return nil, nil, nil, nil, err
	}
''', '''	conn, err := qtr.Dial(ctx, endpoint, tlsConfig, quicConfig)
	if err != nil {
		_ = udpConn.Close()
		return nil, nil, nil, nil, err
	}
	maximusReportTLSGroup("h3", conn.ConnectionState().TLS)
'''),
    # 3. HTTP/2 direct: report after the TLS handshake.
    ('''				tlsConn := tls.Client(conn, tlsConfig)
				if err := tlsConn.HandshakeContext(ctx); err != nil {
					_ = conn.Close()
					return nil, err
				}
				return tlsConn, nil''', '''				tlsConn := tls.Client(conn, tlsConfig)
				if err := tlsConn.HandshakeContext(ctx); err != nil {
					_ = conn.Close()
					return nil, err
				}
				maximusReportTLSGroup("h2", tlsConn.ConnectionState())
				return tlsConn, nil'''),
    # 4. HTTP/2 through a proxy from the environment: report the MASQUE handshake only, not the proxy's.
    ('''			tlsConn := tls.Client(conn, dialTLSConfig)
			if err := tlsConn.HandshakeContext(ctx); err != nil {
				_ = conn.Close()
				return nil, err
			}
			return tlsConn, nil''', '''			tlsConn := tls.Client(conn, dialTLSConfig)
			if err := tlsConn.HandshakeContext(ctx); err != nil {
				_ = conn.Close()
				return nil, err
			}
			if dialTLSConfig == tlsConfig {
				maximusReportTLSGroup("h2", tlsConn.ConnectionState())
			}
			return tlsConn, nil'''),
    # 5. Security backport of upstream fe515ae4d64d (usque v5.0.0): the endpoint key pin fails closed when the
    #    endpoint sends no certificate, instead of returning nil and skipping the pin check.
    ('''		tlsConfig.VerifyPeerCertificate = func(rawCerts [][]byte, verifiedChains [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				return nil
			}''', '''		tlsConfig.VerifyPeerCertificate = func(rawCerts [][]byte, verifiedChains [][]*x509.Certificate) error {
			if len(rawCerts) == 0 {
				// MAXIMUS: backport of usque fe515ae4d64d, fail closed without a certificate.
				return errors.New("endpoint sent no certificate")
			}'''),
]


def patch(src: Path, with_tests: bool = False) -> None:
    masque = src / 'api' / 'masque.go'
    for old, new in PATCHES:
        replace(masque, old, new)
    shutil.copyfile(HERE / 'maximus_pq.go', src / 'api' / 'maximus_pq.go')
    if with_tests:
        shutil.copyfile(HERE / 'maximus_pq_test.go', src / 'api' / 'maximus_pq_test.go')
    print('usque post-quantum key exchange patch applied (X25519MLKEM768 first, X25519 fallback; negotiated group reported; '
          'endpoint pin fails closed without a certificate, upstream fe515ae)')


if __name__ == '__main__':
    if len(sys.argv) < 2:
        raise SystemExit(__doc__)
    patch(Path(sys.argv[1]), '--with-tests' in sys.argv[2:])
