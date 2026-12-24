package freshness

import (
	"encoding/hex"
	"errors"
	"os"
	"slices"
	"strings"
	"testing"
	"time"

	"github.com/usdot-fhwa-stol/v2x-app-api/mqtt-broker/internal/freshness/wire"
	"google.golang.org/protobuf/encoding/protowire"
)

func sample(t *testing.T, name string) []byte {
	t.Helper()
	data, err := os.ReadFile("../../scripts/j2735/" + name + "_MF.hex")
	if err != nil {
		t.Fatal(err)
	}
	frame, err := hex.DecodeString(strings.TrimSpace(string(data)))
	if err != nil {
		t.Fatal(err)
	}
	return frame
}

// Compare the broker fixtures with timestamps from the independent 2024
// codecs. A minute-only clock represents the entire indicated minute.
func TestFrameTimestamps(t *testing.T) {
	start := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	now := time.Date(2026, 12, 31, 23, 59, 59, 900000000, time.UTC)
	minute := func(m int) time.Time { return start.Add(time.Duration(m+1)*time.Minute - time.Nanosecond) }
	for name, want := range map[string]time.Time{
		"MAP":   minute(350353),
		"SPAT1": now.Truncate(time.Minute).Add(35176 * time.Millisecond),
		"SPAT2": minute(336511),
		"BSM":   now.Truncate(time.Minute).Add(59299 * time.Millisecond),
		"PSM":   now.Truncate(time.Minute).Add(49141 * time.Millisecond),
		"RTCM":  minute(58096),
		"SRM":   start.Add(150383*time.Minute + 46389*time.Millisecond),
		"SSM":   start.Add(386361*time.Minute + 56467*time.Millisecond),
		"TIM":   minute(130462),
		"SDSM":  time.Date(2146, 7, 11, 19, 54, 14, 29000000, time.UTC).Add(569 * time.Minute),
		"RSM":   {}, // event start is not a generation time
	} {
		frame, err := wire.DecodeFrame(sample(t, name))
		if err != nil {
			t.Fatalf("%s: %v", name, err)
		}
		got, err := wire.Timestamp(frame, now)
		if err != nil || !got.Equal(want) {
			t.Errorf("%s: got %v, %v; want %v", name, got, err, want)
		}
	}
}

func TestCheckAcceptsExtendedFrame(t *testing.T) {
	limits, err := ParseLimits("BSM=2s")
	if err != nil {
		t.Fatal(err)
	}
	data := slices.Clone(sample(t, "BSM"))
	data[0] |= 0x80                                                                      // MessageFrame extension bit
	data = append(data, 0x01, 0x01, 0x00)                                                // one unknown addition of one byte
	data = protowire.AppendBytes(protowire.AppendTag(nil, 1, protowire.BytesType), data) // routed envelope
	sent := time.Date(2026, 12, 31, 23, 59, 59, 299000000, time.UTC)
	if err := limits.Check("BSM/unsigned/J2735/DDOT/1", data, sent); err != nil {
		t.Errorf("current frame: %v", err)
	}
	if err := limits.Check("BSM/unsigned/J2735/DDOT/1", data, sent.Add(3*time.Second)); !errors.Is(err, ErrStale) {
		t.Errorf("old frame: got %v, want %v", err, ErrStale)
	}
}

