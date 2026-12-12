package usdot.v2x.app.api.broker;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.HexFormat;

import org.junit.jupiter.api.Test;

import usdot.v2x.app.api.broker.BrokerCertificates.ParsedCertificate;

class BrokerCertificatesTest {

    static final Clock NOW = Clock.systemUTC();

    static String pem(String name) throws IOException {
        try (InputStream in = BrokerCertificatesTest.class.getResourceAsStream("/broker/" + name)) {
            return new String(in.readAllBytes(), StandardCharsets.US_ASCII);
        }
    }

    @Test
    void parsesAClientCertificate() throws Exception {
        ParsedCertificate c = BrokerCertificates.parseClientCertificate(pem("client.pem"), NOW);
        String expected = HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(c.certificate().getEncoded()));
        assertEquals(expected, c.fingerprintSha256());
        assertEquals("O=Test,CN=obu-1", c.subject());
        assertEquals("CN=Test Broker CA", c.issuer());
        assertTrue(c.pem().startsWith("-----BEGIN CERTIFICATE-----\n"));
        assertTrue(c.notAfter().isAfter(Instant.parse("2100-01-01T00:00:00Z")));
        // re-encoded PEM parses to the same certificate
        assertEquals(c.fingerprintSha256(), BrokerCertificates.parse(c.pem()).fingerprintSha256());
    }

    @Test
    void acceptsPemWithSurroundingText() throws Exception {
        String withText = "subject=CN=obu-1\r\n" + pem("client.pem").replace("\n", "\r\n") + "\r\n";
        assertEquals(BrokerCertificates.parse(pem("client.pem")).fingerprintSha256(),
                BrokerCertificates.parse(withText).fingerprintSha256());
    }

    @Test
    void rejectsExpiredCertificates() throws Exception {
        Clock future = Clock.fixed(Instant.parse("2200-01-01T00:00:00Z"), ZoneOffset.UTC);
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> BrokerCertificates.parseClientCertificate(pem("client.pem"), future));
        assertTrue(e.getMessage().contains("expired"));
    }

    @Test
    void rejectsPrivateKeysChainsAndGarbage() throws Exception {
        String client = pem("client.pem");
        assertThrows(IllegalArgumentException.class, () -> BrokerCertificates.parse(
                client + "-----BEGIN PRIVATE KEY-----\nMII=\n-----END PRIVATE KEY-----\n"));
        assertThrows(IllegalArgumentException.class, () -> BrokerCertificates.parse(client + pem("ca.pem")));
        assertThrows(IllegalArgumentException.class, () -> BrokerCertificates.parse("not a certificate"));
        assertThrows(IllegalArgumentException.class,
                () -> BrokerCertificates.parse("-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n"));
        assertThrows(IllegalArgumentException.class, () -> BrokerCertificates.parse(null));
    }

    @Test
    void caCertificatesMustBeCas() throws Exception {
        ParsedCertificate ca = BrokerCertificates.parseCaCertificate(pem("ca.pem"), NOW);
        assertEquals("CN=Test Broker CA", ca.subject());
        assertThrows(IllegalArgumentException.class,
                () -> BrokerCertificates.parseCaCertificate(pem("client.pem"), NOW));
    }

    @Test
    void normalizesFingerprints() {
        String hex = "AB".repeat(32);
        assertEquals("ab".repeat(32), BrokerCertificates.normalizeFingerprint(hex));
        assertEquals("ab".repeat(32), BrokerCertificates.normalizeFingerprint(String.join(":", hex.split("(?<=\\G..)"))));
        assertThrows(IllegalArgumentException.class, () -> BrokerCertificates.normalizeFingerprint("abc"));
        assertThrows(IllegalArgumentException.class, () -> BrokerCertificates.normalizeFingerprint(null));
    }
}
