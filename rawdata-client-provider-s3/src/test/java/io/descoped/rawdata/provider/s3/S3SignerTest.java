package io.descoped.rawdata.provider.s3;

import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4FamilyHttpSigner;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.HttpSigner;
import software.amazon.awssdk.http.auth.spi.signer.SignedRequest;
import software.amazon.awssdk.identity.spi.AwsSessionCredentialsIdentity;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * SigV4 for S3: AWS's own examples from the S3 API reference ("Signature Calculations for the Authorization Header"),
 * and the SDK's signer on the requests the provider sends.
 */
class S3SignerTest {

    private static final S3Signer.Credentials EXAMPLE = new S3Signer.Credentials("AKIAIOSFODNN7EXAMPLE",
            "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY", null);
    private static final Instant EXAMPLE_TIME = Instant.parse("2013-05-24T00:00:00Z");
    private static final String EMPTY_SHA256 = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";

    private static String signature(Map<String, String> added) {
        String authorization = added.get("Authorization");
        return authorization.substring(authorization.indexOf("Signature=") + "Signature=".length());
    }

    @Test
    void awsExampleGetObject() {
        Map<String, String> added = new S3Signer("us-east-1").sign("GET",
                URI.create("https://examplebucket.s3.amazonaws.com/test.txt"), Map.of("range", "bytes=0-9"),
                EMPTY_SHA256, EXAMPLE, EXAMPLE_TIME);
        assertEquals("AWS4-HMAC-SHA256 Credential=AKIAIOSFODNN7EXAMPLE/20130524/us-east-1/s3/aws4_request, "
                        + "SignedHeaders=host;range;x-amz-content-sha256;x-amz-date, "
                        + "Signature=f0e8bdb87c964420e857bd35b5d6ed310bd44f0170aba48dd91039c6036bdb41",
                added.get("Authorization"));
        assertEquals("20130524T000000Z", added.get("x-amz-date"));
        assertFalse(added.containsKey("x-amz-security-token"));
    }

