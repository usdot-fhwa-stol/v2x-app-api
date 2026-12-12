# Mochi MQTT (patched copy)

This directory is a copy of [Mochi MQTT](https://github.com/mochi-mqtt/server)
`v2.7.9` (commit `5b7f94bde4072edf6db62b69345f9454cae4936f`), released under the MIT
license in [`LICENSE.md`](LICENSE.md). `mqtt-broker/go.mod` points the module at it
with a `replace` directive.

Left out of the copy: `examples/`, `cmd/`, the upstream `.github/`, `Dockerfile`,
`config.yaml` and the translated READMEs. Everything else is unchanged except for the
patches below. Each patch is kept small so it can be offered upstream; once upstream
has an equivalent, drop the copy and the `replace` line.

## Patches

_None yet._
