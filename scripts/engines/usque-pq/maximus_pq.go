// MAXIMUS VPN patch for usque (scripts/engines/usque.sh, applied by scripts/engines/usque-pq.py).
//
// Post-quantum hybrid key exchange for the MASQUE handshakes (HTTP/3 over QUIC and HTTP/2 over TLS): the client offers
// X25519MLKEM768 (classical X25519 + ML-KEM-768) first, with plain X25519 as the fallback and P-256 only as a last
// resort for a server that has neither. After each MASQUE handshake the engine prints the key exchange it actually
// negotiated on one fixed line, so the app shows its post-quantum badge only for a real hybrid handshake:
//
//	MAXIMUS_USQUE_TLS_GROUP:<h2|h3>:<IANA group id>
//
// Only the numeric group id is printed: no address, name, key or certificate.
package api

import (
	"crypto/tls"
	"fmt"
	"io"
	"os"
	"sync"
)

// MaximusTLSGroupPrefix starts the line that reports the negotiated key exchange.
const MaximusTLSGroupPrefix = "MAXIMUS_USQUE_TLS_GROUP:"

// MaximusCurvePreferences is the key exchange list every MASQUE handshake offers. crypto/tls picks the key shares in its
// own preference order (hybrid first), so the client sends X25519MLKEM768 and X25519 shares and the server chooses.
func MaximusCurvePreferences() []tls.CurveID {
	return []tls.CurveID{tls.X25519MLKEM768, tls.X25519, tls.CurveP256}
}

// MaximusIsHybrid reports whether id is a hybrid classical + post-quantum (ML-KEM) key exchange.
func MaximusIsHybrid(id tls.CurveID) bool {
	switch id {
	case tls.X25519MLKEM768, tls.SecP256r1MLKEM768, tls.SecP384r1MLKEM1024:
		return true
	}
	return false
}

// maximusTLSGroupLine is the fixed report line for one handshake.
func maximusTLSGroupLine(carrier string, id tls.CurveID) string {
	return fmt.Sprintf("%s%s:%d", MaximusTLSGroupPrefix, carrier, uint16(id))
}

var (
	maximusTLSGroupMu  sync.Mutex
	maximusTLSGroupOut io.Writer = os.Stderr
)

// maximusReportTLSGroup prints the key exchange the handshake on carrier ("h2" or "h3") negotiated. A group id of 0
// means crypto/tls did not report one; the app treats it like a classical handshake (no badge).
func maximusReportTLSGroup(carrier string, cs tls.ConnectionState) {
	maximusTLSGroupMu.Lock()
	defer maximusTLSGroupMu.Unlock()
	_, _ = fmt.Fprintln(maximusTLSGroupOut, maximusTLSGroupLine(carrier, cs.CurveID))
}
