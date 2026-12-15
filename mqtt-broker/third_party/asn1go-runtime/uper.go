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

package asn1go

import (
	"math/big"
	"math/bits"
	"strings"
	"unicode/utf8"
)

const fragmentSize = 16384

// Buffer keeps the bit positions of one complete value or bounded open type.
type Buffer struct {
	c         *Context
	data      []byte
	pos, size int
	lists     []listFragment
}

type listFragment struct {
	size      Bounds
	extension bool
}

func NewReader(c *Context, data []byte) *Buffer {
	if len(data) > maxBytes {
		c.Fail(ErrLimit, "input size")
		return &Buffer{c: c}
	}
	return &Buffer{c: c, data: data, size: len(data) * 8}
}

func NewWriter(c *Context) *Buffer { return &Buffer{c: c} }

func (b *Buffer) canRead(n int64) bool {
	if b.c.Err() != nil {
		return false
	}
	if n < 0 || n > int64(b.size-b.pos) {
		b.c.Fail(ErrMalformedUPER, "truncated bit field")
		return false
	}
	return true
}

func (b *Buffer) ReadBit() bool { return b.ReadLong(1) != 0 }

func (b *Buffer) ReadLong(n int64) int64 {
	if n > 64 || !b.canRead(n) {
		if n > 64 {
			b.c.Fail(ErrMalformedUPER, "invalid bit field width")
		}
		return 0
	}
	var value uint64
	for range n {
		value = value<<1 | uint64(b.data[b.pos/8]>>uint(7-b.pos%8)&1)
		b.pos++
	}
	return int64(value)
}

func (b *Buffer) ReadBits(n int64) BitString {
	if !b.canRead(n) {
		return BitString{}
	}
	result := BitString{Bytes: make([]byte, (n+7)/8), BitLen: int(n)}
	if b.pos%8 == 0 {
		copy(result.Bytes, b.data[b.pos/8:])
		b.pos += int(n)
		if n%8 != 0 {
			result.Bytes[len(result.Bytes)-1] &= 0xff << uint(8-n%8)
		}
		return result
	}
	for i := range n {
		if b.ReadBit() {
			result.Bytes[i/8] |= 0x80 >> uint(i%8)
		}
	}
	return result
}

// HasBit is the predicate used for presence and extension bitmaps.
func (s BitString) HasBit(index int64) bool {
	return index >= 0 && index < int64(s.BitLen) && s.bit(index)
}

func (b *Buffer) Write(value, n int64) {
	if b.c.Err() != nil {
		return
	}
	if n < 0 || n > 64 || n > int64(maxBytes*8-b.size) {
		b.c.Fail(ErrLimit, "output size or bit field width")
		return
	}
	for i := n - 1; i >= 0; i-- {
		if b.size%8 == 0 {
			b.data = append(b.data, 0)
		}
		b.data[b.size/8] |= byte(uint64(value)>>uint(i)&1) << uint(7-b.size%8)
		b.size++
	}
}

func (b *Buffer) writeBits(s BitString) {
	if s.BitLen > maxBytes*8-b.size {
		b.c.Fail(ErrLimit, "output size")
		return
	}
	if b.c.Err() != nil {
		return
	}
	if b.size%8 == 0 {
		b.data = append(b.data, s.Bytes...)
		b.size += s.BitLen
		return
	}
	for i, octet := range s.Bytes {
		width := min(8, s.BitLen-i*8)
		b.Write(int64(octet>>uint(8-width)), int64(width))
	}
}

func (b *Buffer) Bytes() []byte {
	if b.size == 0 {
		return []byte{0}
	}
	return b.data
}

// Finish checks X.691 11.1.3.1 padding, including the zero-field case.
func (b *Buffer) Finish() {
	if b.c.Err() != nil {
		return
	}
	if b.pos == 0 {
		if b.size == 8 && b.data[0] == 0 {
			return
		}
	} else if remaining := b.size - b.pos; remaining < 8 && b.ReadLong(int64(remaining)) == 0 {
		return
	}
	b.c.Fail(ErrMalformedUPER, "invalid padding or trailing data")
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
		lo = loBig.Int64()
	}
	hi = -1
	if hiBig != nil {
		hi = hiBig.Int64()
	}
	return
}

