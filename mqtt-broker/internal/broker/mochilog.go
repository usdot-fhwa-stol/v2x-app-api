package broker

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net"

	"github.com/usdot-fhwa-stol/server/v2/packets"
)

// mochiHandler tidies the log records Mochi writes. Its listeners log every
// connection that ends with an error as a warning with an empty message,
// including refused logins, which the auth hook already logs with a reason,
// and clients that simply closed their connection. Those records get a
// message, and the routine ones drop to debug.
//
// Mochi also logs whole packets, which hold passwords and payloads. The handler
// replaces each packet with a summary.
type mochiHandler struct {
	slog.Handler
}

func newMochiLogger(log *slog.Logger) *slog.Logger {
	return slog.New(mochiHandler{log.Handler()})
}

func (h mochiHandler) Handle(ctx context.Context, r slog.Record) error {
	out := slog.NewRecord(r.Time, r.Level, r.Message, r.PC)
	if r.Message == "" {
		out.Message = "client connection ended with an error"
	}
	r.Attrs(func(a slog.Attr) bool {
		if r.Message == "" && a.Key == "error" {
			if err, ok := a.Value.Any().(error); ok && routine(err) {
				out.Level = slog.LevelDebug
			}
		}
		out.AddAttrs(summarizePackets(a))
		return true
	})
	if !h.Handler.Enabled(ctx, out.Level) {
		return nil
	}
	return h.Handler.Handle(ctx, out)
}

func (h mochiHandler) WithAttrs(attrs []slog.Attr) slog.Handler {
	return mochiHandler{h.Handler.WithAttrs(summarizeAll(attrs))}
}

func (h mochiHandler) WithGroup(name string) slog.Handler {
	return mochiHandler{h.Handler.WithGroup(name)}
}

// summarizePackets replaces a packet in a, or in a group in a, with its type,
// topic, packet ID and payload size.
func summarizePackets(a slog.Attr) slog.Attr {
	a.Value = a.Value.Resolve()
	switch a.Value.Kind() {
	case slog.KindGroup:
		a.Value = slog.GroupValue(summarizeAll(a.Value.Group())...)
	case slog.KindAny:
		switch pk := a.Value.Any().(type) {
		case packets.Packet:
			a.Value = packetSummary(&pk)
		case *packets.Packet:
			if pk != nil {
				a.Value = packetSummary(pk)
			}
		}
	}
	return a
}

func summarizeAll(attrs []slog.Attr) []slog.Attr {
	out := make([]slog.Attr, len(attrs))
	for i, a := range attrs {
		out[i] = summarizePackets(a)
	}
	return out
}

func packetSummary(pk *packets.Packet) slog.Value {
	return slog.GroupValue(
		slog.String("type", packets.PacketNames[pk.FixedHeader.Type]),
		slog.String("topic", pk.TopicName),
		slog.Int("packet_id", int(pk.PacketID)),
		slog.Int("payload_bytes", len(pk.Payload)),
	)
}

// routine reports whether a connection error needs no attention: a refused
// login, a client closing its connection, or the broker closing it.
func routine(err error) bool {
	return errors.Is(err, packets.ErrBadUsernameOrPassword) || errors.Is(err, packets.ErrNotAuthorized) ||
		errors.Is(err, io.EOF) || errors.Is(err, net.ErrClosed)
}
