package topic

import "strings"

// GeohashAlphabet holds the characters of a geohash. They are lowercase only.
const GeohashAlphabet = "0123456789bcdefghjkmnpqrstuvwxyz"

// Area is the region a wide-area topic addresses: every topic made of Base,
// zero to Depth more geohash levels, and Rest. The first of them is the topic
// itself, and those with Depth more levels are its cells.
//
// Rest never starts with a level that could be a geohash character, so a topic
// belongs to a region in only one way. Filters are ambiguous, because '+' can
// stand for a geohash level or a level of Rest. The methods here therefore
// never split a filter by itself; they match it against the region's topics.
type Area struct {
	Base  string // the topic up to its last geohash level
	Rest  string // what follows, with its leading '/', or ""
	Depth int    // geohash levels between Base and a cell
}

// Reached reports whether filter matches at least one topic in the region.
func (a Area) Reached(filter string) bool {
	tail, ok := Tail(filter, a.Base)
	for depth := a.Depth; ok; depth-- {
		if Match(tail, a.Rest) {
			return true
		}
		if depth == 0 {
			return false
		}
		tail, ok = CutGeohash(tail)
	}
	return false
}

// Tail returns what is left of filter, with its leading '/', after the levels
// that match all of base. That is "/#" when a '#' matches base or one of its
// parents. ok is false when filter matches neither base nor a topic below it.
// Tails and Area.Rest compare with Match, as both start with '/' or are empty.
func Tail(filter, base string) (tail string, ok bool) {
	if startsWithDollar(base) && startsWithWildcard(filter) {
		return "", false // [MQTT-4.7.2-1]
	}
	for {
		fl, frest, fmore := next(filter)
		if fl == "#" {
			return "/#", true
		}
		bl, brest, bmore := next(base)
		switch {
		case fl != "+" && fl != bl:
			return "", false
		case !bmore:
			return filter[len(fl):], true
		case !fmore:
			return "", false
		}
		filter, base = frest, brest
	}
}

// CutGeohash removes the first level of a tail. ok is false unless that level
// is one geohash character or '+'.
func CutGeohash(tail string) (rest string, ok bool) {
	if len(tail) < 2 || (len(tail) > 2 && tail[2] != '/') {
		return "", false
	}
	return tail[2:], tail[1] == '+' || strings.IndexByte(GeohashAlphabet, tail[1]) >= 0
}
