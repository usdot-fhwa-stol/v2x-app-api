package com.neaera.cvmec.kafkaproducer.models;

import java.time.Instant;
import lombok.AllArgsConstructor;
import lombok.Data;
import lombok.Getter;
import lombok.NoArgsConstructor;
import lombok.Setter;

@Data
@Getter
@Setter
@NoArgsConstructor
@AllArgsConstructor
public class GeoHashRoutedMsg {
    private byte[] msgBytes;
    private String geohash;
    /** Whether jpo-mec-deposit should publish this as an MQTT retained message. */
    private boolean retain;
    /** End time of the deployment, for the MQTT 5 message expiry; {@code null} for none. */
    private Instant expiresAt;
    private long mapDeploymentId;

    public GeoHashRoutedMsg(byte[] msgBytes, String geohash, boolean retain, Instant expiresAt) {
        this(msgBytes, geohash, retain, expiresAt, 0L);
    }

    /**
     * Constructor to create from hex payload string
     */
    public GeoHashRoutedMsg(String hexPayload, String geohash) {
        this.msgBytes = hexToBytes(hexPayload);
        this.geohash = geohash;
    }

    /**
     * Creates a message from a hex payload with its retain flag and end time.
     *
     * @param hexPayload the payload as hex
     * @param geohash    the geohash it is routed to
     * @param retain     whether it is published as a retained message
     * @param expiresAt  the deployment's end time, or {@code null}
     */
    public GeoHashRoutedMsg(String hexPayload, String geohash, boolean retain, Instant expiresAt) {
        this(hexPayload, geohash);
        this.retain = retain;
        this.expiresAt = expiresAt;
    }

    /**
     * Creates the message that clears a removed retained message: the same
     * payload and geohash (jpo-mec-deposit derives the topic from them), with
     * an end time already passed, which jpo-mec-deposit treats as "clear
     * only": no live publish, and an empty retained publish to that topic.
     *
     * @param removed the retained message that was removed
     * @return the clear message
     */
    public static GeoHashRoutedMsg retainedClear(GeoHashRoutedMsg removed) {
        return new GeoHashRoutedMsg(removed.getMsgBytes(), removed.getGeohash(), true, Instant.EPOCH,
                removed.getMapDeploymentId());
    }

    /**
     * Set the message bytes from hex string
     */
    public void setMsgBytes(String hexPayload) {
        this.msgBytes = hexToBytes(hexPayload);
    }

    /**
     * Convert hex string to byte array
     */
    private byte[] hexToBytes(String hex) {
        if (hex == null || hex.isEmpty()) {
            return new byte[0];
        }

        // Remove any spaces or special characters
        hex = hex.replaceAll("[^0-9A-Fa-f]", "");

        if (hex.length() % 2 != 0) {
            hex = "0" + hex; // Pad with leading zero if odd length
        }

        byte[] bytes = new byte[hex.length() / 2];
        for (int i = 0; i < hex.length(); i += 2) {
            bytes[i / 2] = (byte) Integer.parseInt(hex.substring(i, i + 2), 16);
        }
        return bytes;
    }
}