func (bounds Bounds) sizeContains(n int64) bool {
	lo, hi := bounds.sizes()
	return n >= lo && (hi < 0 || n <= hi)
}

func CheckSize(c *Context, n int64, bounds Bounds) {
	if !bounds.Extensible && !bounds.sizeContains(n) {
		c.Fail(ErrConstraint, "size outside the allowed range")
	}
}

func CheckRootSize(b *Buffer, n int64, bounds Bounds) int64 {
	if !bounds.sizeContains(n) {
		b.c.Fail(ErrMalformedUPER, "size outside the root range")
	}
	return n
}

func Constrained(b *Buffer, raw, lo, hi int64) int64 {
	if uint64(raw) > uint64(hi)-uint64(lo) || hi < lo {
		b.c.Fail(ErrMalformedUPER, "unused constrained code point")
		return 0
	}
	return int64(uint64(raw) + uint64(lo))
}

func (b *Buffer) readBig(width int) *big.Int {
	value := new(big.Int)
	if !b.canRead(int64(width)) {
		return value
	}
	if width <= 64 {
		return value.SetUint64(uint64(b.ReadLong(int64(width))))
	}
	return value.SetBytes(b.ReadBits(int64(width)).Bytes).Rsh(value, uint((8-width%8)%8))
}

func (b *Buffer) writeBig(value *big.Int, width int) {
	if width <= 64 {
		b.Write(int64(value.Uint64()), int64(width))
		return
	}
	if width > maxBytes*8 {
		b.c.Fail(ErrLimit, "INTEGER width")
		return
	}
	padded := new(big.Int).Lsh(value, uint((8-width%8)%8))
	b.writeBits(BitString{padded.FillBytes(make([]byte, (width+7)/8)), width})
}

func ReadInteger(b *Buffer, bounds Bounds) Integer {
	lo, hi := bounds.integers()
	outside := bounds.Extensible && b.ReadBit()
	var value *big.Int
	switch {
	case outside || lo == nil:
		value = b.readIntegerOctets(true)
	case hi == nil:
		offset := b.readIntegerOctets(false)
		value = offset.Add(offset, lo)
	default:
		diff := new(big.Int).Sub(hi, lo)
		offset := b.readBig(diff.BitLen())
		if offset.Cmp(diff) > 0 {
			b.c.Fail(ErrMalformedUPER, "unused INTEGER code point")
		}
		value = offset.Add(offset, lo)
	}
	if outside == inRange(value, lo, hi) {
		b.c.Fail(ErrMalformedUPER, "INTEGER is on the wrong side of its root range")
	}
	return IntegerFromBig(value)
}

func WriteInteger(b *Buffer, integer Integer, bounds Bounds) {
	lo, hi := bounds.integers()
	value := integer.BigInt()
	outside := !inRange(value, lo, hi)
	if bounds.Extensible {
		b.Write(One(outside), 1)
	} else if outside {
		b.c.Fail(ErrConstraint, "INTEGER outside the allowed range")
		return
	}
	switch {
	case outside || lo == nil:
		b.writeIntegerOctets(value, true)
	case hi == nil:
		b.writeIntegerOctets(value.Sub(value, lo), false)
	default:
		b.writeBig(value.Sub(value, lo), new(big.Int).Sub(hi, lo).BitLen())
	}
}

func (b *Buffer) readIntegerOctets(signed bool) *big.Int {
	octets := b.readSized(Bounds{}, 8).Bytes
	value := new(big.Int).SetBytes(octets)
	if len(octets) == 0 {
		b.c.Fail(ErrMalformedUPER, "empty INTEGER")
		return value
	}
	if len(octets) > 1 && (octets[0] == 0 && (!signed || octets[1]&0x80 == 0) ||
		signed && octets[0] == 0xff && octets[1]&0x80 != 0) {
		b.c.Fail(ErrMalformedUPER, "redundant INTEGER sign or leading octet")
	}
	if signed && octets[0]&0x80 != 0 {
		value.Sub(value, new(big.Int).Lsh(big.NewInt(1), uint(8*len(octets))))
	}
	return value
}

