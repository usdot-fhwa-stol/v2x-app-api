package usdot.v2x.app.api.broker;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.cert.Certificate;
import java.security.cert.CertificateEncodingException;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.time.Clock;
import java.time.Instant;
import java.util.Base64;
import java.util.Collection;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

import javax.security.auth.x500.X500Principal;

/**
 * Parses and checks the PEM certificates admins give the broker: client
 * certificates pinned to users and CAs trusted to issue them.
 */
public final class BrokerCertificates {

    /** Largest PEM accepted, in characters. */
    static final int MAX_PEM_LENGTH = 64 * 1024;
    private static final int MAX_NAME_LENGTH = 1024;
    private static final int KEY_CERT_SIGN = 5;
    private static final Pattern FINGERPRINT = Pattern.compile("^[0-9a-f]{64}$");

    /** A parsed certificate and the details stored with it. */
    public record ParsedCertificate(
            X509Certificate certificate,
            /** The certificate re-encoded as a single PEM block. */
            String pem,
            String fingerprintSha256,
            String subject,
            String issuer,
            String serialNumber,
            Instant notBefore,
            Instant notAfter) {
    }

    private BrokerCertificates() {
    }

    /**
     * Parses a client certificate. It must be a single X.509 certificate that
     * hasn't expired.
     *
     * @throws IllegalArgumentException when it isn't
     */
    public static ParsedCertificate parseClientCertificate(String pem, Clock clock) {
        ParsedCertificate parsed = parse(pem);
        if (!parsed.notAfter().isAfter(clock.instant())) {
            throw new IllegalArgumentException("certificate expired at " + parsed.notAfter());
        }
        return parsed;
    }

    /**
     * Parses a CA certificate. It must be a single X.509 CA certificate (basic
     * constraints CA:true, and keyCertSign if it has a key usage) that hasn't
     * expired.
     *
     * @throws IllegalArgumentException when it isn't
     */
    public static ParsedCertificate parseCaCertificate(String pem, Clock clock) {
        ParsedCertificate parsed = parseClientCertificate(pem, clock);
        X509Certificate cert = parsed.certificate();
        if (cert.getBasicConstraints() < 0) {
            throw new IllegalArgumentException("certificate is not a CA certificate (basic constraints CA:false)");
        }
        boolean[] keyUsage = cert.getKeyUsage();
        if (keyUsage != null && (keyUsage.length <= KEY_CERT_SIGN || !keyUsage[KEY_CERT_SIGN])) {
            throw new IllegalArgumentException("CA certificate's key usage doesn't allow signing certificates");
        }
        return parsed;
    }

    /**
     * Normalizes a fingerprint given in a URL: lower-case hex, colons allowed.
     *
     * @throws IllegalArgumentException when it isn't a SHA-256 fingerprint
     */
    public static String normalizeFingerprint(String fingerprint) {
        String f = fingerprint == null ? "" : fingerprint.replace(":", "").toLowerCase(Locale.ROOT);
        if (!FINGERPRINT.matcher(f).matches()) {
            throw new IllegalArgumentException("fingerprint must be a SHA-256 fingerprint in hex");
        }
        return f;
    }

    static ParsedCertificate parse(String pem) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalArgumentException("certificatePem is required");
        }
        if (pem.length() > MAX_PEM_LENGTH) {
            throw new IllegalArgumentException("certificatePem is longer than " + MAX_PEM_LENGTH + " characters");
        }
        if (pem.contains("PRIVATE KEY")) {
            throw new IllegalArgumentException("certificatePem contains a private key; send only the certificate");
        }
        if (!pem.contains("-----BEGIN CERTIFICATE-----")) {
            throw new IllegalArgumentException("certificatePem must be a PEM certificate (-----BEGIN CERTIFICATE-----)");
        }
        Collection<? extends Certificate> certs;
        try {
            certs = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(pem.getBytes(StandardCharsets.US_ASCII)));
        } catch (CertificateException e) {
            throw new IllegalArgumentException("certificatePem is not a valid X.509 certificate");
        }
        if (certs.size() != 1) {
            throw new IllegalArgumentException("certificatePem must contain exactly one certificate, found "
                    + certs.size());
        }
        X509Certificate cert = (X509Certificate) certs.iterator().next();
        byte[] der;
        try {
            der = cert.getEncoded();
        } catch (CertificateEncodingException e) {
            throw new IllegalArgumentException("certificatePem is not a valid X.509 certificate");
        }
        String subject = cert.getSubjectX500Principal().getName(X500Principal.RFC2253);
        String issuer = cert.getIssuerX500Principal().getName(X500Principal.RFC2253);
        if (subject.length() > MAX_NAME_LENGTH || issuer.length() > MAX_NAME_LENGTH) {
            throw new IllegalArgumentException("certificate subject or issuer is longer than " + MAX_NAME_LENGTH
                    + " characters");
        }
        return new ParsedCertificate(cert, toPem(der), sha256Hex(der), subject, issuer,
                cert.getSerialNumber().toString(16), cert.getNotBefore().toInstant(),
                cert.getNotAfter().toInstant());
    }

    private static String toPem(byte[] der) {
        return "-----BEGIN CERTIFICATE-----\n"
                + Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII)).encodeToString(der)
                + "\n-----END CERTIFICATE-----\n";
    }

    private static String sha256Hex(byte[] der) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(der));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }
}
