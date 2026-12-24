// SPDX-License-Identifier: Apache-2.0 WITH LLVM-exception
//
// Copyright 2026 Neaera Consulting LLC
//
// Licensed under the Apache License, Version 2.0 (the "License") with the LLVM Exceptions; you may
// not use this file except in compliance with them.  You may obtain a copy of the License at
//
//   http://www.apache.org/licenses/LICENSE-2.0
//
// and the exceptions are in the LICENSE file of this runtime and at
// https://spdx.org/licenses/LLVM-exception.html.
//
// Unless required by applicable law or agreed to in writing, software distributed under the License is
// distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or
// implied.  See the License for the specific language governing permissions and limitations under the
// License.

// Package asn1go supplies values and primitive codec operations for generated ASN.1 Go packages.
package asn1go

import (
	"encoding/hex"
	"errors"
	"fmt"
	"math"
	"math/big"
	"reflect"
	"slices"
	"strings"
	"unicode/utf8"
)

var (
	ErrUnknownExtension = errors.New("unknown ASN.1 extension")
	ErrMalformedUPER    = errors.New("malformed UPER")
	ErrMalformedJER     = errors.New("malformed JER")
	ErrConstraint       = errors.New("ASN.1 constraint violation")
	ErrLimit            = errors.New("ASN.1 codec limit exceeded")
	ErrUnsupported      = errors.New("unsupported ASN.1 codec")
)

// Integer is an immutable ASN.1 integer. The zero value represents zero.
type Integer struct{ value *big.Int }

// IntegerFromBig copies value. A nil value represents zero.
func IntegerFromBig(value *big.Int) Integer {
	if value == nil || value.Sign() == 0 {
		return Integer{}
	}
	return Integer{new(big.Int).Set(value)}
}

func ParseInteger(decimal string) (Integer, error) {
	value, ok := new(big.Int).SetString(decimal, 10)
	if !ok {
		return Integer{}, fmt.Errorf("%w: invalid integer %q", ErrConstraint, decimal)
	}
	return IntegerFromBig(value), nil
}

// Int constructs an Integer from an int64.
func Int(value int64) Integer { return IntegerFromBig(big.NewInt(value)) }

// IntegerLiteral constructs a compiler-generated decimal constant.
func IntegerLiteral(decimal string) Integer {
	value, err := ParseInteger(decimal)
	if err != nil {
		panic(err)
	}
	return value
}

// BigInt returns an independent copy of the value.
func (i Integer) BigInt() *big.Int {
	if i.value == nil {
		return new(big.Int)
	}
	return new(big.Int).Set(i.value)
}

func (i Integer) String() string {
	if i.value == nil {
		return "0"
	}
	return i.value.String()
}

func (i Integer) Cmp(other Integer) int { return i.BigInt().Cmp(other.BigInt()) }

func Int64(c *Context, i Integer) int64 {
	value := i.BigInt()
	if !value.IsInt64() {
		c.Fail(ErrConstraint, "INTEGER does not fit int64")
		return 0
	}
	return value.Int64()
}

func Unsupported(message string) error { return fmt.Errorf("%w: %s", ErrUnsupported, message) }

func Equal[T any](a, b T) bool {
	return equalValue(reflect.ValueOf(a), reflect.ValueOf(b))
}

func equalValue(a, b reflect.Value) bool {
	if !a.IsValid() || !b.IsValid() {
		return a.IsValid() == b.IsValid()
	}
	if a.Type() != b.Type() {
		return false
	}
	switch a.Kind() {
	case reflect.Slice:
		if a.Len() != b.Len() {
			return false
		}
		for i := range a.Len() {
			if !equalValue(a.Index(i), b.Index(i)) {
				return false
			}
		}
		return true
	case reflect.Ptr, reflect.Interface:
		if a.IsNil() || b.IsNil() {
			return a.IsNil() == b.IsNil()
		}
		return equalValue(a.Elem(), b.Elem())
	case reflect.Struct:
		if a.CanInterface() {
			if ai, ok := a.Interface().(Integer); ok {
				return ai.Cmp(b.Interface().(Integer)) == 0
			}
		}
		for i := range a.NumField() {
			if !equalValue(a.Field(i), b.Field(i)) {
				return false
			}
		}
		return true
	default:
		return reflect.DeepEqual(a.Interface(), b.Interface())
	}
}

