package freshness

import (
	"bytes"
	"encoding/hex"
	"errors"
	"testing"
)

func TestUnwrap(t *testing.T) {
	frame := []byte{0, 20, 1, 0x42}
	for name, payload := range map[string][]byte{
		"raw":     frame,
		"hex":     []byte("00140142"),
		"geo":     {0x0a, 4, 0, 20, 1, 0x42, 0x12, 2, 8, 1},
		"geohash": {0x12, 2, 8, 1, 0x0a, 4, 0, 20, 1, 0x42, 0x1a, 1, 'x', 0x20, 1, 0x30, 4},
		"geo hex": []byte("0A040014014212020801"),
		"signed":  {3, 0x81, 0, 0x40, 3, 0x80, 4, 0, 20, 1, 0x42, 0x40},
	} {
		got, err := unwrap(payload)
		if err != nil || !bytes.Equal(got, frame) {
			t.Errorf("%s: got %x, %v", name, got, err)
		}
	}

	// The inner frame has a different length encoding from the OER envelope.
	long := append([]byte{0, 20, 0x80, 0xfc}, make([]byte, 252)...)
	signed := append([]byte{3, 0x81, 0, 0x40, 3, 0x80, 0x82, 1, 0}, long...)
	signed = append(signed, 0x40)
	got, err := unwrap([]byte(hex.EncodeToString(signed)))
	if err != nil || !bytes.Equal(got, long) {
		t.Fatalf("long signed frame: got %d bytes, %v", len(got), err)
	}

	// Signed 1609.2 payload nested inside GeoRoutedMsg / GeoHashRoutedMsg.
	signedShort := []byte{3, 0x81, 0, 0x40, 3, 0x80, 4, 0, 20, 1, 0x42, 0x40}
	routedSigned := append([]byte{0x0a, byte(len(signedShort))}, signedShort...)
	for name, payload := range map[string][]byte{
		"routed signed":     routedSigned,
		"routed signed hex": []byte(hex.EncodeToString(routedSigned)),
	} {
		got, err := unwrap(payload)
		if err != nil || !bytes.Equal(got, frame) {
			t.Errorf("%s: got %x, %v", name, got, err)
		}
	}
}

func TestUnwrapMalformed(t *testing.T) {
	for _, payload := range [][]byte{
		nil, []byte("0"), []byte("001g"), {0x0a, 0}, {0x0a, 5, 0, 20},
		{0x12, 2, 8, 1}, {0x0a, 2, 0, 20, 0x12, 3, 8},
		{3, 0x81, 0, 0x40, 3, 0x80}, {3, 0x81, 0, 0x40, 3, 0x80, 0x80},
		{3, 0x81, 0, 0x40, 3, 0x80, 0x82, 1}, {3, 0x81, 0, 0x40, 3, 0x80, 4, 0, 20},
		// Non-canonical OER lengths and missing trailing signedData.
		{3, 0x81, 0, 0x40, 3, 0x80, 0x81, 0x7f, 0, 20},
		{3, 0x81, 0, 0x40, 3, 0x80, 0x82, 0x00, 0x80, 0, 20},
		{3, 0x81, 0, 0x40, 3, 0x80, 0x85, 1, 0, 0, 0, 0, 0},
		{3, 0x81, 0, 0x40, 3, 0x80, 4, 0, 20, 1, 0x42},
	} {
		if _, err := unwrap(payload); !errors.Is(err, ErrInvalidEnvelope) || !errors.Is(err, ErrMalformed) {
			t.Errorf("%x: got %v, want invalid envelope", payload, err)
		}
	}
	// Unsupported profiles and unknown binary envelopes pass through (nil, nil).
	for name, payload := range map[string][]byte{
		"unsupported signed":        {3, 0x81, 1, 0x40, 3, 0x80, 4, 0, 20, 1, 0x42, 0x40},
		"routed unsupported signed": {0x0a, 12, 3, 0x81, 1, 0x40, 3, 0x80, 4, 0, 20, 1, 0x42, 0x40},
		"unknown json":              []byte(`{"id":20}`),
	} {
		got, err := unwrap(payload)
		if got != nil || err != nil {
			t.Errorf("%s: got %x, %v", name, got, err)
		}
	}
}
