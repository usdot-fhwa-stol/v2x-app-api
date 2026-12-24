package store

import (
	"context"
	"errors"
	"io"
	"log/slog"
	"net"
	"sync/atomic"
	"testing"
	"time"

	"github.com/jackc/pgx/v5/pgproto3"
)

var discard = slog.New(slog.NewTextHandler(io.Discard, nil))

func TestOpenRejectsInvalidURL(t *testing.T) {
	if _, err := Open(t.Context(), "postgres://localhost:notaport/db", discard); err == nil {
		t.Error("invalid database URL accepted")
	}
}

// TestLoadReturnsAtDeadline uses a server that completes the login and then
// never answers, like a database whose tables are locked.
func TestLoadReturnsAtDeadline(t *testing.T) {
	l, err := net.Listen("tcp", "127.0.0.1:0")
	if err != nil {
		t.Fatal(err)
	}
	defer l.Close()
	var logins atomic.Int32
	go func() {
		for {
			c, err := l.Accept()
			if err != nil {
				return
			}
			go func() {
				defer c.Close()
				b := pgproto3.NewBackend(c, c)
				if m, err := b.ReceiveStartupMessage(); err != nil {
					return
				} else if _, ok := m.(*pgproto3.StartupMessage); !ok {
					return // a cancel request
				}
				logins.Add(1)
				b.Send(&pgproto3.AuthenticationOk{})
				b.Send(&pgproto3.ReadyForQuery{TxStatus: 'I'})
				err := b.Flush()
				for err == nil {
					var m pgproto3.FrontendMessage
					if m, err = b.Receive(); err == nil {
						if _, ok := m.(*pgproto3.Terminate); ok {
							return
						}
					}
				}
			}()
		}
	}()

	s, err := Open(t.Context(), "postgres://u:p@"+l.Addr().String()+"/db?sslmode=disable", discard)
	if err != nil {
		t.Fatal(err)
	}
	defer s.Close()
	// The second load must not be stuck behind the first one's connection.
	for i := range 2 {
		ctx, cancel := context.WithTimeout(t.Context(), 300*time.Millisecond)
		start := time.Now()
		_, err = s.Load(ctx)
		cancel()
		if !errors.Is(err, context.DeadlineExceeded) {
			t.Errorf("load %d: got error %v, want deadline exceeded", i, err)
		}
		if took := time.Since(start); took > 3*time.Second {
			t.Errorf("load %d returned after %v", i, took)
		}
	}
	if logins.Load() < 2 {
		t.Error("the second load must use a new connection")
	}
}
