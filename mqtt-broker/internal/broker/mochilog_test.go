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
