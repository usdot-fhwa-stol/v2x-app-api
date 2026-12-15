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
	"bytes"
	"encoding/hex"
	"encoding/json"
	"io"
	"strconv"
	"strings"
	"unicode/utf8"
)

// ParseJER reads a whole JER value without losing number tokens or duplicate member names.
func ParseJER(c *Context, data []byte) any {
	if len(data) > maxBytes {
		c.Fail(ErrLimit, "JSON input size")
		return nil
	}
	if !utf8.Valid(data) || !validSurrogates(data) {
		c.Fail(ErrMalformedJER, "invalid Unicode in JSON")
		return nil
	}
	decoder := json.NewDecoder(bytes.NewReader(data))
	decoder.UseNumber()
	value := parseJSONValue(c, decoder)
	if c.Err() == nil {
		if _, err := decoder.Token(); err != io.EOF {
			c.Fail(ErrMalformedJER, "trailing JSON data")
		}
	}
	c.nodes = 0
	return value
}

// encoding/json silently replaces unpaired UTF-16 escapes with U+FFFD.
func validSurrogates(data []byte) bool {
	for i := 0; i < len(data); i++ {
		if data[i] != '\\' {
			continue
		}
		i++
		if i >= len(data) || data[i] != 'u' {
			continue
		}
		if i+4 >= len(data) {
			return false
		}
		code, err := strconv.ParseUint(string(data[i+1:i+5]), 16, 16)
		if err != nil {
			return false
		}
		i += 4
		if code < 0xd800 || code > 0xdfff {
			continue
		}
		if code > 0xdbff || i+6 >= len(data) || data[i+1] != '\\' || data[i+2] != 'u' {
			return false
		}
		low, err := strconv.ParseUint(string(data[i+3:i+7]), 16, 16)
		if err != nil || low < 0xdc00 || low > 0xdfff {
			return false
		}
		i += 6
	}
	return true
}

func parseJSONValue(c *Context, decoder *json.Decoder) any {
	if !c.Enter() {
		return nil
	}
	defer c.Leave()
	token, err := decoder.Token()
	if err != nil {
		c.Fail(ErrMalformedJER, err.Error())
		return nil
	}
	switch token {
	case json.Delim('{'):
		members := make(map[string]any)
		for decoder.More() && c.Err() == nil {
			key, err := decoder.Token()
			name, ok := key.(string)
			if err != nil || !ok {
				c.Fail(ErrMalformedJER, "invalid object member")
				return nil
			}
			c.Push(name)
			if _, duplicate := members[name]; duplicate {
				c.Fail(ErrMalformedJER, "duplicate object member")
			}
			members[name] = parseJSONValue(c, decoder)
			c.Pop()
		}
		closeJSON(c, decoder, '}')
		return members
	case json.Delim('['):
		items := []any{}
		for decoder.More() && c.Err() == nil {
			c.Item(int64(len(items)))
			items = append(items, parseJSONValue(c, decoder))
			c.Pop()
		}
		closeJSON(c, decoder, ']')
		return items
	default:
		return token
	}
}

func closeJSON(c *Context, decoder *json.Decoder, end json.Delim) {
	if c.Err() != nil {
		return
	}
	if token, err := decoder.Token(); err != nil || token != end {
		c.Fail(ErrMalformedJER, "unclosed JSON object or array")
	}
}

func MarshalJER(c *Context, value any) ([]byte, error) {
	if c.Err() != nil {
		return nil, c.Err()
	}
	data, err := json.Marshal(value)
	if err != nil {
		c.Fail(ErrConstraint, err.Error())
		return nil, c.Err()
	}
	if len(data) > maxBytes {
		c.Fail(ErrLimit, "JSON output size")
		return nil, c.Err()
	}
	return data, nil
}

func JSONInteger(c *Context, value any) Integer {
	number, ok := value.(json.Number)
	if !ok {
		c.Fail(ErrMalformedJER, "expected JSON integer")
		return Integer{}
	}
	text := number.String()
	if len(text) > maxNodes {
		c.Fail(ErrLimit, "JSON integer length")
		return Integer{}
	}
	if strings.ContainsAny(text, ".eE") {
		c.Fail(ErrMalformedJER, "fractional or exponential INTEGER")
		return Integer{}
	}
	integer, err := ParseInteger(text)
	if err != nil {
		c.Fail(ErrMalformedJER, "invalid JSON integer")
	}
	return integer
}

