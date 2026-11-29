package io.descoped.rawdata.provider.s3;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class S3XmlTest {

    private static byte[] bytes(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    @Test
    void anS3ErrorAndAnStsError() {
        S3Xml.Error s3 = S3Xml.error(bytes("<?xml version=\"1.0\"?><Error><Code>NoSuchBucket</Code><Message>gone</Message>"
                + "<RequestId>r1</RequestId></Error>"));
        assertEquals(new S3Xml.Error("NoSuchBucket", "gone", "r1"), s3);
        S3Xml.Error sts = S3Xml.error(bytes("<ErrorResponse xmlns=\"https://sts.amazonaws.com/doc/2011-06-15/\"><Error>"
                + "<Type>Sender</Type><Code>AccessDenied</Code><Message>no</Message></Error><RequestId>r2</RequestId>"
                + "</ErrorResponse>"));
        assertEquals(new S3Xml.Error("AccessDenied", "no", "r2"), sts);
    }

    @Test
    void anEmptyOrUnreadableBodyIsAnErrorWithoutACode() {
        assertEquals("", S3Xml.error(new byte[0]).code());
        S3Xml.Error text = S3Xml.error(bytes("Service Unavailable"));
        assertEquals("", text.code());
        assertEquals("Service Unavailable", text.message());
    }

    @Test
    void aDocumentTypeIsRefusedSoNoEntityIsExpanded() {
        String entity = "<?xml version=\"1.0\"?><!DOCTYPE r [<!ENTITY x SYSTEM \"file:///etc/passwd\">]>"
                + "<ListBucketResult><Contents><Key>&x;</Key></Contents></ListBucketResult>";
        assertThrows(IOException.class, () -> S3Xml.listPage(bytes(entity)));
        assertEquals("", S3Xml.error(bytes(entity.replace("ListBucketResult", "Error"))).code());
    }

    @Test
    void aListingPageDecodesItsKeys() throws IOException {
        S3Xml.ListPage page = S3Xml.listPage(bytes("<ListBucketResult xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<IsTruncated>true</IsTruncated><NextContinuationToken>t+2</NextContinuationToken>"
                + "<Contents><Key>a/b%20c</Key></Contents><Contents><Key>a/%C3%A6+x</Key></Contents>"
                + "<CommonPrefixes><Prefix>a/d/</Prefix></CommonPrefixes></ListBucketResult>"));
        assertEquals(List.of("a/b c", "a/æ x"), page.keys());
        assertEquals("t+2", page.nextToken());
        S3Xml.ListPage last = S3Xml.listPage(bytes("<ListBucketResult><IsTruncated>false</IsTruncated></ListBucketResult>"));
        assertTrue(last.keys().isEmpty());
        assertNull(last.nextToken());
        assertThrows(IOException.class, () -> S3Xml.listPage(bytes("<ListBucketResult><IsTruncated>true</IsTruncated></ListBucketResult>")));
        assertThrows(IOException.class, () -> S3Xml.listPage(bytes("<Other/>")));
    }

    @Test
    void stsCredentials() throws IOException {
        S3Xml.StsCredentials credentials = S3Xml.stsCredentials(bytes("<AssumeRoleWithWebIdentityResponse><AssumeRoleWithWebIdentityResult>"
                + "<Credentials><AccessKeyId>ASIA1</AccessKeyId><SecretAccessKey>s</SecretAccessKey><SessionToken>t</SessionToken>"
                + "<Expiration>2026-11-29T13:00:00Z</Expiration></Credentials></AssumeRoleWithWebIdentityResult>"
                + "</AssumeRoleWithWebIdentityResponse>"));
        assertEquals("ASIA1", credentials.accessKeyId());
        assertEquals("2026-11-29T13:00:00Z", credentials.expiration());
        assertFalse(credentials.toString().contains("SecretAccessKey") || credentials.toString().contains("=s,"));
        assertThrows(IOException.class, () -> S3Xml.stsCredentials(bytes("<AssumeRoleResponse/>")));
        assertThrows(IOException.class, () -> S3Xml.stsCredentials(bytes("<R><Credentials><AccessKeyId>a</AccessKeyId></Credentials></R>")));
    }
}
