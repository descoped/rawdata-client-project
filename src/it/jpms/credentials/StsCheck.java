import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sts.StsClient;

/**
 * The s3 provider's runtime dependencies give the SDK's credential providers (web identity, assume-role, SSO) an HTTP
 * client: they build their STS client with the one the service loader finds, as this does. Run on the class path of
 * the provider's runtime dependencies only.
 */
public final class StsCheck {

    private StsCheck() {
    }

    public static void main(String[] args) {
        try (StsClient sts = StsClient.builder().region(Region.US_EAST_1)
                .credentialsProvider(AnonymousCredentialsProvider.create()).build()) {
            System.out.println("[classpath] s3 credential providers: an HTTP client for " + sts.serviceName());
        }
    }
}
