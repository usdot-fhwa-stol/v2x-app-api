package wire

import (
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
	b.Write(0, 1+1+2)   // Tariff ext=0, plan CHOICE ext=0, flat(0)
	b.Write(0, 1+2+1+4) // Rates ext=0, byClass(0), SIZE(1..13,...) ext=0, count=1
	b.Write(0, 1+1+1+4) // entry ext=0, extras=0, class ext=0, class=0
	b.Write(1, 32)      // Price (4 octets)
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
		Year: rt.Ptr(CalendarClock_IntegerYear(2024)), Month: rt.Ptr(CalendarClock_IntegerMonth(2)),
		Day: rt.Ptr(CalendarClock_IntegerDay(29)), Hour: rt.Ptr(CalendarClock_IntegerHour(1)),
		Minute: rt.Ptr(CalendarClock_IntegerMinute(5)), Millis: rt.Ptr(CalendarClock_IntegerMillis(1234)),
		Offset: rt.Ptr(CalendarClock_IntegerOffset(60)),
	}
	want := time.Date(2024, 2, 29, 0, 5, 1, 234000000, time.UTC)
	for _, id := range []Frame_IntegerId{36, 37, 41, 42, 48, 49, 50} {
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
	unavailHour.Year = rt.Ptr(CalendarClock_IntegerYear(2024))
	unavailHour.Hour = rt.Ptr(CalendarClock_IntegerHour(31))
	c = new(rt.Context)
	if got := dateTime(c, unavailHour); !got.IsZero() || c.Err() != nil {
		t.Errorf("unavailable hour: got %v, %v", got, c.Err())
	}
	noMillis := CalendarClock{
		Year: rt.Ptr(CalendarClock_IntegerYear(2024)), Month: rt.Ptr(CalendarClock_IntegerMonth(2)),
		Day: rt.Ptr(CalendarClock_IntegerDay(29)), Hour: rt.Ptr(CalendarClock_IntegerHour(1)),
		Minute: rt.Ptr(CalendarClock_IntegerMinute(5)), Millis: rt.Ptr(CalendarClock_IntegerMillis(65535)),
		Offset: rt.Ptr(CalendarClock_IntegerOffset(-60)),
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

	encodeSPAT := func(outerMin, nameLen, interMin, interMillis int64) []byte {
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

	// Outer minute + intersection millis refines precision, with DescriptiveName present.
	body := encodeSPAT(5, 3, -1, 12345)
	got, err := Timestamp(&Frame{Id: 19, Body: body}, now)
	if err != nil || !got.Equal(start.Add(5*time.Minute+12345*time.Millisecond)) {
		t.Errorf("SPAT refined: got %v, %v", got, err)
	}

	// Mismatched intersection minute must not mix intersection millis with outer minute.
	body = encodeSPAT(5, 0, 6, 100)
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
	for id, width := range map[Frame_IntegerId]int64{18: 9, 21: 5, 22: 11, 23: 45, 24: 6, 25: 4, 26: 5, 27: 16, 28: 15, 31: 12} {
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
