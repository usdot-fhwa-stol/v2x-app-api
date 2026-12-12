// Package topic implements MQTT topic filter matching without allocating, so
// it can run on every publish and delivery.
//
// Filters follow MQTT 3.1.1 and 5: levels are separated by '/', '+' matches
// exactly one level, '#' matches the parent level and any number of child
// levels and must be last. Filters starting with a wildcard never match topics
// starting with '$' (such as $SYS topics).
package topic

import (
	"strings"
	"unicode/utf8"
)

// MaxLength is the longest topic or filter accepted, in bytes.
const MaxLength = 65535

const sharePrefix = "$share/"

// next splits off the first level of s.
func next(s string) (level, rest string, more bool) {
	i := strings.IndexByte(s, '/')
	if i < 0 {
		return s, "", false
	}
	return s[:i], s[i+1:], true
}

// startsWithWildcard reports whether the first level of f is '+' or '#'.
func startsWithWildcard(f string) bool {
	return len(f) > 0 && (f[0] == '+' || f[0] == '#') && (len(f) == 1 || f[1] == '/')
}

// startsWithDollar reports whether the first level of t is a literal beginning with '$'.
func startsWithDollar(t string) bool {
	return len(t) > 0 && t[0] == '$'
}

// Match reports whether filter matches the topic name.
func Match(filter, topic string) bool {
	if startsWithDollar(topic) && startsWithWildcard(filter) {
		return false // [MQTT-4.7.2-1]
	}
	for {
		fl, frest, fmore := next(filter)
		if fl == "#" {
			return true
		}
		tl, trest, tmore := next(topic)
		if fl != "+" && fl != tl {
			return false
		}
		switch {
		case !fmore && !tmore:
			return true
		case !tmore:
			// "a/#" matches "a"
			return frest == "#"
		case !fmore:
			return false
		}
		filter, topic = frest, trest
	}
}

// Covers reports whether every topic that sub can match is also matched by
// rule. A topic name is a filter without wildcards, so Covers(rule, topic)
// equals Match(rule, topic).
func Covers(rule, sub string) bool {
	if startsWithDollar(sub) && startsWithWildcard(rule) {
		return false
	}
	for {
		rl, rrest, rmore := next(rule)
		if rl == "#" {
			return true
		}
		sl, srest, smore := next(sub)
		switch {
		case sl == "#":
			return false
		case sl == "+":
			if rl != "+" {
				return false
			}
		case rl != "+" && rl != sl:
			return false
		}
		switch {
		case !rmore && !smore:
			return true
		case !smore:
			return rrest == "#"
		case !rmore:
			return false
		}
		rule, sub = rrest, srest
	}
}

// Intersects reports whether some topic name is matched by both filters.
func Intersects(a, b string) bool {
	if (startsWithWildcard(a) && startsWithDollar(b)) || (startsWithWildcard(b) && startsWithDollar(a)) {
		return false
	}
	for {
		al, arest, amore := next(a)
		bl, brest, bmore := next(b)
		if al == "#" || bl == "#" {
			return true
		}
		if al != "+" && bl != "+" && al != bl {
			return false
		}
		switch {
		case !amore && !bmore:
			return true
		case !amore:
			return brest == "#"
		case !bmore:
			return arest == "#"
		}
		a, b = arest, brest
	}
}

// StripShare returns the filter inside a shared subscription
// ("$share/{group}/{filter}"), and whether the filter was shared.
func StripShare(filter string) (string, bool) {
	if len(filter) < len(sharePrefix) || !strings.EqualFold(filter[:len(sharePrefix)], sharePrefix) {
		return filter, false
	}
	rest := filter[len(sharePrefix):]
	i := strings.IndexByte(rest, '/')
	if i < 0 {
		return filter, false
	}
	return rest[i+1:], true
}

// ValidFilter reports whether f is a valid topic filter: non-empty, valid
// UTF-8 without NUL, '#' only as the whole last level, '+' only as a whole level.
func ValidFilter(f string) bool {
	if len(f) == 0 || len(f) > MaxLength || !utf8.ValidString(f) || strings.IndexByte(f, 0) >= 0 {
		return false
	}
	for {
		l, rest, more := next(f)
		if strings.ContainsAny(l, "+#") && l != "+" && l != "#" {
			return false
		}
		if l == "#" && more {
			return false
		}
		if !more {
			return true
		}
		f = rest
	}
}

// ValidTopic reports whether t is a valid topic name: a valid filter without wildcards.
func ValidTopic(t string) bool {
	return ValidFilter(t) && !strings.ContainsAny(t, "+#")
}

// levelRank orders level kinds from least to most specific.
func levelRank(level string, present bool) int {
	switch {
	case !present:
		return 3 // the filter ends here: matches only this exact depth
	case level == "#":
		return 0
	case level == "+":
		return 1
	default:
		return 2
	}
}

// CompareSpecificity returns a positive number when a is more specific than
// b, negative when less specific, and 0 when they are equally specific. Filters
// are compared level by level: a literal level is more specific than '+',
// which is more specific than '#'; a filter that ends is more specific than one
// that continues with '#'. Ties are broken by string order so the result is a
// total order.
func CompareSpecificity(a, b string) int {
	x, y := a, b
	xPresent, yPresent := true, true
	for xPresent || yPresent {
		var xl, yl string
		var xmore, ymore bool
		if xPresent {
			xl, x, xmore = next(x)
		}
		if yPresent {
			yl, y, ymore = next(y)
		}
		rx, ry := levelRank(xl, xPresent), levelRank(yl, yPresent)
		if rx != ry {
			return rx - ry
		}
		if rx == 0 { // both '#': nothing follows
			break
		}
		xPresent, yPresent = xPresent && xmore, yPresent && ymore
	}
	return strings.Compare(b, a)
}