    @Test
    void awsExamplePutObject() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("date", "Fri, 24 May 2013 00:00:00 GMT");
        headers.put("x-amz-storage-class", "REDUCED_REDUNDANCY");
        byte[] body = "Welcome to Amazon S3.".getBytes(java.nio.charset.StandardCharsets.UTF_8);
        String payloadHash = S3Signer.sha256Hex(body);
        assertEquals("44ce7dd67c959e0d3524ffac1771dfbba87d2b6b4b4e99e42034a8b803f8b072", payloadHash);
        Map<String, String> added = new S3Signer("us-east-1").sign("PUT",
                URI.create("https://examplebucket.s3.amazonaws.com/" + S3Signer.encode("test$file.text", true)),
                headers, payloadHash, EXAMPLE, EXAMPLE_TIME);
        assertEquals("98ad721746da40c64f1a55b78f14c238d841ea1380cd77a1b5971af0ece108bd", signature(added));
    }

    @Test
    void awsExampleGetBucketLifecycle() {
        Map<String, String> added = new S3Signer("us-east-1").sign("GET",
                URI.create("https://examplebucket.s3.amazonaws.com/?lifecycle"), Map.of(), EMPTY_SHA256, EXAMPLE,
                EXAMPLE_TIME);
        assertEquals("fea454ca298b7da1c68078a5d1bdbfbbe0d65c699e0f91ac7a200a0136783543", signature(added));
    }

    @Test
    void awsExampleListObjects() {
        Map<String, String> added = new S3Signer("us-east-1").sign("GET",
                URI.create("https://examplebucket.s3.amazonaws.com/?max-keys=2&prefix=J"), Map.of(), EMPTY_SHA256,
                EXAMPLE, EXAMPLE_TIME);
        assertEquals("34b48302e7b5fa45bde8084f4b7868a86f0a534bc59db6670ed5711ef69dc6f7", signature(added));
    }

    /**
     * A segment put as the provider sends it, with temporary credentials and a key that needs encoding, signed the
     * same by the SDK's signer.
     */
    @Test
    void aSegmentPutIsSignedAsTheSdkSignsIt() {
        S3Signer.Credentials credentials = new S3Signer.Credentials("ASIAEXAMPLEKEYID", "secret/with+chars=",
                "session-token-value");
        Instant now = Instant.parse("2026-11-29T12:34:56Z");
        String key = "rawdata/topic æ$+=/segments/0000000000000000007.avro";
        URI uri = URI.create("https://bucket-name.s3.eu-north-1.amazonaws.com/" + S3Signer.encode(key, true));
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("content-type", "avro/binary");
        headers.put("if-none-match", "*");
        headers.put("x-amz-checksum-crc32c", "yZRlqg==");
        Map<String, String> ours = new S3Signer("eu-north-1").sign("PUT", uri, headers, S3Signer.UNSIGNED_PAYLOAD,
                credentials, now);

        SdkHttpRequest.Builder request = SdkHttpRequest.builder().method(SdkHttpMethod.PUT).uri(uri);
        headers.forEach(request::putHeader);
        SignedRequest sdk = AwsV4HttpSigner.create().sign(sign -> sign
                .identity(AwsSessionCredentialsIdentity.create(credentials.accessKeyId(), credentials.secretAccessKey(),
                        credentials.sessionToken()))
                .request(request.build())
                .putProperty(AwsV4HttpSigner.REGION_NAME, "eu-north-1")
                .putProperty(AwsV4FamilyHttpSigner.SERVICE_SIGNING_NAME, "s3")
                .putProperty(AwsV4FamilyHttpSigner.DOUBLE_URL_ENCODE, false)
                .putProperty(AwsV4FamilyHttpSigner.NORMALIZE_PATH, false)
                .putProperty(AwsV4FamilyHttpSigner.PAYLOAD_SIGNING_ENABLED, false)
                .putProperty(HttpSigner.SIGNING_CLOCK, Clock.fixed(now, ZoneOffset.UTC)));

        assertEquals(sdk.request().firstMatchingHeader("Authorization").orElseThrow(), ours.get("Authorization"));
        assertEquals(sdk.request().firstMatchingHeader("x-amz-security-token").orElseThrow(), ours.get("x-amz-security-token"));
        assertEquals(sdk.request().firstMatchingHeader("x-amz-content-sha256").orElseThrow(), ours.get("x-amz-content-sha256"));
    }

    @Test
    void encodingKeepsOnlyUnreservedCharactersAndOptionallySlashes() {
        assertEquals("a-b_c.d~e%20f%2Fg", S3Signer.encode("a-b_c.d~e f/g", false));
        assertEquals("a/b%C3%A6%2B%3D", S3Signer.encode("a/bæ+=", true));
    }

    @Test
    void theHostCarriesAPortOnlyWhenTheUriHasOneOtherThanItsSchemesDefault() {
        assertEquals("localhost:9090", S3Signer.host(URI.create("http://localhost:9090/x")));
        assertEquals("s3.amazonaws.com", S3Signer.host(URI.create("https://s3.amazonaws.com/x")));
        assertEquals("s3.amazonaws.com", S3Signer.host(URI.create("https://s3.amazonaws.com:443/x")), "the JDK leaves out a default port");
        assertEquals("localhost", S3Signer.host(URI.create("http://localhost:80/x")));
        assertEquals("localhost:443", S3Signer.host(URI.create("http://localhost:443/x")), "another scheme's default is kept");
    }

    @Test
    void aHeaderValueIsTrimmedAndItsRunsOfSpacesFolded() {
        assertEquals("a b c", S3Signer.canonicalValue("  a   b c "));
        assertEquals("", S3Signer.canonicalValue("   "));
        assertEquals("text/plain; charset=utf-8", S3Signer.canonicalValue("text/plain;  charset=utf-8"));
    }

    @Test
    void credentialsNeverShowTheSecret() {
        String text = new S3Signer.Credentials("AKID", "the-secret", "the-token").toString();
        assertFalse(text.contains("the-secret"));
        assertFalse(text.contains("the-token"));
        assertTrue(text.contains("temporary=true"));
    }
}