func JERInteger(c *Context, value Integer) any {
	// Each decimal digit uses fewer than four bits.
	if value.value != nil && value.value.BitLen() > maxNodes*4 {
		c.Fail(ErrLimit, "JSON integer length")
		return nil
	}
	text := value.String()
	if len(text) > maxNodes {
		c.Fail(ErrLimit, "JSON integer length")
		return nil
	}
	return json.Number(text)
}

func JSONBoolean(c *Context, value any) bool {
	result, ok := value.(bool)
	if !ok {
		c.Fail(ErrMalformedJER, "expected JSON boolean")
	}
	return result
}

func JSONNull(c *Context, value any) Null {
	if value != nil {
		c.Fail(ErrMalformedJER, "expected JSON null")
	}
	return Null{}
}

func JSONString(c *Context, value any) string {
	result, ok := value.(string)
	if !ok {
		c.Fail(ErrMalformedJER, "expected JSON string")
	}
	return result
}

func JSONOctets(c *Context, value any) []byte {
	data, err := hex.DecodeString(JSONString(c, value))
	if err != nil {
		c.Fail(ErrMalformedJER, "invalid hexadecimal octets")
	}
	return data
}

func JEROctets(value []byte) string { return strings.ToUpper(hex.EncodeToString(value)) }

func JSONBits(c *Context, value any, fixed int) BitString {
	length := fixed
	if fixed < 0 {
		object := JSONObject(c, value)
		if len(object) != 2 {
			c.Fail(ErrMalformedJER, "BIT STRING requires value and length")
		}
		number, ok := object["length"].(json.Number)
		n, err := strconv.Atoi(string(number))
		if !ok || err != nil || n < 0 {
			c.Fail(ErrMalformedJER, "invalid BIT STRING length")
			return BitString{}
		}
		length = n
		value = object["value"]
	}
	result := BitString{JSONOctets(c, value), length}
	if !result.valid() {
		c.Fail(ErrMalformedJER, "invalid BIT STRING octets or padding")
	}
	return result
}

func JERBits(c *Context, value BitString, fixed int) any {
	if !checkedBits(c, value) {
		return nil
	}
	if fixed >= 0 {
		if value.BitLen != fixed {
			c.Fail(ErrConstraint, "BIT STRING length differs from fixed size")
		}
		return JEROctets(value.Bytes)
	}
	return map[string]any{"value": JEROctets(value.Bytes), "length": value.BitLen}
}

func JSONObject(c *Context, value any) map[string]any {
	result, ok := value.(map[string]any)
	if !ok {
		c.Fail(ErrMalformedJER, "expected JSON object")
	}
	return result
}

type missingMember struct{}

func Member(c *Context, object map[string]any, name string, required, acceptsNull bool) any {
	value, present := object[name]
	delete(object, name)
	if required && !present {
		c.Push(name)
		c.Fail(ErrMalformedJER, "missing required member")
		c.Pop()
	}
	if !present || value == nil && !required && !acceptsNull {
		return missingMember{}
	}
	return value
}

func Present(value any) bool {
	_, missing := value.(missingMember)
	return !missing
}

func CheckMembers(c *Context, object map[string]any) {
	var first string
	for name := range object {
		if first == "" || name < first {
			first = name
		}
	}
	if len(object) != 0 {
		c.Push(first)
		c.Fail(ErrMalformedJER, "unknown object member")
		c.Pop()
	}
}

func SingleMember(c *Context, value any) (string, any) {
	object := JSONObject(c, value)
	if len(object) != 1 {
		c.Fail(ErrMalformedJER, "CHOICE requires one member")
		return "", nil
	}
	for name, member := range object {
		return name, member
	}
	return "", nil
}

func JSONArray(c *Context, value any) []any {
	result, ok := value.([]any)
	if !ok {
		c.Fail(ErrMalformedJER, "expected JSON array")
	}
	return result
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
