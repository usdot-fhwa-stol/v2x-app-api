# J2735 clock decoder

The broker needs a MessageFrame and its generation time. The small schema in
`schema/` describes the corresponding UPER fields using the generated 2024
codecs as a reference. It contains no SAE module files. The generated frame
reader checks the outer length and padding. The Go code in `timestamp.go`
uses the same runtime to reach clock fields inside the body.

To regenerate with the Neaera asn1jvm Go target (v2.0.0, worktree revision
`a90f7cc3d`), run from this directory with JDK 21 and the compiler CLI jar:

```sh
out=$(mktemp -d)
java -jar "$ASN1JVM_CLI" -i=schema -o="$out" -p=wire --go --uper --emit-runtime
test ! -s "$out/go-unsupported.txt" || exit 1
cp "$out/go/wire/"*.go .
gofmt -w types.go uper.go
go test .. .
```

The generated reader numbers depend on declaration order. If they change,
update the typed adapters in `timestamp.go` and the matching calls in tests.
The broker uses the emitted `asn1go-runtime` module under `third_party/` with
the runtime's LICENSE and NOTICE. Keep the runtime and generator in sync.
The broker build itself needs only Go.