// Null represents a present ASN.1 NULL. A nil *Null represents absence.
type Null struct{}

// BitString holds exactly BitLen bits in MSB-first order.
type BitString struct {
	Bytes  []byte
	BitLen int
}

func (s BitString) valid() bool {
	if s.BitLen < 0 || len(s.Bytes) != s.BitLen/8+boolInt(s.BitLen%8 != 0) {
		return false
	}
	return s.BitLen%8 == 0 || s.Bytes[len(s.Bytes)-1]&byte(0xff>>uint(s.BitLen%8)) == 0
}

func (s BitString) bit(i int64) bool { return s.Bytes[i/8]&(0x80>>uint(i%8)) != 0 }

// HasBit is the predicate used for presence and extension bitmaps.
func (s BitString) HasBit(index int64) bool {
	return index >= 0 && index < int64(s.BitLen) && s.bit(index)
}

func checkedBits(c *Context, value BitString) bool {
	if !value.valid() {
		c.Fail(ErrConstraint, "invalid BIT STRING length or nonzero unused bits")
		return false
	}
	return true
}

func (s BitString) Equal(other BitString) bool {
	return s.BitLen == other.BitLen && slices.Equal(s.Bytes, other.Bytes)
}

// EqualNamed compares the bits set in values of a named BIT STRING.
func (s BitString) EqualNamed(other BitString) bool {
	return s.valid() && other.valid() &&
		slices.Equal(trimNamedOctets(s.Bytes), trimNamedOctets(other.Bytes))
}

func trimNamedOctets(octets []byte) []byte {
	for len(octets) > 0 && octets[len(octets)-1] == 0 {
		octets = octets[:len(octets)-1]
	}
	return octets
}

// NamedBits constructs a generated named-bit literal.
func NamedBits(length int, indexes ...int) BitString {
	s := BitString{Bytes: make([]byte, (length+7)/8), BitLen: length}
	for _, index := range indexes {
		s.Bytes[index/8] |= 0x80 >> uint(index%8)
	}
	return s
}

func boolInt(b bool) int {
	if b {
		return 1
	}
	return 0
}

func One(b bool) int64      { return int64(boolInt(b)) }
func Ptr[T any](value T) *T { return &value }

const (
	maxBytes = 16 << 20
	maxDepth = 128
	maxNodes = 1 << 20
)

// Context records the first failure and shares limits across all parts of one PDU.
type Context struct {
	MaxNodes              int
	SkipUnknownExtensions bool
	err                   error
	path                  []string
	depth, nodes          int
	openTypeBytes         int
	expanded              int
}

func (c *Context) maxNodes() int {
	if c.MaxNodes > 0 {
		return c.MaxNodes
	}
	return maxNodes
}

func (c *Context) Err() error { return c.err }

func (c *Context) Fail(kind error, message string) {
	if c.err == nil {
		c.err = fmt.Errorf("%w at %s: %s", kind, strings.Join(c.path, "."), message)
	}
}

func (c *Context) Push(part string) { c.path = append(c.path, part) }
func (c *Context) Item(index int64) { c.Push(fmt.Sprintf("[%d]", index)) }
func (c *Context) Pop()             { c.path = c.path[:len(c.path)-1] }

func (c *Context) Enter() bool {
	if c.err != nil {
		return false
	}
	if c.depth >= maxDepth || c.nodes >= c.maxNodes() {
		c.Fail(ErrLimit, "nesting or collection size")
		return false
	}
	c.depth++
	c.nodes++
	return true
}

func (c *Context) Leave() { c.depth-- }

func (c *Context) openType(size int) bool {
	if size > 2*maxBytes-c.openTypeBytes {
		c.Fail(ErrLimit, "aggregate open type size")
		return false
	}
	c.openTypeBytes += size
	return c.err == nil
}

