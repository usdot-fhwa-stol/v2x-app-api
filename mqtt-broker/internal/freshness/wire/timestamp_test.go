package wire

import (
	"encoding/hex"
	"errors"
	"testing"
	"time"

	rt "asn1jvm.local/asn1go-runtime"
)

func writeVehicleClock(b *rt.Buffer, millis int64) {
	b.Write(0, 7+32) // count + 4-byte vehicle ID
	b.Write(millis, 16)
}

func writeCalendarClock(b *rt.Buffer, d CalendarClock) {
	var flags int64
	if d.Year != nil {
		flags |= 1 << 6
	}
	if d.Month != nil {
		flags |= 1 << 5
	}
	if d.Day != nil {
		flags |= 1 << 4
	}
	if d.Hour != nil {
		flags |= 1 << 3
	}
	if d.Minute != nil {
		flags |= 1 << 2
	}
	if d.Millis != nil {
		flags |= 1 << 1
	}
	if d.Offset != nil {
		flags |= 1
	}
	b.Write(flags, 7)
	if d.Year != nil {
		b.Write(int64(*d.Year), 12)
	}
	if d.Month != nil {
		b.Write(int64(*d.Month), 4)
	}
	if d.Day != nil {
		b.Write(int64(*d.Day), 5)
	}
	if d.Hour != nil {
		b.Write(int64(*d.Hour), 5)
	}
	if d.Minute != nil {
		b.Write(int64(*d.Minute), 6)
	}
	if d.Millis != nil {
		b.Write(int64(*d.Millis), 16)
	}
	if d.Offset != nil {
		b.Write(int64(*d.Offset)+840, 11)
	}
}

func writeIntersectionClock(b *rt.Buffer, minute, millis int64) {
	var flags int64
	if minute >= 0 {
		flags |= 1 << 4
	}
	if millis >= 0 {
		flags |= 1 << 3
	}
	b.Write(flags, 6) // presence bitmap (name, minute, millis, lanes, assistance, regional)
	b.Write(0, 1+16)  // junction: no region + number 0
	b.Write(0, 7+16)  // revision + 16-bit status
	if minute >= 0 {
		b.Write(minute, 20)
	}
	if millis >= 0 {
		b.Write(millis, 16)
	}
}

func writeTollClock(b *rt.Buffer, d CalendarClock) {
	b.Write(0, 1+1+2) // Tariff ext=0, plan CHOICE ext=0, flat(0)
	writeRates(b)
	writeTollInfo(b, d)
}

func writeRates(b *rt.Buffer) {
	b.Write(0, 1+2+1+4) // Rates ext=0, byClass(0), SIZE(1..13,...) ext=0, count=1
	b.Write(0, 1+1+1+4) // entry ext=0, extras=0, class ext=0, class=0
	b.Write(1, 32)      // Price (4 octets)
}

func writeTollInfo(b *rt.Buffer, d CalendarClock) {
	b.Write(0, 10)      // flagsAndCounter
	b.Write(0, 1+4+1+4) // total=1, part=1
	b.Write(0, 1+1)     // charger ext=0, name=0
	b.Write(0x012a, 16) // identifier: len 1, byte 42
	b.Write(0, 11)      // point=1
	writeCalendarClock(b, d)
}

func TestCooperativeClock(t *testing.T) {
	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(0, 2)
	writeVehicleClock(b, 32000)
	now := time.Date(2026, 1, 1, 0, 0, 35, 0, time.UTC)
	got, err := Timestamp(&Frame{Id: 40, Body: b.Bytes()}, now)
	if err != nil || !got.Equal(now.Add(-3*time.Second)) {
		t.Fatalf("CCM: %v, %v", got, err)
	}
}

func at(year int, month time.Month, day, hour, minute, second int) time.Time {
	return time.Date(year, month, day, hour, minute, second, 0, time.UTC)
}

