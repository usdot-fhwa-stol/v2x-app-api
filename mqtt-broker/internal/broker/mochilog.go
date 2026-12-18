package broker

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net"

	"github.com/usdot-fhwa-stol/server/v2/packets"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/freshness"
)

// mochiHandler tidies the log records Mochi writes. Its listeners log every
// connection that ends with an error as a warning with an empty message,
// including refused logins, which the auth hook already logs with a reason,
// and clients that simply closed their connection. Those records get a
// message, and the routine ones drop to debug.
type mochiHandler struct {
	slog.Handler
}

func newMochiLogger(log *slog.Logger) *slog.Logger {
	return slog.New(mochiHandler{log.Handler()})
}

func (h mochiHandler) Handle(ctx context.Context, r slog.Record) error {
	// Mochi includes the whole packet in its error log. The freshness hook
	// already logs the refusal without the payload.
	if r.Message == "publish packet error" {
		var refused bool
		r.Attrs(func(a slog.Attr) bool {
			refused = a.Key == "hook" && a.Value.String() == freshness.HookID
			return !refused
		})
		if refused {
			return nil
		}
	}
	if r.Message != "" {
		return h.Handler.Handle(ctx, r)
	}
	out := slog.NewRecord(r.Time, r.Level, "client connection ended with an error", r.PC)
	r.Attrs(func(a slog.Attr) bool {
		if a.Key == "error" {
			if err, ok := a.Value.Any().(error); ok && routine(err) {
				out.Level = slog.LevelDebug
			}
		}
		out.AddAttrs(a)
		return true
	})
	if !h.Handler.Enabled(ctx, out.Level) {
		return nil
	}
	return h.Handler.Handle(ctx, out)
}

func (h mochiHandler) WithAttrs(attrs []slog.Attr) slog.Handler {
	return mochiHandler{h.Handler.WithAttrs(attrs)}
}

func (h mochiHandler) WithGroup(name string) slog.Handler {
	return mochiHandler{h.Handler.WithGroup(name)}
}

// routine reports whether a connection error needs no attention: a refused
// login, a client closing its connection, or the broker closing it.
func routine(err error) bool {
	return errors.Is(err, packets.ErrBadUsernameOrPassword) || errors.Is(err, packets.ErrNotAuthorized) ||
		errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed)
}
