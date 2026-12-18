# J2735 clock decoder

The broker needs a MessageFrame and its generation time. The small schema in
`schema/` describes the corresponding UPER fields using the generated 2024
codecs as a reference. It contains no SAE module files. The generated frame
reader checks the outer length and padding. The Go code in `timestamp.go`
uses the same runtime to reach clock fields inside the body.

The Python 3 normalization step gives generated readers idiomatic Go names, shares repeated constraints and simplifies runtime helpers. Run it once on fresh generator output.

To regenerate with the Neaera asn1jvm Go target (v2.0.0, worktree revision
`a90f7cc3d`), run from this directory with JDK 21 and the compiler CLI jar:

```sh
out=$(mktemp -d)
java -jar "$ASN1JVM_CLI" -i=schema -o="$out" -p=wire --go --uper --emit-runtime --decode-only
test ! -s "$out/go-unsupported.txt" || exit 1
cp "$out/go/wire/"*.go .
cp "$out/asn1go-runtime/"{go.mod,LICENSE,uper.go,values.go} ../../../third_party/asn1go-runtime/
python3 normalize.py
gofmt -w types.go uper.go ../../../third_party/asn1go-runtime/*.go
go test .. .
```

`timestamp.go` calls the generated `Read<Type>UPER` cursor functions directly so
schema declaration order cannot drift. The broker uses the emitted UPER-only
`asn1go-runtime` module under `third_party/` with the runtime's LICENSE and
NOTICE. Keep the runtime and generator in sync. The broker build itself needs
only Go.
