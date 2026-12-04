package usdot.v2x.app.api.models.provider;

/**
 * How a provider's MQTT messages are packaged, so the app knows how to build
 * and parse them. Every format carries a UPER-encoded J2735 MessageFrame; they
 * differ in what wraps it. How the bytes are written to the payload (raw or as
 * a hex string) is a separate setting, {@link PayloadEncoding}.
 */
public enum PayloadFormat {
    /** The UPER-encoded MessageFrame on its own, unsigned (AV). */
    UNSIGNED_UPER,
    /** The UPER-encoded MessageFrame inside a signed IEEE 1609.2 message (NMI). */
    IEEE1609_2_SIGNED_UPER,
    /** The unsigned UPER-encoded MessageFrame inside ETX's geo-routed protobuf message (ETX). */
    GEO_ROUTED_PROTO_UNSIGNED_UPER
}
