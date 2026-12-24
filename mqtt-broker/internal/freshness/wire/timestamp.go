package wire

import (
	"time"

	rt "asn1jvm.local/asn1go-runtime"
)

// newContext skips extensions from later J2735 revisions and bounds the cost of
// a payload. A tariff at its root size bounds needs about 23,000 nodes.
func newContext() *rt.Context {
	return &rt.Context{MaxNodes: 1 << 15, SkipUnknownExtensions: true}
}

// DecodeFrame reads a MessageFrame. Unlike the generated DecodeFrameUPER, it
// accepts frames with unknown extensions.
func DecodeFrame(payload []byte) (*Frame, error) {
	c := newContext()
	b := rt.NewReader(c, payload)
	frame := ReadFrameUPER(c, b)
	b.Finish()
	if err := c.Err(); err != nil {
		return nil, err
	}
	return &frame, nil
}

// Timestamp returns the latest possible generation time at the clock's
// precision. A zero time means the frame has no usable generation timestamp.
func Timestamp(frame *Frame, now time.Time) (time.Time, error) {
	c := newContext()
	b := rt.NewReader(c, frame.Body)
	var stamp time.Time
	switch frame.Id {
	case 36, 37, 41, 42, 48, 49, 50:
		stamp = absolute(c, b, frame.Id)
	default:
		stamp = relative(c, b, frame.Id, now)
	}
	return stamp, c.Err()
}

// Number of optional root fields after each extension marker. For messages
// carrying MinuteOfTheYear its presence flag comes first.
var optionalBits = [...]int64{
	18: 8, 19: 3, 20: 2, 21: 4, 22: 10, 23: 5, 24: 5, 25: 3, 26: 4,
	27: 8, 28: 4, 29: 4, 30: 3, 31: 4, 32: 18, 40: 1,
}

func relative(c *rt.Context, b *rt.Buffer, id FrameIntegerId, now time.Time) time.Time {
	if id < 0 || int(id) >= len(optionalBits) || optionalBits[id] == 0 {
		return time.Time{}
	}
	b.ReadBit() // extension marker
	width := optionalBits[id]
	flags := b.ReadLong(width)
	switch id {
	case 20, 40: // BSM and CCM start with BSMcoreData.
		return resolve(now, -1, int64(ReadVehicleClockUPER(c, b).Millis))
	case 32: // PSM
		skipEnum(b, 3)
		return resolve(now, -1, b.ReadLong(16))
	case 23: // ICA count and temporary ID
		b.ReadLong(7 + 32)
	case 27, 31: // RSA and TIM count
		b.ReadLong(7)
	case 28: // RTCM count and revision
		b.ReadLong(7)
		skipEnum(b, 2)
	}
	minute, millis := int64(-1), int64(-1)
	if flags&(1<<(width-1)) != 0 {
		minute = b.ReadLong(20)
		if minute > 527040 {
			c.Fail(rt.ErrConstraint, "minute of year")
		}
	}
	switch id {
	case 19: // SPaT: only a single intersection can refine the frame clock.
		minute, millis = intersectionTime(c, b, flags, minute)
	case 23:
		if flags&8 != 0 {
			millis = int64(ReadVehicleClockUPER(c, b).Millis)
		}
	case 29, 30: // SRM, SSM
		millis = b.ReadLong(16)
	}
	return resolve(now, minute, millis)
}

func skipEnum(b *rt.Buffer, width int64) {
	if b.ReadBit() {
		rt.ReadSmallNumber(b)
	} else {
		b.ReadLong(width)
	}
}

func skipDescriptiveName(b *rt.Buffer) {
	b.ReadBits(rt.Constrained(b, b.ReadLong(6), 1, 63) * 7)
}

// Positive clock skew allowed before a mark belongs to the preceding cycle.
// A millisecond mark repeats every minute, so its allowance must stay small.
const (
	minuteSkew = time.Second
	yearSkew   = 5 * time.Minute
)

func resolve(now time.Time, minute, millis int64) time.Time {
	now = now.UTC()
	hasMillis := millis >= 0 && millis < 60000
	if minute < 0 || minute == 527040 {
		if !hasMillis {
			return time.Time{}
		}
		limit := now.Add(minuteSkew)
		t := limit.Truncate(time.Minute).Add(time.Duration(millis) * time.Millisecond)
		if t.After(limit) {
			t = t.Add(-time.Minute)
		}
		return t
	}
	limit := now.Add(yearSkew)
	start := time.Date(limit.Year(), 1, 1, 0, 0, 0, 0, time.UTC)
	t := start.Add(time.Duration(minute) * time.Minute)
	if t.After(limit) {
		start = start.AddDate(-1, 0, 0)
		t = start.Add(time.Duration(minute) * time.Minute)
	}
	if t.Year() != start.Year() {
		return time.Time{}
	}
	return atMinute(t, millis)
}

