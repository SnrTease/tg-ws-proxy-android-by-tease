package awgcore

import (
	"crypto/rand"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"strconv"
	"strings"
	"sync"
	"syscall"

	"github.com/amnezia-vpn/amneziawg-go/conn"
	"github.com/amnezia-vpn/amneziawg-go/device"
	"github.com/amnezia-vpn/amneziawg-go/tun"
	"golang.org/x/crypto/curve25519"
)

// Logger receives log lines from amneziawg-go in Android.
type Logger interface {
	Log(level int32, msg string)
}

var (
	mu     sync.Mutex
	active *device.Device
)

// GenerateKeypair returns a WireGuard/AmneziaWG X25519 keypair formatted as
// "<privateBase64>\n<publicBase64>".
func GenerateKeypair() (string, error) {
	var priv [32]byte
	if _, err := rand.Read(priv[:]); err != nil {
		return "", fmt.Errorf("rand: %w", err)
	}
	// Standard WireGuard clamping for X25519.
	priv[0] &= 248
	priv[31] &= 127
	priv[31] |= 64

	var pub [32]byte
	curve25519.ScalarBaseMult(&pub, &priv)

	return base64.StdEncoding.EncodeToString(priv[:]) + "\n" + base64.StdEncoding.EncodeToString(pub[:]), nil
}

// StartTunnel starts an AmneziaWG/WireGuard tunnel on the given Android VpnService
// TUN file descriptor. It takes ownership of tunFd (closes it on error or StopTunnel).
func StartTunnel(tunFd int32, uapiConfig string, logger Logger) error {
	mu.Lock()
	defer mu.Unlock()

	if active != nil {
		active.Close()
		active = nil
	}

	fd := int(tunFd)
	tunDev, _, err := tun.CreateUnmonitoredTUNFromFD(fd)
	if err != nil {
		_ = syscall.Close(fd)
		return fmt.Errorf("create tun: %w", err)
	}

	devLogger := &device.Logger{
		Verbosef: func(format string, args ...any) {
			if logger != nil {
				logger.Log(0, fmt.Sprintf(format, args...))
			}
		},
		Errorf: func(format string, args ...any) {
			if logger != nil {
				logger.Log(2, fmt.Sprintf(format, args...))
			}
		},
	}

	bind := conn.NewDefaultBind()
	dev := device.NewDevice(tunDev, bind, devLogger)

	if err := dev.IpcSet(uapiConfig); err != nil {
		dev.Close()
		return fmt.Errorf("ipc set: %w", err)
	}

	if err := dev.Up(); err != nil {
		dev.Close()
		return fmt.Errorf("device up: %w", err)
	}

	active = dev
	return nil
}

// UpdateConfig hot-reloads UAPI settings (e.g. rotating WARP endpoint) without
// recreating the Android TUN interface.
func UpdateConfig(uapiConfig string) error {
	mu.Lock()
	dev := active
	mu.Unlock()
	if dev == nil {
		return fmt.Errorf("tunnel not running")
	}
	return dev.IpcSet(uapiConfig)
}

// StopTunnel shuts down the active tunnel and closes its TUN descriptor.
func StopTunnel() {
	mu.Lock()
	dev := active
	active = nil
	mr := activeMasque
	activeMasque = nil
	mu.Unlock()
	if dev != nil {
		dev.Close()
	}
	if mr != nil {
		mr.stop()
	}
}

// IsRunning reports whether a tunnel is currently active.
func IsRunning() bool {
	mu.Lock()
	defer mu.Unlock()
	return active != nil || activeMasque != nil
}

type tunnelStats struct {
	RxBytes           int64 `json:"rx"`
	TxBytes           int64 `json:"tx"`
	LastHandshakeSec  int64 `json:"lastHandshake"`
}

// GetStats returns JSON {"rx":..., "tx":..., "lastHandshake":...} from the active device.
func GetStats() string {
	mu.Lock()
	dev := active
	mr := activeMasque
	mu.Unlock()
	if mr != nil {
		st := tunnelStats{
			RxBytes:          mr.rxBytes.Load(),
			TxBytes:          mr.txBytes.Load(),
			LastHandshakeSec: mr.lastHs.Load(),
		}
		b, _ := json.Marshal(st)
		return string(b)
	}
	if dev == nil {
		return `{"rx":0,"tx":0,"lastHandshake":0}`
	}
	raw, err := dev.IpcGet()
	if err != nil {
		return `{"rx":0,"tx":0,"lastHandshake":0}`
	}
	var st tunnelStats
	for _, line := range strings.Split(raw, "\n") {
		idx := strings.IndexByte(line, '=')
		if idx <= 0 {
			continue
		}
		k := line[:idx]
		v := line[idx+1:]
		n, err := strconv.ParseInt(v, 10, 64)
		if err != nil {
			continue
		}
		switch k {
		case "rx_bytes":
			st.RxBytes += n
		case "tx_bytes":
			st.TxBytes += n
		case "last_handshake_time_sec":
			if n > st.LastHandshakeSec {
				st.LastHandshakeSec = n
			}
		}
	}
	b, _ := json.Marshal(st)
	return string(b)
}

// Version returns the backend identifier.
func Version() string {
	return "amneziawg-go-1.0.4"
}