func SelectInt(condition bool, yes, no func() int64) int64 {
	if condition {
		return yes()
	}
	return no()
}

func CheckChoice(c *Context, count int64) {
	if count != 1 {
		c.Fail(ErrConstraint, "CHOICE requires exactly one alternative")
	}
}

func Deref[T any](c *Context, value *T) T {
	if value == nil {
		c.Fail(ErrConstraint, "required recursive component is missing")
		var zero T
		return zero
	}
	return *value
}

func All[S ~[]T, T any](values S, valid func(T) bool) bool {
	for _, value := range values {
		if !valid(value) {
			return false
		}
	}
	return true
}

func AllRunes(text string, valid func(rune) bool) bool {
	for _, r := range text {
		if !valid(r) {
			return false
		}
	}
	return true
}

func InCharacters(ch rune, permitted string) bool { return strings.ContainsRune(permitted, ch) }

func InAlphabet(text, alphabet string) bool {
	const printable = " '()+,-./0123456789:=?ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz"
	return AllRunes(text, func(r rune) bool {
		switch alphabet {
		case "ia5String":
			return r <= 127
		case "visibleString":
			return r >= 32 && r <= 126
		case "numericString":
			return r == ' ' || r >= '0' && r <= '9'
		case "printableString":
			return strings.ContainsRune(printable, r)
		}
		return false
	})
}

func SameNamedBits(value BitString, indexes ...int) bool {
	if !value.valid() {
		return false
	}
	seen := 0
	for i := range value.BitLen {
		if value.HasBit(int64(i)) {
			if !slices.Contains(indexes, i) {
				return false
			}
			seen++
		}
	}
	return seen == len(indexes)
}

// Bounds is the effective root selected by the compiler. An empty endpoint is unbounded.
type Bounds struct {
	Min, Max   string
	Extensible bool
}

func (bounds Bounds) integers() (lo, hi *big.Int) {
	if bounds.Min != "" {
		lo = IntegerLiteral(bounds.Min).BigInt()
	}
	if bounds.Max != "" {
		hi = IntegerLiteral(bounds.Max).BigInt()
	}
	return
}

func inRange(x, lo, hi *big.Int) bool {
	return (lo == nil || x.Cmp(lo) >= 0) && (hi == nil || x.Cmp(hi) <= 0)
}

func CheckInteger(c *Context, value Integer, bounds Bounds) {
	lo, hi := bounds.integers()
	if !bounds.Extensible && !inRange(value.BigInt(), lo, hi) {
		c.Fail(ErrConstraint, "INTEGER outside the allowed range")
	}
}

func (bounds Bounds) sizes() (lo, hi int64) {
	loBig, hiBig := bounds.integers()
	if loBig != nil {
		if loBig.IsInt64() {
			lo = loBig.Int64()
		} else if loBig.Sign() > 0 {
			lo = math.MaxInt64
		}
	}
	hi = -1
	if hiBig != nil {
		if hiBig.IsInt64() {
			hi = hiBig.Int64()
		} else if hiBig.Sign() < 0 {
			hi = 0
		}
	}
	return
}

func (bounds Bounds) sizeContains(n int64) bool {
	lo, hi := bounds.integers()
	return n >= 0 && inRange(big.NewInt(n), lo, hi)
}

func CheckSize(c *Context, n int64, bounds Bounds) {
	if !bounds.Extensible && !bounds.sizeContains(n) {
		c.Fail(ErrConstraint, "size outside the allowed range")
	}
}

func CheckString(c *Context, value string, alphabet string) {
	if !utf8.ValidString(value) {
		c.Fail(ErrConstraint, "invalid UTF-8")
	}
	if alphabet != "" {
		for _, ch := range value {
			if !strings.ContainsRune(alphabet, ch) {
				c.Fail(ErrConstraint, "character outside the alphabet")
				break
			}
		}
	}
}

func StringSize(value string) int64 { return int64(utf8.RuneCountInString(value)) }

func JEROctets(value []byte) string { return strings.ToUpper(hex.EncodeToString(value)) }
