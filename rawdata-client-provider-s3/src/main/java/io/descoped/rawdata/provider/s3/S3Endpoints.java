package io.descoped.rawdata.provider.s3;

import java.io.IOException;
import java.net.URI;
import java.util.Optional;

/**
 * Where a bucket's requests go, and the region they are signed for.
 */
final class S3Endpoints {

    private S3Endpoints() {
    }

    /**
     * AWS's domain in a region: {@code amazonaws.com.cn} in the China regions, else {@code amazonaws.com}.
     *
     * @param region the region
     * @return the domain
     */
    static String domain(String region) {
        return region.startsWith("cn-") ? "amazonaws.com.cn" : "amazonaws.com";
    }

    /**
     * S3's regional endpoint.
     *
     * @param region the region
     * @return {@code https://s3.<region>.amazonaws.com}
     */
    static URI regional(String region) {
        return URI.create("https://s3." + region + "." + domain(region));
    }

    /**
     * The region, found as the AWS SDKs find it: the configuration's, {@code aws.region}, {@code AWS_REGION}, the
     * profile's {@code region} in the shared config file, then the EC2 instance metadata.
     *
     * @param configured  the configuration's region, or null
     * @param environment where the AWS settings come from
     * @param sources     the credential sources, for the instance metadata
     * @return the region
     * @throws IOException if none is found
     */
    static String region(String configured, AwsEnvironment environment, S3Credentials.Sources sources) throws IOException {
        if (configured != null && !configured.isBlank()) {
            return configured.strip();
        }
        Optional<String> region = environment.property("aws.region").or(() -> environment.variable("AWS_REGION"));
        if (region.isPresent()) {
            return region.get();
        }
        String profile = environment.profileName();
        String fromProfile = AwsProfiles.read(environment).profile(profile).map(p -> p.get("region")).orElse(null);
        if (fromProfile != null && !fromProfile.isBlank()) {
            return fromProfile;
        }
        if (!environment.instanceMetadataEnabled()) {
            throw new IOException("No region: not in the configuration, aws.region, AWS_REGION or profile '" + profile
                    + "', and the EC2 instance metadata is disabled");
        }
        try {
            return sources.instanceRegion();
        } catch (IOException e) {
            throw new IOException("No region: not in the configuration, aws.region, AWS_REGION or profile '" + profile
                    + "', and the EC2 instance metadata did not answer (" + e.getMessage() + ")", e);
        }
    }
}
