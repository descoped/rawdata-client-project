package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.avro.AvroStore;
import io.descoped.rawdata.provider.s3.test.S3Mock;
import io.descoped.rawdata.tck.avro.AvroStoreContractTest;

class S3StoreContractTest extends AvroStoreContractTest {

    @Override
    protected AvroStore createStore() {
        return new S3AvroStore(S3Clients.mock(), S3Mock.BUCKET, "store/", null, null);
    }

    @Override
    protected AvroStore createMissingStore() {
        return new S3AvroStore(S3Clients.mock(), "no-such-bucket", "store/", null, null);
    }

    /**
     * S3Mock checks {@code If-None-Match: *} and then writes, without a lock around both
     * ({@code ObjectController.putObject}, {@code ObjectService.verifyObjectMatching}, 5.2.3), so two racing puts can
     * both succeed there; real S3 applies the precondition atomically.
     */
    @Override
    protected boolean backendCreatesAtomically() {
        return false;
    }
}
