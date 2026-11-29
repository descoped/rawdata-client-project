package io.descoped.rawdata.provider.s3;

import io.descoped.rawdata.provider.s3.test.S3Mock;

import java.util.HashMap;
import java.util.Map;

/**
 * Stores and clients of S3Mock, made as the provider makes them.
 */
final class S3Stores {

    private S3Stores() {
    }

    /**
     * A client of a bucket in S3Mock, through the provider's own set-up.
     *
     * @param bucket the bucket
     * @return the client
     */
    static S3Client mockClient(String bucket) {
        return mockClient(bucket, Map.of());
    }

    /**
     * A client of a bucket in S3Mock, with more configuration.
     *
     * @param bucket the bucket
     * @param more   more keys, or changed ones
     * @return the client
     */
    static S3Client mockClient(String bucket, Map<String, String> more) {
        Map<String, String> configuration = new HashMap<>();
        configuration.put(S3RawdataClientInitializer.BUCKET, bucket);
        configuration.put(S3RawdataClientInitializer.REGION, "us-east-1");
        configuration.put(S3RawdataClientInitializer.ENDPOINT, S3Mock.endpoint());
        configuration.put(S3RawdataClientInitializer.PATH_STYLE, "true");
        configuration.put(S3RawdataClientInitializer.CREDENTIALS, "static");
        configuration.put(S3RawdataClientInitializer.ACCESS_KEY_ID, "test");
        configuration.put(S3RawdataClientInitializer.SECRET_ACCESS_KEY, "test");
        configuration.put("retry.max-seconds", "1");
        configuration.putAll(more);
        return S3RawdataClientInitializer.client(configuration, AwsEnvironment.system(), null);
    }

    /**
     * A store of a bucket in S3Mock.
     *
     * @param bucket the bucket
     * @param prefix the folder of the topics
     * @return the store
     */
    static S3AvroStore mock(String bucket, String prefix) {
        return new S3AvroStore(mockClient(bucket), prefix);
    }
}
