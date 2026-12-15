package wire

import (
	"testing"
	"time"

	rt "asn1jvm.local/asn1go-runtime"
)

func TestCooperativeClock(t *testing.T) {
	c := new(rt.Context)
	b := rt.NewWriter(c)
	b.Write(0, 2)
	goUPERWrite2(c, b, VehicleClock{Vehicle: []byte{1, 2, 3, 4}, Millis: 32000})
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
			info := TollClock{Total: rt.Int(1), Part: rt.Int(1), Clock: clock}
			info.Charger.Point = 1
			info.Charger.Identifier = []byte{42}
			info.Tariff.Plan.Flat = &Rates{ByClass: &Rates_SequenceOfByClass{{Price: Price{0, 0, 0, 1}}}}
			goUPERWrite5(c, b, info)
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
			goUPERWrite3(c, b, clock)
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
