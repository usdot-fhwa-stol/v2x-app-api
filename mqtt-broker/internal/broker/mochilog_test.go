package broker

import (
	"bytes"
	"errors"
	"io"
	"log/slog"
	"net"
	"strings"
	"testing"

	"github.com/usdot-fhwa-stol/server/v2/packets"
)

func TestMochiLoggerNamesEmptyMessagesAndDemotesRoutineErrors(t *testing.T) {
	var buf bytes.Buffer
	log := newMochiLogger(slog.New(slog.NewTextHandler(&buf, &slog.HandlerOptions{Level: slog.LevelInfo})))

	log.Warn("", "listener", "tcp", "error", packets.ErrBadUsernameOrPassword)
	log.Warn("", "error", io.EOF)
	log.Warn("", "error", &net.OpError{Op: "read", Err: net.ErrClosed})
	if buf.Len() != 0 {
		t.Fatalf("routine connection errors should be debug, got %q", buf.String())
	}

	log.Warn("", "error", errors.New("read: connection reset"))
	out := buf.String()
	if !strings.Contains(out, "level=WARN") || !strings.Contains(out, `msg="client connection ended with an error"`) ||
		!strings.Contains(out, "connection reset") {
		t.Fatalf("unexpected record %q", out)
	}

	buf.Reset()
	log.With("component", "x").Info("started")
	if !strings.Contains(buf.String(), "msg=started") || !strings.Contains(buf.String(), "component=x") {
		t.Fatalf("normal records must pass through, got %q", buf.String())
	}
}

func TestMochiLoggerSummarizesPackets(t *testing.T) {
	pk := packets.Packet{
		FixedHeader: packets.FixedHeader{Type: packets.Publish},
		TopicName:   "a/b",
		PacketID:    7,
		Payload:     []byte("secret"),
		Connect:     packets.ConnectParams{Password: []byte("secret")},
	}
	const summary = `{"type":"Publish","topic":"a/b","packet_id":7,"payload_bytes":6}`
	for name, write := range map[string]func(*slog.Logger){
		"value":            func(l *slog.Logger) { l.Debug("m", "p", pk) },
		"pointer":          func(l *slog.Logger) { l.Debug("m", "p", &pk) },
		"empty message":    func(l *slog.Logger) { l.Debug("", "p", pk) },
		"group":            func(l *slog.Logger) { l.Debug("m", slog.Group("g", slog.Group("h", "p", pk))) },
		"With":             func(l *slog.Logger) { l.With("p", &pk).Debug("m") },
		"With a group":     func(l *slog.Logger) { l.With(slog.Group("g", "p", pk)).Debug("m") },
		"WithGroup":        func(l *slog.Logger) { l.WithGroup("g").Debug("m", "p", pk) },
		"With, then group": func(l *slog.Logger) { l.With("p", pk).WithGroup("g").Debug("m", "n", 1) },
	} {
		t.Run(name, func(t *testing.T) {
			var buf bytes.Buffer
			write(newMochiLogger(slog.New(slog.NewJSONHandler(&buf, &slog.HandlerOptions{Level: slog.LevelDebug}))))
			if out := buf.String(); !strings.Contains(out, `"p":`+summary) || strings.Contains(out, "c2VjcmV0") {
				t.Errorf("got %s", out)
			}
		})
	}
	var none *packets.Packet
	newMochiLogger(slog.New(slog.NewTextHandler(io.Discard, nil))).Info("m", "p", none)
}
