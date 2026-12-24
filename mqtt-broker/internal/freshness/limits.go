// Package freshness checks the generation time of incoming J2735 MessageFrames.
package freshness

import (
	"errors"
	"fmt"
	"strconv"
	"strings"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/freshness/wire"
)

var (
	ErrStale            = errors.New("J2735 generation time exceeds age limit")
	ErrMalformed        = errors.New("invalid J2735 frame or timestamp")
	ErrTypeMismatch     = errors.New("J2735 message type mismatch")
	ErrInvalidEnvelope  = errors.New("invalid J2735 envelope")
	ErrInvalidFrame     = errors.New("invalid J2735 UPER MessageFrame")
	ErrInvalidTimestamp = errors.New("invalid J2735 timestamp")
)

type checkError struct {
	sentinel  error
	malformed bool
	detail    string
}

func (e *checkError) Error() string { return e.detail }

func (e *checkError) Is(target error) bool {
	return target == e.sentinel || (e.malformed && target == ErrMalformed)
}

func envelopeErr(detail string) error {
	return &checkError{sentinel: ErrInvalidEnvelope, malformed: true, detail: "invalid J2735 envelope: " + detail}
}

// Codes follow j2735_message_ids. Only types with a message clock belong here.
var codes = map[int]string{
	18: "MAP", 19: "SPAT", 20: "BSM", 21: "CSR", 22: "EVA", 23: "ICA",
	24: "NMEA", 25: "PDM", 26: "PVD", 27: "RSA", 28: "RTCM", 29: "SRM",
	30: "SSM", 31: "TIM", 32: "PSM", 36: "PDRM", 37: "TAM", 40: "CCM",
	41: "SDSM", 42: "MSCM", 48: "RUCCM", 49: "RUCRM", 50: "TLSM",
}

// These types carry only the milliseconds within a minute. Their computed age is
// always below millisOnlyMaxAge, because the clock reader allows one second of
// positive skew before it assigns a mark to the previous minute.
var millisOnly = map[string]bool{"BSM": true, "PSM": true, "CCM": true}

const millisOnlyMaxAge = 59 * time.Second

type Limits map[string]time.Duration

func ParseLimits(s string) (Limits, error) {
	if strings.TrimSpace(s) == "" {
		return nil, nil
	}
	limits := Limits{}
	for entry := range strings.SplitSeq(s, ",") {
		name, value, _ := strings.Cut(entry, "=")
		name = strings.ToUpper(strings.TrimSpace(name))
		supported := false
		for _, code := range codes {
			if code == name {
				supported = true
				break
			}
		}
		if !supported {
			return nil, fmt.Errorf("unsupported J2735 clock %q", name)
		}
		if _, exists := limits[name]; exists {
			return nil, fmt.Errorf("duplicate age limit for %s", name)
		}
		limit, err := time.ParseDuration(strings.TrimSpace(value))
		if err != nil || limit <= 0 {
			return nil, fmt.Errorf("expected a positive duration for %s", name)
		}
		if millisOnly[name] && limit >= millisOnlyMaxAge {
			return nil, fmt.Errorf("age limit for %s must be below %s: it carries only milliseconds within a minute, so an older message can't be recognized", name, millisOnlyMaxAge)
		}
		limits[name] = limit
	}
	return limits, nil
}

func topicCode(topic string) string {
	if path, ok := strings.CutPrefix(topic, "v1/g32/"); ok {
		i := strings.LastIndexByte(path, '/')
		if i < 1 {
			return ""
		}
		id, _ := strconv.Atoi(path[i+1:])
		return codes[id]
	}
	if code, rest, ok := strings.Cut(topic, "/"); ok && strings.HasPrefix(rest, "unsigned/J2735/") {
		return strings.ToUpper(code)
	}
	if _, rest, ok := strings.Cut(topic, "/j2735/"); ok {
		code, _, _ := strings.Cut(rest, "/")
		return strings.ToUpper(code)
	}
	return ""
}

// Check runs only for configured topics. A mismatch cannot substitute another
// type's clock. Unknown generation times do not establish that a frame is old.
func (l Limits) Check(topic string, payload []byte, now time.Time) error {
	code := topicCode(topic)
	limit, enabled := l[code]
	if !enabled {
		return nil
	}
	data, err := unwrap(payload)
	if err != nil || data == nil {
		return err
	}
	frame, err := wire.DecodeFrame(data)
	if err != nil {
		return &checkError{sentinel: ErrInvalidFrame, malformed: true, detail: "invalid J2735 UPER MessageFrame"}
	}
	if len(frame.Body) == 0 {
		return &checkError{sentinel: ErrInvalidFrame, malformed: true, detail: "invalid J2735 UPER MessageFrame: empty body"}
	}
	if actual := codes[int(frame.Id)]; actual != code {
		detail := fmt.Sprintf("J2735 message type mismatch: topic expects %s, frame id=%d", code, frame.Id)
		if actual != "" {
			detail = fmt.Sprintf("J2735 message type mismatch: topic expects %s, frame is %s (id=%d)", code, actual, frame.Id)
		}
		return &checkError{sentinel: ErrTypeMismatch, malformed: true, detail: detail}
	}
	stamp, err := wire.Timestamp(frame, now.UTC())
	if err != nil {
		return &checkError{sentinel: ErrInvalidTimestamp, malformed: true, detail: fmt.Sprintf("invalid J2735 timestamp: %v", err)}
	}
	if age := now.Sub(stamp); !stamp.IsZero() && age > limit {
		return &checkError{sentinel: ErrStale, detail: fmt.Sprintf("J2735 message age %s exceeds %s limit", age.Round(time.Millisecond), limit)}
	}
	return nil
}
