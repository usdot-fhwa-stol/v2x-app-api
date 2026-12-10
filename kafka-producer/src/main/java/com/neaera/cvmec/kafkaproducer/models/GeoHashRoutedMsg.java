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
    /** End time of the deployment; {@code null} for none. Not sent to Kafka. */
    private Instant expiresAt;

    /**
     * Constructor to create from hex payload string
     */
    public GeoHashRoutedMsg(String hexPayload, String geohash) {
        this.msgBytes = hexToBytes(hexPayload);
        this.geohash = geohash;
    }

    /**
     * Creates a message from a hex payload with its deployment's end time.
     *
     * @param hexPayload the payload as hex
     * @param geohash    the geohash it is routed to
     * @param expiresAt  the deployment's end time, or {@code null}
     */
    public GeoHashRoutedMsg(String hexPayload, String geohash, Instant expiresAt) {
        this(hexPayload, geohash);
        this.expiresAt = expiresAt;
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