func (b *Buffer) writeIntegerOctets(value *big.Int, signed bool) {
	var octets []byte
	if signed && value.Sign() < 0 {
		complement := new(big.Int).Not(value)
		length := (complement.BitLen() + 8) / 8
		twos := new(big.Int).Lsh(big.NewInt(1), uint(length*8))
		octets = twos.Add(twos, value).FillBytes(make([]byte, length))
	} else {
		octets = value.Bytes()
		if len(octets) == 0 || signed && octets[0]&0x80 != 0 {
			octets = append([]byte{0}, octets...)
		}
	}
	WriteOctets(b, octets, Bounds{})
}

func ReadSmallNumber(b *Buffer) int64 {
	if !b.ReadBit() {
		return b.ReadLong(6)
	}
	value := b.readIntegerOctets(false)
	if !value.IsInt64() || value.Int64() < 64 {
		b.c.Fail(ErrMalformedUPER, "invalid normally small number")
		return 0
	}
	return value.Int64()
}

func WriteSmallNumber(b *Buffer, value int64) {
	b.Write(One(value >= 64), 1)
	if value < 64 {
		b.Write(value, 6)
	} else {
		b.writeIntegerOctets(big.NewInt(value), false)
	}
}

func (b *Buffer) readFragment() int64 {
	if !b.ReadBit() {
		return b.ReadLong(7)
	}
	if !b.ReadBit() {
		n := b.ReadLong(14)
		if n < 128 {
			b.c.Fail(ErrMalformedUPER, "non-minimal length determinant")
		}
		return n
	}
	n := b.ReadLong(6)
	if n < 1 || n > 4 {
		b.c.Fail(ErrMalformedUPER, "invalid fragment multiplier")
		return 0
	}
	return n * fragmentSize
}

func ReadLength(b *Buffer) int64 {
	length := b.readFragment()
	if length >= fragmentSize {
		b.c.Fail(ErrMalformedUPER, "unexpected fragmented length")
		return 0
	}
	return length
}

func (b *Buffer) writeFragment(n int64) int64 {
	switch {
	case n < 128:
		b.Write(n, 8)
	case n < fragmentSize:
		b.Write(n|0x8000, 16)
	default:
		units := min(4, n/fragmentSize)
		b.Write(0xc0|units, 8)
		return units * fragmentSize
	}
	return n
}

func (size Bounds) checkLength(b *Buffer, n int64, extension bool) {
	if extension == size.sizeContains(n) {
		b.c.Fail(ErrMalformedUPER, "length is on the wrong side of its root range")
	}
}

func listReadLength(b *Buffer, size Bounds) (int64, bool, bool) {
	lo, hi := size.sizes()
	extension := size.Extensible && b.ReadBit()
	if !extension && hi >= 0 && hi < 65536 {
		return Constrained(b, b.ReadLong(int64(bits.Len64(uint64(hi-lo)))), lo, hi), true, false
	}
	return b.readFragment(), false, extension
}

func listWriteLength(b *Buffer, n int64, size Bounds) (int64, bool) {
	lo, hi := size.sizes()
	extension := !size.sizeContains(n)
	if size.Extensible {
		b.Write(One(extension), 1)
	} else {
		CheckSize(b.c, n, size)
	}
	if !extension && hi >= 0 && hi < 65536 {
		b.Write(n-lo, int64(bits.Len64(uint64(hi-lo))))
		return n, true
	}
	return b.writeFragment(n), false
}

func ReadListLength(b *Buffer, size Bounds) int64 {
	n, constrained, extension := listReadLength(b, size)
	if !constrained && n >= fragmentSize {
		// Nested lists finish their fragments before the containing list resumes.
		b.lists = append(b.lists, listFragment{size, extension})
	} else {
		size.checkLength(b, n, extension)
	}
	return n
}

func WriteListLength(b *Buffer, n int64, size Bounds) { listWriteLength(b, n, size) }

func ReadListFragment(b *Buffer, read, count int64) int64 {
	if read != count || count%fragmentSize != 0 || len(b.lists) == 0 {
		return 0
	}
	n := b.readFragment()
	if n < fragmentSize {
		last := len(b.lists) - 1
		list := b.lists[last]
		b.lists = b.lists[:last]
		list.size.checkLength(b, count+n, list.extension)
	}
	return n
}

func WriteListFragment(b *Buffer, written, total int64) {
	const maxFragment = 4 * fragmentSize
	whole := total / maxFragment * maxFragment
	lastFragment := total / fragmentSize * fragmentSize
	if written <= whole && written%maxFragment == 0 || written > whole && written == lastFragment {
		b.writeFragment(total - written)
	}
}

