package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.tck.avro.AvroStoreContractTest;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The store contract over HTTP/2, on {@link S3Http} with two connections, against SeaweedFS, an S3-compatible store
 * that speaks HTTP/2 over TLS.
 */
class S3Http2StoreContractTest extends AvroStoreContractTest {

    @Override
    protected AvroStore createStore() {
        return new S3AvroStore(SeaweedFs.client(HttpClient.Version.HTTP_2, 2), SeaweedFs.BUCKET,
                "store-" + UUID.randomUUID() + "/", null, null);
    }

    @Override
    protected AvroStore createMissingStore() {
        return new S3AvroStore(SeaweedFs.client(HttpClient.Version.HTTP_2, 2), "no-such-bucket", "store/", null, null);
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
     * The clients these tests run on reach the store in HTTP/2, so the contract above ran over it.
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