func TestClockResolution(t *testing.T) {
	now := time.Date(2025, 1, 1, 0, 0, 1, 0, time.UTC)
	for _, tc := range []struct {
		minute, millis int64
		want           time.Time
	}{
		{527039, 59500, now.Add(-1500 * time.Millisecond)}, // last minute of leap year
		{527039, -1, now.Add(-time.Second - time.Nanosecond)},
		{0, 0, now.Add(-time.Second)},
		{-1, 59000, now.Add(-2 * time.Second)},
		{-1, 1500, now.Add(500 * time.Millisecond)},
		{-1, 65535, time.Time{}},
		{527040, -1, time.Time{}},
	} {
		if got := resolve(now, tc.minute, tc.millis); !got.Equal(tc.want) {
			t.Errorf("minute %d millis %d: got %v, want %v", tc.minute, tc.millis, got, tc.want)
		}
	}

	// Positive clock skew (<= 1s) across minute and year boundaries.
	endOfMinute := time.Date(2026, 6, 15, 12, 0, 59, 500000000, time.UTC)
	if got := resolve(endOfMinute, -1, 100); !got.Equal(time.Date(2026, 6, 15, 12, 1, 0, 100000000, time.UTC)) {
		t.Errorf("minute rollover skew: got %v", got)
	}
	if got := resolve(endOfMinute, -1, 2000); !got.Equal(time.Date(2026, 6, 15, 12, 0, 2, 0, time.UTC)) {
		t.Errorf("minute rollover stale: got %v", got)
	}

	endOfYear := time.Date(2025, 12, 31, 23, 59, 59, 500000000, time.UTC)
	if got := resolve(endOfYear, 0, 100); !got.Equal(time.Date(2026, 1, 1, 0, 0, 0, 100000000, time.UTC)) {
		t.Errorf("year rollover skew (with millis): got %v", got)
	}
	if got := resolve(endOfYear, 0, -1); !got.Equal(time.Date(2026, 1, 1, 0, 0, 59, 999999999, time.UTC)) {
		t.Errorf("year rollover skew (minute only): got %v", got)
	}

	// A minute up to five minutes ahead is clock skew, not a year-old minute.
	for _, tc := range []struct{ now, want time.Time }{
		{at(2026, 6, 15, 12, 34, 58), at(2026, 6, 15, 12, 35, 0)},
		{at(2026, 6, 15, 12, 30, 0), at(2026, 6, 15, 12, 35, 0)},
		{at(2026, 6, 15, 12, 29, 59), at(2025, 6, 15, 12, 35, 0)},
		{at(2025, 12, 31, 23, 55, 0), at(2026, 1, 1, 0, 0, 0)},
		{at(2025, 12, 31, 23, 54, 59), at(2025, 1, 1, 0, 0, 0)},
		{at(2025, 12, 31, 23, 57, 0), at(2025, 12, 31, 23, 59, 0)},
		{at(2026, 1, 1, 0, 1, 0), at(2025, 12, 31, 23, 59, 0)},
		{at(2024, 12, 31, 23, 57, 0), at(2024, 12, 31, 23, 59, 0)}, // last minute of leap year
		{at(2024, 12, 31, 23, 57, 0), at(2025, 1, 1, 0, 1, 0)},
		{at(2025, 1, 1, 0, 1, 0), at(2024, 12, 31, 23, 59, 0)},
		{at(2024, 2, 28, 23, 58, 0), at(2024, 2, 29, 0, 1, 0)},
	} {
		minute := int64(tc.want.Sub(at(tc.want.Year(), 1, 1, 0, 0, 0)) / time.Minute)
		if got := resolve(tc.now, minute, 0); !got.Equal(tc.want) {
			t.Errorf("now %v minute %d: got %v, want %v", tc.now, minute, got, tc.want)
		}
	}
	// Non-UTC input must resolve against UTC year, not local year.
	mst := time.FixedZone("MST", -7*3600)
	localNewYear := time.Date(2026, 1, 1, 0, 0, 1, 0, time.UTC).In(mst) // 2025-12-31 17:00:01 MST
	if got := resolve(localNewYear, 0, 0); !got.Equal(time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)) {
		t.Errorf("non-UTC now: got %v", got)
	}
	// Leap-year-only minute in a pair of non-leap years (2026 / 2025) is unavailable.
	if got := resolve(time.Date(2026, 6, 1, 0, 0, 0, 0, time.UTC), 525600, -1); !got.IsZero() {
		t.Errorf("invalid leap minute in non-leap years: got %v", got)
	}
}