func (b *Buffer) readSized(size Bounds, width int64) BitString {
	content, _ := b.readSizedCount(size, width)
	return content
}

func (b *Buffer) readSizedCount(size Bounds, width int64) (BitString, int64) {
	first, constrained, extension := listReadLength(b, size)
	if constrained || first < fragmentSize {
		size.checkLength(b, first, extension)
		return b.ReadBits(first * width), first
	}
	result := NewWriter(b.c)
	total := first
	for n := first; b.c.Err() == nil; {
		result.writeBits(b.ReadBits(n * width))
		if n < fragmentSize || b.c.Err() != nil {
			break
		}
		n = b.readFragment()
		total += n
		if width == 0 && total > maxBytes {
			b.c.Fail(ErrLimit, "character count")
		}
	}
	size.checkLength(b, total, extension)
	return BitString{result.data, result.size}, total
}

func (b *Buffer) writeSized(value BitString, n, width int64, size Bounds) {
	first, constrained := listWriteLength(b, n, size)
	if constrained || first < fragmentSize {
		b.writeBits(value)
		return
	}
	parts := &Buffer{c: b.c, data: value.Bytes, size: value.BitLen}
	for count := first; b.c.Err() == nil; {
		b.writeBits(parts.ReadBits(count * width))
		n -= count
		if count < fragmentSize || b.c.Err() != nil {
			break
		}
		count = b.writeFragment(n)
	}
}

func ReadOctets(b *Buffer, n int64) []byte {
	if n < 0 || n > maxBytes {
		b.c.Fail(ErrLimit, "octet count")
		return nil
	}
	return b.ReadBits(n * 8).Bytes
}

func ReadSizedOctets(b *Buffer, size Bounds) []byte  { return b.readSized(size, 8).Bytes }
func ReadSizedBits(b *Buffer, size Bounds) BitString { return b.readSized(size, 1) }

func WriteOctets(b *Buffer, octets []byte, size Bounds) {
	if len(octets) > maxBytes {
		b.c.Fail(ErrLimit, "octet count")
		return
	}
	b.writeSized(BitString{octets, len(octets) * 8}, int64(len(octets)), 8, size)
}

func checkedBits(c *Context, value BitString) bool {
	if !value.valid() {
		c.Fail(ErrConstraint, "invalid BIT STRING length or nonzero unused bits")
		return false
	}
	return true
}

func WriteBitString(b *Buffer, value BitString, size Bounds, named bool) {
	if !checkedBits(b.c, value) {
		return
	}
	if value.BitLen > maxBytes*8 {
		b.c.Fail(ErrLimit, "bit count")
		return
	}
	if named {
		lo, _ := size.sizes()
		length := value.BitLen
		for int64(length) > lo && !value.HasBit(int64(length-1)) {
			length--
		}
		length = max(length, int(lo))
		if length > maxBytes*8 {
			b.c.Fail(ErrLimit, "bit count")
			return
		}
		bytes := make([]byte, (length+7)/8)
		copy(bytes, value.Bytes)
		value = BitString{bytes, length}
	}
	b.writeSized(value, int64(value.BitLen), 1, size)
}

func ReadUTF8(b *Buffer) string {
	data := ReadSizedOctets(b, Bounds{})
	if !utf8.Valid(data) {
		b.c.Fail(ErrMalformedUPER, "invalid UTF-8")
	}
	return string(data)
}

func WriteUTF8(b *Buffer, value string) {
	if !utf8.ValidString(value) {
		b.c.Fail(ErrConstraint, "invalid UTF-8")
		return
	}
	WriteOctets(b, []byte(value), Bounds{})
}

