package freshness

import (
	"bytes"
	"encoding/hex"

	"google.golang.org/protobuf/encoding/protowire"
)

// unwrap extracts the UPER MessageFrame after the caller selects a J2735 topic.
// The provider may hex-encode the entire wire payload. Unknown formats have
// no usable timestamp and return nil, nil.
func unwrap(payload []byte) ([]byte, error) {
	if len(payload) == 0 {
		return nil, envelopeErr("empty payload")
	}
	if payload[0] == '0' || payload[0] == '1' {
		decoded := make([]byte, hex.DecodedLen(len(payload)))
		if _, err := hex.Decode(decoded, payload); err != nil {
			return nil, envelopeErr("malformed hex")
		}
		payload = decoded
	}
	switch payload[0] {
	case 0: // Supported J2735 MessageFrame IDs fit in the second byte.
		return payload, nil
	case 0x0a, 0x12, 0x1a: // msgBytes, time or position/geohash
		frame, err := routedFrame(payload)
		if err != nil || frame[0] != 3 {
			return frame, err
		}
		return signedFrame(frame)
	case 3:
		return signedFrame(payload)
	}
	return nil, nil
}

// GeoRoutedMsg and GeoHashRoutedMsg both use bytes field 1 for msgBytes.
// The wrapper's timestamp is not the generation time of the J2735 message.
func routedFrame(payload []byte) ([]byte, error) {
	var frame []byte
	for len(payload) > 0 {
		field, typ, n := protowire.ConsumeTag(payload)
		if n < 0 || typ == protowire.StartGroupType {
			return nil, envelopeErr("malformed routed protobuf")
		}
		payload = payload[n:]
		if field == 1 {
			if typ != protowire.BytesType {
				return nil, envelopeErr("malformed routed protobuf")
			}
			frame, n = protowire.ConsumeBytes(payload)
		} else {
			n = protowire.ConsumeFieldValue(field, typ, payload)
		}
		if n < 0 {
			return nil, envelopeErr("malformed routed protobuf")
		}
		payload = payload[n:]
	}
	if len(frame) == 0 {
		return nil, envelopeErr("malformed routed protobuf")
	}
	return frame, nil
}

// signedFrame recognizes the NMI IEEE 1609.2 signedData profile with SHA-256
// and embedded unsecuredData. This extracts the payload only. It does not
// verify the signature or interpret the signer and header fields.
func signedFrame(payload []byte) ([]byte, error) {
	data, ok := bytes.CutPrefix(payload, []byte{3, 0x81, 0, 0x40, 3, 0x80})
	if !ok {
		return nil, nil
	}
	if len(data) == 0 {
		return nil, envelopeErr("malformed 1609.2 signedData")
	}
	// Canonical OER uses a short length below 128, then a count of length octets.
	size := uint64(data[0])
	data = data[1:]
	if size >= 128 {
		n := int(size & 0x7f)
		if n == 0 || n > 4 || n > len(data) || data[0] == 0 {
			return nil, envelopeErr("malformed 1609.2 signedData")
		}
		size = 0
		for _, b := range data[:n] {
			size = size<<8 | uint64(b)
		}
		data = data[n:]
		if size < 128 {
			return nil, envelopeErr("malformed 1609.2 signedData")
		}
	}
	if size == 0 || size >= uint64(len(data)) { // signedData continues after the frame
		return nil, envelopeErr("malformed 1609.2 signedData")
	}
	return data[:size], nil
}
