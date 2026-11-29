package io.descoped.rawdata.provider.s3;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.TreeMap;

/**
 * AWS Signature Version 4, sent in the {@code Authorization} header: for Amazon S3, and for STS when the credentials
 * assume a role.
 * <p>
 * S3's form of it, which STS's requests ({@code POST /}) also meet: the path is used as sent, each segment encoded once (the caller builds the URI with
 * {@link #encode}), and never normalised; the query is sorted by name and value and encoded as RFC 3986 asks. The
 * payload's hash is given by the caller: {@link #UNSIGNED_PAYLOAD} over HTTPS, where the body's integrity is the
 * checksum header's job, or the body's SHA-256.
 * <p>
 * The signed headers are {@code host}, the {@code x-amz-*} headers the signer adds, and every header the caller passes,
 * which must be sent exactly as given.
 */
final class S3Signer {

    /** The payload hash of a body that is not signed, which S3 accepts over HTTPS. */
    static final String UNSIGNED_PAYLOAD = "UNSIGNED-PAYLOAD";

    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final String TERMINATOR = "aws4_request";
    private static final String HMAC = "HmacSHA256";
    private static final DateTimeFormatter DATE_TIME = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC);
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
    private static final HexFormat HEX = HexFormat.of();

    /**
     * The credentials a request is signed with; {@code toString} never shows the secret.
     *
     * @param accessKeyId     the access key id
     * @param secretAccessKey the secret access key
     * @param sessionToken    the session token of temporary credentials, or null
     */
    record Credentials(String accessKeyId, String secretAccessKey, String sessionToken) {
        Credentials {
            Objects.requireNonNull(accessKeyId, "accessKeyId");
            Objects.requireNonNull(secretAccessKey, "secretAccessKey");
        }

        @Override
        public String toString() {
            return "Credentials{accessKeyId=" + accessKeyId + ", temporary=" + (sessionToken != null) + '}';
        }
    }

    private final String region;
    private final String service;

    /**
     * Creates a signer for S3 in a region.
     *
     * @param region the bucket's region, such as {@code eu-north-1}
     */
    S3Signer(String region) {
        this(region, "s3");
    }

    /**
     * Creates a signer for a service in a region.
     *
     * @param region  the region
     * @param service the service's signing name, {@code s3} or {@code sts}
     */
    S3Signer(String region, String service) {
        this.region = Objects.requireNonNull(region, "region");
        this.service = Objects.requireNonNull(service, "service");
    }

    /**
     * Signs a request: returns the headers to send besides the caller's own, {@code x-amz-date},
     * {@code x-amz-content-sha256}, {@code x-amz-security-token} for temporary credentials, and {@code Authorization}.
     *
     * @param method      the HTTP method
     * @param uri         the request's URI, its path and query already encoded as they are sent
     * @param headers     the caller's headers to sign and send, by lower-case name; not {@code host}, which comes from
     *                    the URI as the HTTP client sends it
     * @param payloadHash {@link #UNSIGNED_PAYLOAD} or the body's SHA-256 in lower-case hex
     * @param credentials the credentials
     * @param now         the signing time
     * @return the headers to add, in the order they were made
     */
    Map<String, String> sign(String method, URI uri, Map<String, String> headers, String payloadHash,
                             Credentials credentials, Instant now) {
        String dateTime = DATE_TIME.format(now);
        String date = DATE.format(now);
        Map<String, String> added = new LinkedHashMap<>();
        added.put("x-amz-date", dateTime);
        added.put("x-amz-content-sha256", payloadHash);
        if (credentials.sessionToken() != null) {
            added.put("x-amz-security-token", credentials.sessionToken());
        }

        TreeMap<String, String> signed = new TreeMap<>();
        signed.put("host", host(uri));
        headers.forEach((name, value) -> signed.put(name.toLowerCase(Locale.ROOT), canonicalValue(value)));
        signed.putAll(added);
        StringBuilder canonicalHeaders = new StringBuilder();
        signed.forEach((name, value) -> canonicalHeaders.append(name).append(':').append(value).append('\n'));
        String signedHeaders = String.join(";", signed.keySet());

        String path = uri.getRawPath() == null || uri.getRawPath().isEmpty() ? "/" : uri.getRawPath();
        String canonicalRequest = method + '\n' + path + '\n' + canonicalQuery(uri.getRawQuery()) + '\n'
                + canonicalHeaders + '\n' + signedHeaders + '\n' + payloadHash;
        String scope = date + '/' + region + '/' + service + '/' + TERMINATOR;
        String stringToSign = ALGORITHM + '\n' + dateTime + '\n' + scope + '\n' + sha256Hex(canonicalRequest);

        byte[] key = hmac(("AWS4" + credentials.secretAccessKey()).getBytes(StandardCharsets.UTF_8), date);
        key = hmac(key, region);
        key = hmac(key, service);
        key = hmac(key, TERMINATOR);
        String signature = HEX.formatHex(hmac(key, stringToSign));
        added.put("Authorization", ALGORITHM + " Credential=" + credentials.accessKeyId() + '/' + scope
                + ", SignedHeaders=" + signedHeaders + ", Signature=" + signature);
        return added;
    }

    /**
     * The {@code Host} header the JDK's clients send for a URI: the host, and the port only if the URI gives one other
     * than its scheme's default (443 for https, 80 for http), which they leave out.
     */
    static String host(URI uri) {
        int port = uri.getPort();
        boolean standard = port == -1 || port == 443 && "https".equalsIgnoreCase(uri.getScheme())
                || port == 80 && "http".equalsIgnoreCase(uri.getScheme());
        return standard ? uri.getHost() : uri.getHost() + ':' + port;
    }

    /**
     * A header's value as SigV4 canonicalises it: trimmed, and each run of spaces inside it made one.
     */
    static String canonicalValue(String value) {
        String trimmed = value.strip();
        StringBuilder folded = new StringBuilder(trimmed.length());
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            if (c != ' ' || trimmed.charAt(i - 1) != ' ') {
                folded.append(c);
            }
        }
        return folded.toString();
    }

    /**
     * Percent-encodes a value as SigV4 asks: everything but the unreserved characters of RFC 3986, byte by byte in
     * UTF-8, with upper-case hex.
     *
     * @param value     the value
     * @param keepSlash whether {@code /} stays as it is, as in an object key's path
     * @return the encoded value
     */
    static String encode(String value, boolean keepSlash) {
        StringBuilder encoded = new StringBuilder(value.length());
        for (byte b : value.getBytes(StandardCharsets.UTF_8)) {
            char c = (char) (b & 0xff);
            if (c >= 'A' && c <= 'Z' || c >= 'a' && c <= 'z' || c >= '0' && c <= '9'
                    || c == '-' || c == '_' || c == '.' || c == '~' || keepSlash && c == '/') {
                encoded.append(c);
            } else {
                encoded.append('%').append(Character.toUpperCase(Character.forDigit((b >> 4) & 0xf, 16)))
                        .append(Character.toUpperCase(Character.forDigit(b & 0xf, 16)));
            }
        }
        return encoded.toString();
    }

    /**
     * The query, sorted by encoded name and then value; the caller's query is already encoded with {@link #encode}.
     */
    private static String canonicalQuery(String rawQuery) {
        if (rawQuery == null || rawQuery.isEmpty()) {
            return "";
        }
        List<String[]> pairs = new ArrayList<>();
        for (String pair : rawQuery.split("&")) {
            int equals = pair.indexOf('=');
            pairs.add(equals < 0 ? new String[]{pair, ""} : new String[]{pair.substring(0, equals), pair.substring(equals + 1)});
        }
        pairs.sort((a, b) -> a[0].equals(b[0]) ? a[1].compareTo(b[1]) : a[0].compareTo(b[0]));
        StringJoiner query = new StringJoiner("&");
        for (String[] pair : pairs) {
            query.add(pair[0] + '=' + pair[1]);
        }
        return query.toString();
    }

    /**
     * The SHA-256 of bytes in lower-case hex, for a signed payload.
     *
     * @param bytes the bytes
     * @return the hash
     */
    static String sha256Hex(byte[] bytes) {
        try {
            return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("Every JDK has SHA-256", e);
        }
    }

    private static String sha256Hex(String text) {
        return sha256Hex(text.getBytes(StandardCharsets.UTF_8));
    }

    private static byte[] hmac(byte[] key, String data) {
        try {
            Mac mac = Mac.getInstance(HMAC);
            mac.init(new SecretKeySpec(key, HMAC));
            return mac.doFinal(data.getBytes(StandardCharsets.UTF_8));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Every JDK has HmacSHA256", e);
        }
    }
}