func TestCalendarPrefixes(t *testing.T) {
	clock := CalendarClock{
		Year: rt.Ptr(CalendarClockIntegerYear(2024)), Month: rt.Ptr(CalendarClockIntegerMonth(2)),
		Day: rt.Ptr(CalendarClockIntegerDay(29)), Hour: rt.Ptr(CalendarClockIntegerHour(1)),
		Minute: rt.Ptr(CalendarClockIntegerMinute(5)), Millis: rt.Ptr(CalendarClockIntegerMillis(1234)),
		Offset: rt.Ptr(CalendarClockIntegerOffset(60)),
	}
	want := time.Date(2024, 2, 29, 0, 5, 1, 234000000, time.UTC)
	for _, id := range []FrameIntegerId{36, 37, 41, 42, 48, 49, 50} {
		c := new(rt.Context)
		b := rt.NewWriter(c)
		switch id {
		case 36:
			b.Write(0, 18)
		case 37:
			b.Write(1, 2)
			writeTollClock(b, clock)
		case 41:
			b.Write(0, 43)
		case 42:
			b.Write(0, 9)
		case 48:
			b.Write(1, 15) // single charger, optional timestamp present
			b.Write(0x012a, 16)
		case 49:
			b.Write(2, 5) // itemized payment report
		case 50:
			b.Write(0, 4)
			b.Write(0x0101, 16)
			b.Write(0, 50)
		}
		if id != 37 {
			writeCalendarClock(b, clock)
		}
		if err := c.Err(); err != nil {
			t.Fatal(err)
		}
		got, err := Timestamp(&Frame{Id: id, Body: b.Bytes()}, want)
		if err != nil || !got.Equal(want) {
			t.Errorf("id %d: got %v, %v; want %v", id, got, err, want)
		}
	}
	*clock.Year = 2025
	c := new(rt.Context)
	dateTime(c, clock)
	if c.Err() == nil {
		t.Fatal("accepted February 29 in a non-leap year")
	}

	// Unavailable date/time fields produce zero time without error;
	// unavailable millis falls back to end of minute.
	unavailHour := clock
	unavailHour.Year = rt.Ptr(CalendarClockIntegerYear(2024))
	unavailHour.Hour = rt.Ptr(CalendarClockIntegerHour(31))
	c = new(rt.Context)
	if got := dateTime(c, unavailHour); !got.IsZero() || c.Err() != nil {
		t.Errorf("unavailable hour: got %v, %v", got, c.Err())
	}
	noMillis := CalendarClock{
		Year: rt.Ptr(CalendarClockIntegerYear(2024)), Month: rt.Ptr(CalendarClockIntegerMonth(2)),
		Day: rt.Ptr(CalendarClockIntegerDay(29)), Hour: rt.Ptr(CalendarClockIntegerHour(1)),
		Minute: rt.Ptr(CalendarClockIntegerMinute(5)), Millis: rt.Ptr(CalendarClockIntegerMillis(65535)),
		Offset: rt.Ptr(CalendarClockIntegerOffset(-60)),
	}
	c = new(rt.Context)
	wantEnd := time.Date(2024, 2, 29, 2, 5, 59, 999999999, time.UTC)
	if got := dateTime(c, noMillis); !got.Equal(wantEnd) || c.Err() != nil {
		t.Errorf("unavailable millis with negative offset: got %v, %v; want %v", got, c.Err(), wantEnd)
	}
}