func TestAgeAtPublish(t *testing.T) {
	limits, err := ParseLimits(" bsm=2s, TIM=1h, SPAT=5s ")
	if err != nil {
		t.Fatal(err)
	}
	data := sample(t, "BSM")
	sent := time.Date(2026, 12, 31, 23, 59, 59, 299000000, time.UTC)
	for _, topic := range []string{"v1/g32/d/q/c/20", "BSM/unsigned/J2735/DDOT/1", "region/v1/d/n/h/1/d/p/x/y/Software/Application/v/j2735/BSM"} {
		for _, tc := range []struct {
			age  time.Duration
			want error
		}{
			{-100 * time.Millisecond, nil}, {2 * time.Second, nil}, {2*time.Second + time.Millisecond, ErrStale},
		} {
			if got := limits.Check(topic, data, sent.Add(tc.age)); !errors.Is(got, tc.want) {
				t.Errorf("%s age %s: got %v, want %v", topic, tc.age, got, tc.want)
			}
		}
	}
}
func TestInvalidPublishes(t *testing.T) {
	limits, err := ParseLimits(" bsm=2s, TIM=1h, SPAT=5s ")
	if err != nil {
		t.Fatal(err)
	}
	data := sample(t, "BSM")
	sent := time.Date(2026, 12, 31, 23, 59, 59, 299000000, time.UTC)
	if err := limits.Check("v1/g32/d/q/c/19", data, sent); !errors.Is(err, ErrTypeMismatch) || !errors.Is(err, ErrMalformed) || !strings.Contains(err.Error(), "expects SPAT, frame is BSM (id=20)") {
		t.Errorf("topic and frame type mismatch: got %v", err)
	}
	if limits.Check("v1/g32/d/q/c/32", nil, sent) != nil {
		t.Error("unconfigured type checked")
	}
	if err := limits.Check("v1/g32/d/q/c/20", data[:len(data)-1], sent); !errors.Is(err, ErrInvalidFrame) || !errors.Is(err, ErrMalformed) {
		t.Errorf("truncated frame: got %v", err)
	}
	if err := limits.Check("v1/g32/d/q/c/20", append(data, 0), sent); !errors.Is(err, ErrInvalidFrame) || !errors.Is(err, ErrMalformed) {
		t.Errorf("trailing data: got %v", err)
	}
	if err := limits.Check("v1/g32/d/q/c/20", []byte{0, 20, 1, 0}, sent); !errors.Is(err, ErrInvalidTimestamp) || !errors.Is(err, ErrMalformed) {
		t.Errorf("truncated clock: got %v", err)
	}
	if err := limits.Check("v1/g32/d/q/c/20", []byte("001g"), sent); !errors.Is(err, ErrInvalidEnvelope) || !errors.Is(err, ErrMalformed) {
		t.Errorf("bad hex envelope: got %v", err)
	}
	if err := limits.Check("x/j2735/TIM/42", sample(t, "TIM"), sent); !errors.Is(err, ErrStale) {
		t.Errorf("old retained TIM: got %v", err)
	}
}

func TestInvalidLimits(t *testing.T) {
	if got, err := ParseLimits("   "); err != nil || got != nil {
		t.Errorf("blank limits: got %v, %v; want nil, nil", got, err)
	}
	for _, s := range []string{"RSM=1s", "unknown=2s", "BSM=0", "TIM=-1m", "BSM=1s,bsm=2s", "PSM=5", "BSM=1s,", "BSM", "BSM=59s", "PSM=1m", "CCM=1h"} {
		if _, err := ParseLimits(s); err == nil {
			t.Errorf("accepted %q", s)
		}
	}
	if _, err := ParseLimits("BSM=58s,SRM=1m"); err != nil {
		t.Error(err)
	}
}

func TestTopicCode(t *testing.T) {
	for topic, want := range map[string]string{
		"v1/g32/d/q/c/20":             "BSM",
		"v1/g32/20":                   "",
		"v1/g32//20":                  "",
		"v1/g32/d/q/c/abc":            "",
		"v1/g32/d/q/c/999":            "",
		"bsm/unsigned/J2735/DDOT/1":   "BSM",
		"region/v1/x/j2735/tim/pkt-1": "TIM",
		"unrelated/topic/20":          "",
	} {
		if got := topicCode(topic); got != want {
			t.Errorf("topicCode(%q) = %q, want %q", topic, got, want)
		}
	}
}

func FuzzCheck(f *testing.F) {
	for _, seed := range [][]byte{{0, 20, 1, 0}, {0x0a, 1, 0}, {3, 0x81, 0, 0x40, 3, 0x80, 4}, []byte("0014020000")} {
		f.Add(seed)
	}
	limits := Limits{"BSM": time.Second}
	f.Fuzz(func(t *testing.T, data []byte) {
		_ = limits.Check("v1/g32/x/20", data, time.Unix(0, 0))
	})
}

// A sender clock slightly ahead of the broker must not make a message look a year old.
func TestMinuteOfYearClockSkew(t *testing.T) {
	limits := Limits{"MAP": time.Hour}
	minute := time.Date(2026, 1, 1, 0, 350353, 0, 0, time.UTC) // the minute in the MAP sample
	for _, tc := range []struct {
		ahead time.Duration
		want  error
	}{
		{2 * time.Second, nil}, {5 * time.Minute, nil}, {5*time.Minute + time.Second, ErrStale},
	} {
		if err := limits.Check("v1/g32/d/q/c/18", sample(t, "MAP"), minute.Add(-tc.ahead)); !errors.Is(err, tc.want) {
			t.Errorf("sender %s ahead: got %v, want %v", tc.ahead, err, tc.want)
		}
	}
}