func atMinute(t time.Time, millis int64) time.Time {
	if millis < 0 || millis >= 60000 {
		return t.Add(time.Minute - time.Nanosecond)
	}
	return t.Add(time.Duration(millis) * time.Millisecond)
}

func absolute(c *rt.Context, b *rt.Buffer, id FrameIntegerId) time.Time {
	switch id {
	case 36: // PDRM header, configId, ReportCharacteristics preamble
		b.ReadLong(1 + 3 + 8 + 1 + 5)
	case 37:
		b.ReadBit()
		if !b.ReadBit() {
			return time.Time{}
		}
		return dateTime(c, ReadTollClockUPER(c, b).Clock)
	case 41: // SDSM has no leading extension bit.
		b.ReadLong(1 + 7 + 32)
		skipEnum(b, 2)
	case 42: // MSCM
		b.ReadLong(1 + 8)
	case 48: // RUCCM: only a single charger gives an unambiguous clock.
		if !singleChargerClock(b) {
			return time.Time{}
		}
	case 49: // RUCRM: fee report user data or itemized payment report
		b.ReadLong(1 + 1)
		if b.ReadBit() { // unknown usage report choice
			return time.Time{}
		}
		if !b.ReadBit() {
			b.ReadLong(1 + 1)
		}
		b.ReadBit()
	case 50: // TLSM: variable identifier, optional position, two status fields
		skipLightStatus(b)
	}
	return dateTime(c, ReadCalendarClockUPER(c, b))
}

func dateTime(c *rt.Context, d CalendarClock) time.Time {
	if d.Year == nil || *d.Year == 0 || d.Month == nil || *d.Month == 0 || d.Day == nil || *d.Day == 0 ||
		d.Hour == nil || *d.Hour > 23 || d.Minute == nil || *d.Minute > 59 {
		return time.Time{}
	}
	t := time.Date(int(*d.Year), time.Month(*d.Month), int(*d.Day), int(*d.Hour), int(*d.Minute), 0, 0, time.UTC)
	if t.Day() != int(*d.Day) {
		c.Fail(rt.ErrConstraint, "invalid calendar day")
		return time.Time{}
	}
	if d.Offset != nil {
		t = t.Add(-time.Duration(*d.Offset) * time.Minute)
	}
	millis := int64(-1)
	if d.Millis != nil {
		millis = int64(*d.Millis)
	}
	return atMinute(t, millis)
}

func intersectionTime(c *rt.Context, b *rt.Buffer, flags, minute int64) (int64, int64) {
	millis := int64(-1)
	if flags&2 != 0 {
		skipDescriptiveName(b)
	}
	if b.ReadLong(5) == 0 {
		b.ReadBit() // IntersectionState extension marker
		i := ReadIntersectionClockUPER(c, b)
		if i.Minute != nil && minute >= 0 && minute < 527040 && int64(*i.Minute) != minute {
			return minute, -1
		}
		if i.Minute != nil {
			minute = int64(*i.Minute)
		}
		if i.Millis != nil {
			millis = int64(*i.Millis)
		}
	}
	return minute, millis
}

func singleChargerClock(b *rt.Buffer) bool {
	b.ReadBit()
	if b.ReadBit() || rt.Constrained(b, b.ReadLong(10), 1, 999) != 1 {
		return false
	}
	b.ReadBit()
	flags := b.ReadLong(2)
	if flags&1 == 0 {
		return false
	}
	rt.ReadSizedOctets(b, rt.Bounds{})
	if flags&2 != 0 {
		skipDescriptiveName(b)
	}
	return true
}

func skipLightStatus(b *rt.Buffer) {
	b.ReadBit()
	flags := b.ReadLong(2)
	b.ReadBit() // both TrafficLightID alternatives are length-prefixed
	rt.ReadSizedOctets(b, rt.Bounds{})
	if flags&2 != 0 {
		b.ReadLong(32)
	}
	if flags&1 != 0 {
		b.ReadLong(31)
	}
	for range 2 {
		if b.ReadBit() {
			rt.ReadSizedBits(b, rt.Bounds{})
		} else {
			b.ReadLong(8)
		}
	}
	b.ReadLong(16 + 16)
}
