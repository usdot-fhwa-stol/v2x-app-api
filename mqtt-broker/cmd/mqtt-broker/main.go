// Command mqtt-broker runs the v2x-app-api MQTT broker.
package main

import (
	"context"
	"errors"
	"fmt"
	"log/slog"
	"net/http"
	"os"
	"os/signal"
	"syscall"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/adminapi"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/broker"
	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/settings"
)

func main() {
	if len(os.Args) > 1 && (os.Args[1] == "-version" || os.Args[1] == "--version") {
		fmt.Println(broker.Version)
		return
	}
	if len(os.Args) > 1 && os.Args[1] == "healthcheck" {
		os.Exit(healthcheck())
	}
	if err := run(); err != nil {
		slog.Error("mqtt-broker stopped", "error", err)
		os.Exit(1)
	}
}

func run() error {
	s, err := settings.Load()
	if err != nil {
		return err
	}
	log := newLogger(s)
	slog.SetDefault(log)

	ctx, stop := signal.NotifyContext(context.Background(), os.Interrupt, syscall.SIGTERM)
	defer stop()

	b, err := broker.New(ctx, s, log)
	if err != nil {
		return err
	}
	if s.AdminToken == "" {
		log.Warn("MQTT_BROKER_ADMIN_TOKEN is not set; the runtime admin API is disabled")
	}

	adminErr, brokerErr := make(chan error, 1), make(chan error, 1)
	go func() {
		h := adminapi.Handler(b, s.AdminToken, b.Metrics().Registry, log)
		if err := adminapi.Serve(ctx, s.AdminAddress, h, log); err != nil && !errors.Is(err, http.ErrServerClosed) {
			adminErr <- fmt.Errorf("admin API: %w", err)
		}
	}()
	go func() { brokerErr <- b.Run(ctx) }()

	select {
	case err := <-brokerErr:
		return err
	case err := <-adminErr:
		stop()
		<-brokerErr // the broker still has to close its message store
		return err
	}
}

func newLogger(s *settings.Settings) *slog.Logger {
	var level slog.Level
	switch s.LogLevel {
	case "debug":
		level = slog.LevelDebug
	case "warn":
		level = slog.LevelWarn
	case "error":
		level = slog.LevelError
	default:
		level = slog.LevelInfo
	}
	opts := &slog.HandlerOptions{Level: level}
	if s.LogFormat == "text" {
		return slog.New(slog.NewTextHandler(os.Stdout, opts))
	}
	return slog.New(slog.NewJSONHandler(os.Stdout, opts))
}

// healthcheck lets the distroless image check readiness without a shell or curl.
func healthcheck() int {
	addr := os.Getenv("MQTT_BROKER_ADMIN_ADDRESS")
	if addr == "" {
		addr = ":8081"
	}
	if addr[0] == ':' {
		addr = "127.0.0.1" + addr
	}
	resp, err := http.Get("http://" + addr + "/readyz") // NOSONAR: local container loopback healthcheck
	if err != nil {
		return 1
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return 1
	}
	return 0
}