func TestSPATAndICARefinement(t *testing.T) {
	start := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	now := start.Add(10 * time.Minute)

	// Outer minute + intersection millis refines precision, with DescriptiveName present.
	body := encodeSPAT(t, 5, 3, -1, 12345)
	got, err := Timestamp(&Frame{Id: 19, Body: body}, now)
	if err != nil || !got.Equal(start.Add(5*time.Minute+12345*time.Millisecond)) {
		t.Errorf("SPAT refined: got %v, %v", got, err)
	}

	// Mismatched intersection minute must not mix intersection millis with outer minute.
	body = encodeSPAT(t, 5, 0, 6, 100)
	got, err = Timestamp(&Frame{Id: 19, Body: body}, now)
	if err != nil || !got.Equal(start.Add(6*time.Minute-time.Nanosecond)) {
		t.Errorf("SPAT mismatched minute: got %v, %v", got, err)
	}

	// Invalid DescriptiveName length code point (63 -> 64 > 63) must fail.
	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(0, 1)  // ext
	b.Write(2, 3)  // name present
	b.Write(63, 6) // invalid SIZE(1..63) code point
	b.Write(0, 64)
	if _, err := Timestamp(&Frame{Id: 19, Body: b.Bytes()}, now); err == nil {
		t.Error("SPAT accepted invalid DescriptiveName length 64")
	}

	// ICA with both timeStamp and partOne (BSMcoreData) present.
	c = new(rt.Context)
	b = rt.NewWriter(c)
	b.Write(0, 1)       // ext
	b.Write(0b11000, 5) // timeStamp + partOne
	b.Write(0, 7+32)    // msgCnt + id
	b.Write(5, 20)      // minute 5
	writeVehicleClock(b, 23456)
	got, err = Timestamp(&Frame{Id: 23, Body: b.Bytes()}, now)
	if err != nil || !got.Equal(start.Add(5*time.Minute+23456*time.Millisecond)) {
		t.Errorf("ICA minute+millis: got %v, %v", got, err)
	}
}

func TestAbsoluteEdgeCases(t *testing.T) {
	now := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)

	// TAM without optional tollAdvInfo -> zero time, no error.
	got, err := Timestamp(&Frame{Id: 37, Body: []byte{0x00}}, now)
	if err != nil || !got.IsZero() {
		t.Errorf("TAM without tollAdvInfo: got %v, %v", got, err)
	}

	// RUCCM with 2 chargers -> zero time, no error.
	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(0, 2) // ext + size ext=0
	b.Write(1, 10)
	got, err = Timestamp(&Frame{Id: 48, Body: b.Bytes()}, now)
	if err != nil || !got.IsZero() {
		t.Errorf("RUCCM multi-charger: got %v, %v", got, err)
	}

	// RUCCM with invalid charger count code point (>= 999) -> error.
	c = new(rt.Context)
	b = rt.NewWriter(c)
	b.Write(0, 2)
	b.Write(999, 10)
	if _, err := Timestamp(&Frame{Id: 48, Body: b.Bytes()}, now); err == nil {
		t.Error("RUCCM accepted invalid charger count code point 999")
	}

	// RUCRM with unknown extension choice -> zero time, no error.
	c = new(rt.Context)
	b = rt.NewWriter(c)
	b.Write(0, 2) // ext + optional
	b.Write(1, 1) // UsageReport ext=1
	got, err = Timestamp(&Frame{Id: 49, Body: b.Bytes()}, now)
	if err != nil || !got.IsZero() {
		t.Errorf("RUCRM extension choice: got %v, %v", got, err)
	}

	// Out-of-range MinuteOfTheYear (> 527040) -> error.
	c = new(rt.Context)
	b = rt.NewWriter(c)
	b.Write(1, 2) // ext=0, timeStamp=1
	b.Write(0, 7) // remaining MAP optional bits
	b.Write(527041, 20)
	if _, err := Timestamp(&Frame{Id: 18, Body: b.Bytes()}, now); err == nil {
		t.Error("accepted MinuteOfTheYear > 527040")
	}
}