func ReadCharacters(b *Buffer, length, width int64, alphabet string, numbered bool) string {
	if length < 0 || length > maxBytes || width != 0 && !b.canRead(length*width) {
		b.c.Fail(ErrLimit, "character count")
		return ""
	}
	if width == 0 {
		if length > int64(maxBytes-b.c.expanded) {
			b.c.Fail(ErrLimit, "aggregate zero-width character count")
			return ""
		}
		b.c.expanded += int(length)
	}
	permitted := []rune(alphabet)
	var text strings.Builder
	for range length {
		if b.c.Err() != nil {
			break
		}
		number := b.ReadLong(width)
		ch := rune(number)
		if numbered {
			if number >= int64(len(permitted)) {
				b.c.Fail(ErrMalformedUPER, "unused character index")
				break
			}
			ch = permitted[number]
		}
		if alphabet != "" && !strings.ContainsRune(alphabet, ch) || !utf8.ValidRune(ch) {
			b.c.Fail(ErrMalformedUPER, "character outside the alphabet")
			break
		}
		text.WriteRune(ch)
	}
	return text.String()
}

func ReadSizedCharacters(b *Buffer, size Bounds, width int64, alphabet string, numbered bool) string {
	content, count := b.readSizedCount(size, width)
	reader := &Buffer{c: b.c, data: content.Bytes, size: content.BitLen}
	return ReadCharacters(reader, count, width, alphabet, numbered)
}

func WriteCharacters(b *Buffer, value string, size Bounds, width int64, alphabet string, numbered bool) {
	if !utf8.ValidString(value) || len(value) > maxBytes {
		b.c.Fail(ErrConstraint, "invalid or oversized character string")
		return
	}
	content := NewWriter(b.c)
	permitted := []rune(alphabet)
	for _, ch := range value {
		if b.c.Err() != nil {
			return
		}
		number := int64(ch)
		if numbered {
			number = -1
			for index, allowed := range permitted {
				if ch == allowed {
					number = int64(index)
					break
				}
			}
		}
		if number < 0 || number >= 1<<width || alphabet != "" && !strings.ContainsRune(alphabet, ch) {
			b.c.Fail(ErrConstraint, "character outside the alphabet")
			return
		}
		content.Write(number, width)
	}
	b.writeSized(BitString{content.data, content.size}, int64(utf8.RuneCountInString(value)), width, size)
}

func ReadOpenType(b *Buffer) *Buffer {
	data := ReadSizedOctets(b, Bounds{})
	if !b.c.openType(len(data)) {
		return &Buffer{c: b.c}
	}
	return NewReader(b.c, data)
}

func WriteOpenType(b, inner *Buffer) {
	data := inner.Bytes()
	if b.c.openType(len(data)) {
		WriteOctets(b, data, Bounds{})
	}
}

// ReadAdditions implements the normally small length in X.691 19.8.
func ReadAdditions(b *Buffer, known int64) BitString {
	var bitmap BitString
	if b.ReadBit() {
		bitmap = b.readSized(Bounds{}, 1)
		if bitmap.BitLen <= 64 {
			b.c.Fail(ErrMalformedUPER, "invalid normally small bitmap length")
		}
	} else {
		bitmap = b.ReadBits(b.ReadLong(6) + 1)
	}
	any := false
	for index := int64(0); index < int64(bitmap.BitLen); index++ {
		if bitmap.bit(index) {
			any = true
			if index >= known {
				b.c.Fail(ErrUnknownExtension, "unknown SEQUENCE or SET addition")
				break
			}
		}
	}
	if !any {
		b.c.Fail(ErrMalformedUPER, "empty extension bitmap")
	}
	return bitmap
}

func WriteAdditions(b *Buffer, flags ...bool) {
	n := len(flags)
	b.Write(One(n > 64), 1)
	if n <= 64 {
		b.Write(int64(n-1), 6)
		for _, flag := range flags {
			b.Write(One(flag), 1)
		}
		return
	}
	content := NewWriter(b.c)
	for _, flag := range flags {
		content.Write(One(flag), 1)
	}
	b.writeSized(BitString{content.data, content.size}, int64(n), 1, Bounds{})
}

func ReadEnum(b *Buffer, index int64, extension bool, values ...int64) int64 {
	if index < 0 || index >= int64(len(values)) {
		if extension {
			b.c.Fail(ErrUnknownExtension, "unknown ENUMERATED extension index")
		} else {
			b.c.Fail(ErrMalformedUPER, "unknown ENUMERATED root index")
		}
		return 0
	}
	return values[index]
}

func EnumIndex(c *Context, value int64, values ...int64) int64 {
	for index, candidate := range values {
		if value == candidate {
			return int64(index)
		}
	}
	c.Fail(ErrConstraint, "unknown ENUMERATED item")
	return 0
}
