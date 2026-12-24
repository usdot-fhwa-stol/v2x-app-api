# J2735 clock decoder

The broker needs a MessageFrame and its generation time. The small schema in
`schema/` describes the corresponding UPER fields using the generated 2024
codecs as a reference. It contains no SAE module files. The generated frame
reader checks the outer length and padding. The Go code in `timestamp.go`
uses the same runtime to reach clock fields inside the body.

The files marked as generated come from asn1jvm; their headers name the version.
They are not edited by hand; run `gofmt` after regenerating them.

`timestamp.go` sets the runtime options: unknown extensions are skipped, and a
lower node limit bounds the cost of a payload. Use its `DecodeFrame` instead of
the generated `DecodeFrameUPER`, which rejects unknown extensions.

`timestamp.go` calls the generated `Read<Type>UPER` cursor functions directly so
schema declaration order cannot drift. The broker uses the emitted UPER-only
`asn1go-runtime` module under `third_party/` with the runtime's LICENSE and
NOTICE. Keep the runtime and generator in sync. The broker build itself needs
only Go.