func TestOptionalMinutePrefixes(t *testing.T) {
	start := time.Date(2026, 1, 1, 0, 0, 0, 0, time.UTC)
	// Number of bits before the optional minute, including the presence bitmap.
	for id, width := range map[FrameIntegerId]int64{18: 9, 21: 5, 22: 11, 23: 45, 24: 6, 25: 4, 26: 5, 27: 16, 28: 15, 31: 12} {
		c := new(rt.Context)
		b := rt.NewWriter(c)
		b.Write(1, 2)
		b.Write(0, width-2)
		b.Write(42, 20)
		got, err := Timestamp(&Frame{Id: id, Body: b.Bytes()}, start.Add(time.Hour))
		if err != nil || !got.Equal(start.Add(43*time.Minute-time.Nanosecond)) {
			t.Errorf("id %d: %v %v", id, got, err)
		}
		got, err = Timestamp(&Frame{Id: id, Body: make([]byte, 8)}, start)
		if err != nil || !got.IsZero() {
			t.Errorf("id %d absent clock: %v %v", id, got, err)
		}
	}
}

func encodeSPAT(t *testing.T, outerMin, nameLen, interMin, interMillis int64) []byte {
	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(0, 1) // SPAT ext
	flags := int64(0)
	if outerMin >= 0 {
		flags |= 4
	}
	if nameLen > 0 {
		flags |= 2
	}
	b.Write(flags, 3)
	if outerMin >= 0 {
		b.Write(outerMin, 20)
	}
	if nameLen > 0 {
		b.Write(nameLen-1, 6)
		for range nameLen {
			b.Write('A', 7)
		}
	}
	b.Write(0, 5) // 1 intersection
	b.Write(0, 1) // IntersectionState ext
	writeIntersectionClock(b, interMin, interMillis)
	if err := c.Err(); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

// The frames were written as XER and encoded to UPER by asn1c, through
// MessageFrameCodec.xerToUper of j2735-2024-ffm-lib 3.0.0. The other supported
// types have samples in scripts/j2735.
var asn1cSamples = []struct {
	name string
	want time.Time
	uper string
}{
	{"CSR", at(2026, 6, 18, 21, 30, 0).Add(time.Minute - time.Nanosecond), "00150b71db056f120acf9d080300"},
	{"EVA", at(2026, 6, 18, 21, 31, 0).Add(time.Minute - time.Nanosecond), "00161270076c160a1c6d54c04c0000204020180440"},
	{"ICA", at(2026, 6, 18, 21, 32, 0).Add(23456 * time.Millisecond), "00173262deec1dfb91db06635c97308a5ba099a874d07abdf76e219056565564851c6d7a0a0c5f6dddff6015299646c12348180000"},
	{"NMEA", at(2026, 6, 18, 21, 33, 0).Add(time.Minute - time.Nanosecond), "00180d78ed835358880801e5e4a4b880"},
	{"PDM", at(2026, 6, 18, 21, 34, 0).Add(time.Minute - time.Nanosecond), "00190d43b60e2bf9cbe8f0ea2859e4c8"},
	{"PVD", at(2026, 6, 18, 21, 35, 0).Add(time.Minute - time.Nanosecond), "001a1b61db07a73a001eaf7ddbccd43a684001000007abdf76f3350e9a00"},
	{"RSA", at(2026, 6, 18, 21, 36, 0).Add(time.Minute - time.Nanosecond), "001b0b61263b610020100c02db4a"},
	{"PDRM", at(2026, 6, 19, 1, 37, 0).Add(20997 * time.Millisecond), "00241d0684bfbf534ab2a902a5853350e9a0f57beedc4321555c631c0ab42a20"},
	{"TAM by vehicle type", at(2026, 6, 19, 1, 38, 0).Add(1000 * time.Millisecond), "00257b4005080af01a423003201a4002581a40800400c80d2000640d20181c201a401881808510c1002bc7fbf534ab301f4258044cd43a683d5efbb7293880b7000001400000000105428087a2800000280000000020a85010f450b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b4b40e1080"},
	{"TAM by lane", at(2026, 6, 19, 1, 38, 0).Add(2000 * time.Millisecond), "0025809244081c800015e03480c12c00d2010028405780d211801900d20012c0d20400200640690003206900c0e100d200c40d04288608015e24c5c3cfa20e1b30fac3fdfa9a55981f412c02266a1d341eaf7ddb949c405b800000a00000000082a14043d14000001400000000105428087a285a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a5a070840"},
	{"TAM closed network", at(2026, 6, 19, 1, 38, 0).Add(3000 * time.Millisecond), "0025808c480860b032c0800015e03480c12c00d2140800a1015e03484600640348004b03481000801901a4000c81a4030384034803103010a218200578ff7ea695660bb84b00899a874d07abdf76e5271016e00000280000000020a85010f4500000050000000004150a021e8a169696969696969696969696969696969696969696969696969696969696969681c210"},
	{"TAM by time", at(2026, 6, 19, 1, 38, 0).Add(4000 * time.Millisecond), "0025714d3810400465020bb80690804e20138800640034803103010a218200578ff7ea695660fa04b00899a874d07abdf76e5271016e00000280000000020a85010f4500000050000000004150a021e8a169696969696969696969696969696969696969696969696969696969696969681c2100"},
	{"CCM", at(2026, 6, 18, 21, 40, 0).Add(23456 * time.Millisecond), "00282531ae4b98452dd04cd43a683d5efbb710c82b2b2ab2428e36bd05062fb6eeffb00a94cb2360"},
	{"MSCM", at(2026, 6, 19, 1, 39, 0).Add(37437 * time.Millisecond), "002a18487f7ea69867923d690266a1d341eaf7ddba28dfd3235a00"},
	{"RUCCM", at(2026, 6, 19, 1, 40, 0).Add(24430 * time.Millisecond), "00303100060a5103e6c8024d2df87220ebcf0e7cbfdfa9a55a17db92c01d00ff7ea1080000004b1fdfac4200000012c025802b41"},
	{"RUCRM itemized", at(2026, 6, 19, 1, 41, 0).Add(24528 * time.Millisecond), "00312b17f7ea695695fd04b0fefd4a10000000963fbf53040000002580428be3c0100000a510318000202fa06900"},
	{"RUCRM fee", at(2026, 6, 19, 1, 42, 0).Add(25528 * time.Millisecond), "00312d01fdfa9a55a98ee12c02145f1e00995a09aa45a7518b266100be81a43fbf5284000000258fefd4c10000000960"},
	{"TLSM", at(2026, 6, 19, 1, 43, 0).Add(55706 * time.Millisecond), "003220601013d5efbb799a874d09575412021a77f7ea6956bd99a4b00014691f5e32c0"},
}

func TestIndependentSamples(t *testing.T) {
	for _, tc := range asn1cSamples {
		data, err := hex.DecodeString(tc.uper)
		if err != nil {
			t.Fatal(err)
		}
		frame, err := DecodeFrame(data)
		if err != nil {
			t.Errorf("%s: %v", tc.name, err)
			continue
		}
		// CCM carries only milliseconds, so receive it within its minute.
		got, err := Timestamp(frame, at(2026, 6, tc.want.Day(), tc.want.Hour(), tc.want.Minute(), 59))
		if err != nil || !got.Equal(tc.want) {
			t.Errorf("%s: got %v, %v; want %v", tc.name, got, err, tc.want)
		}
	}
}

func testClock() (CalendarClock, time.Time) {
	return CalendarClock{
		Year: rt.Ptr(CalendarClockIntegerYear(2026)), Month: rt.Ptr(CalendarClockIntegerMonth(6)),
		Day: rt.Ptr(CalendarClockIntegerDay(15)), Hour: rt.Ptr(CalendarClockIntegerHour(12)),
		Minute: rt.Ptr(CalendarClockIntegerMinute(34)), Millis: rt.Ptr(CalendarClockIntegerMillis(56000)),
	}, at(2026, 6, 15, 12, 34, 56)
}

// encodeTAM writes a TAM whose tariff comes from the caller.
func encodeTAM(t *testing.T, clock CalendarClock, tariff func(*rt.Buffer)) []byte {
	t.Helper()
	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(1, 2) // ext=0, tollAdvInfo present
	tariff(b)
	writeTollInfo(b, clock)
	if err := c.Err(); err != nil {
		t.Fatal(err)
	}
	return b.Bytes()
}

func TestUnknownExtensions(t *testing.T) {
	clock, want := testClock()
	additions := func(b *rt.Buffer, sizes ...int) {
		present := make([]bool, len(sizes))
		for i, size := range sizes {
			present[i] = size > 0
		}
		rt.WriteAdditions(b, present...)
		for _, size := range sizes {
			if size > 0 {
				rt.WriteOctets(b, make([]byte, size), rt.Bounds{})
			}
		}
	}
	unknown := func(b *rt.Buffer) { // CHOICE alternative
		b.Write(1, 1)
		rt.WriteSmallNumber(b, 0)
		rt.WriteOctets(b, make([]byte, 3), rt.Bounds{})
	}
	for name, tariff := range map[string]func(*rt.Buffer){
		"tariff": func(b *rt.Buffer) {
			b.Write(1<<3, 1+1+2)
			writeRates(b)
			additions(b, 2)
		},
		"absent and present additions": func(b *rt.Buffer) {
			b.Write(1<<3, 1+1+2)
			writeRates(b)
			additions(b, 0, 1, 0, 200)
		},
		"more than 64 additions": func(b *rt.Buffer) {
			b.Write(1<<3, 1+1+2)
			writeRates(b)
			sizes := make([]int, 70)
			sizes[69] = 5
			additions(b, sizes...)
		},
		"fragmented addition": func(b *rt.Buffer) {
			b.Write(1<<3, 1+1+2)
			writeRates(b)
			additions(b, 40000)
		},
		"plan alternative": func(b *rt.Buffer) {
			b.Write(0, 1)
			unknown(b)
		},
		"rates alternative": func(b *rt.Buffer) {
			b.Write(0, 1+1+2)
			unknown(b)
		},
		"weight alternative": func(b *rt.Buffer) {
			b.Write(0, 1+1+2)
			b.Write(2, 1+2)
			b.Write(0, 1+4)
			unknown(b)
		},
		"weight unit": func(b *rt.Buffer) {
			b.Write(0, 1+1+2)
			b.Write(2, 1+2)
			b.Write(0, 1+4)
			b.Write(0, 1+1+1+24) // total(0), ext=0, limit
			b.Write(1, 1)        // unit ext=1
			rt.WriteSmallNumber(b, 1)
			b.Write(1, 32)
		},
		"vehicle class with entry addition": func(b *rt.Buffer) {
			b.Write(0, 1+1+2)
			b.Write(0, 1+2+1+4)
			b.Write(1<<1, 1+1) // entry ext=1, extras=0
			b.Write(1, 1)      // class ext=1
			rt.WriteSmallNumber(b, 70)
			b.Write(1, 32)
			additions(b, 4)
		},
	} {
		body := encodeTAM(t, clock, tariff)
		got, err := Timestamp(&Frame{Id: 37, Body: body}, want)
		if err != nil || !got.Equal(want) {
			t.Errorf("%s: got %v, %v; want %v", name, got, err, want)
		}
		// A length that runs past the end must fail instead of moving the clock.
		for n := 0; n < len(body) && len(body) < 1000; n++ {
			if got, err := Timestamp(&Frame{Id: 37, Body: body[:n]}, want); err == nil {
				t.Errorf("%s: accepted %d of %d bytes: %v", name, n, len(body), got)
			}
		}
	}

	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(1, 1) // MessageFrame ext=1
	b.Write(37, 15)
	rt.WriteOctets(b, encodeTAM(t, clock, func(b *rt.Buffer) { b.Write(0, 1+1+2); writeRates(b) }), rt.Bounds{})
	additions(b, 3)
	frame, err := DecodeFrame(b.Bytes())
	if err != nil {
		t.Fatalf("extended MessageFrame: %v", err)
	}
	if got, err := Timestamp(frame, want); err != nil || !got.Equal(want) {
		t.Errorf("extended MessageFrame: got %v, %v; want %v", got, err, want)
	}
	if _, err := DecodeFrame(b.Bytes()[:len(b.Bytes())-1]); err == nil {
		t.Error("accepted a truncated MessageFrame addition")
	}
}

func TestTariffSizeLimit(t *testing.T) {
	clock, want := testClock()
	// Every list and optional field at its root maximum still decodes.
	largest := encodeTAM(t, clock, func(b *rt.Buffer) {
		b.Write(2, 1+1+2) // network(2)
		b.Write(63, 1+6)  // 64 entries
		for range 64 {
			b.Write(0, 1+1+1)     // entry(0), ext=0
			b.Write(3, 1+2)       // letter and point present
			b.Write(0, 1+10+5+11) // destination
			b.Write(12, 1+2+1+4)  // byClass(0), 13 classes
			for class := range int64(13) {
				b.Write(1, 1+1) // extras present
				b.Write(class, 1+4)
				b.Write(1, 32)
				b.Write(127, 1+7)
				for range 5 {
					b.Write(1, 32)
				}
				b.Write(1<<16-1, 1+16)
				for range 16 {
					b.Write(1, 32)
				}
				b.Write(0, 8)
			}
		}
	})
	got, err := Timestamp(&Frame{Id: 37, Body: largest}, want)
	if err != nil || !got.Equal(want) {
		t.Errorf("largest root tariff: got %v, %v; want %v", got, err, want)
	}

	// 250,000 lanes with empty extended rate lists fit in a 1 MiB packet.
	flood := encodeTAM(t, clock, func(b *rt.Buffer) {
		const lanes = 250000
		b.Write(1, 1+1+2) // lanes(1)
		rt.WriteListLength(b, lanes, rt.Bounds{Min: "1", Max: "64", Extensible: true})
		for i := range int64(lanes) {
			b.Write(0, 1+8)        // ext=0, lane
			b.Write(5<<8, 1+2+1+8) // byWeight(2), extended size 0
			rt.WriteListFragment(b, i+1, lanes, rt.Bounds{Min: "1", Max: "64", Extensible: true})
		}
	})
	if _, err := Timestamp(&Frame{Id: 37, Body: flood}, want); !errors.Is(err, rt.ErrLimit) {
		t.Errorf("%d-byte tariff: got %v, want %v", len(flood), err, rt.ErrLimit)
	}
}

func FuzzTimestamp(f *testing.F) {
	for _, sample := range asn1cSamples {
		data, err := hex.DecodeString(sample.uper)
		if err != nil {
			f.Fatal(err)
		}
		f.Add(data)
	}
	f.Fuzz(func(t *testing.T, data []byte) {
		if frame, err := DecodeFrame(data); err == nil {
			_, _ = Timestamp(frame, at(2026, 6, 18, 21, 30, 0))
		}
	})
}
