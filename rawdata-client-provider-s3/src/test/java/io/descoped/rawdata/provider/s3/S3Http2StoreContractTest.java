package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.tck.avro.AvroStoreContractTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/**
 * The store contract over HTTP/2, on the provider's {@code http-2} transport with two connections, against SeaweedFS,
 * an S3-compatible store that speaks HTTP/2 over TLS (AWS S3 and S3Mock speak HTTP/1.1 only).
 */
class S3Http2StoreContractTest extends AvroStoreContractTest {

    /** HTTP/2 is refused on Java 17 before 17.0.17 (JDK-8286171), as the provider refuses it. */
    @BeforeAll
    static void http2IsServed() {
        Runtime.Version java = Runtime.version();
        assumeTrue(java.feature() > 17 || java.update() >= 17, "HTTP/2 needs 17.0.17 or later on Java 17");
    }

    @Override
    protected AvroStore createStore() {
        return new S3AvroStore(SeaweedFs.client(SeaweedFs.BUCKET, "http-2"), "store-" + UUID.randomUUID() + "/");
    }

    @Override
    protected AvroStore createMissingStore() {
        return new S3AvroStore(SeaweedFs.client("no-such-bucket", "http-2"), "store/");
    }

    /**
     * SeaweedFS, as S3Mock, checks {@code If-None-Match: *} and writes without making the two atomic, so two racing
     * puts can both succeed there (seen with 4.55); real S3 applies the precondition atomically. The other writes
     * and the refusal of a taken number (412) are checked over HTTP/2 all the same.
     */
    @Override
    protected boolean backendCreatesAtomically() {
        return false;
    }

    /**
     * The store answers in HTTP/2 to a client that asks for it, so the contract above ran over it.
     *
     * @throws IOException          if the request fails
     * @throws InterruptedException if interrupted
     */
    @Test
    void theStoreAnswersInHttp2() throws IOException, InterruptedException {
        HttpClient client = SeaweedFs.http(HttpClient.Version.HTTP_2).build();
        HttpResponse<Void> response = client.send(HttpRequest.newBuilder(URI.create(SeaweedFs.endpoint() + "/")).build(),
                HttpResponse.BodyHandlers.discarding());
        assertEquals(HttpClient.Version.HTTP_2, response.version());
    }
}
