package io.descoped.rawdata.provider.s3;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Where AWS settings outside the provider's configuration come from: environment variables, system properties and the
 * user's home folder, as the AWS SDKs read them. The tests give their own.
 *
 * @param variables  an environment variable by name, or null
 * @param properties a system property by name, or null
 * @param home       the user's home folder
 */
record AwsEnvironment(UnaryOperator<String> variables, UnaryOperator<String> properties, Path home) {

    AwsEnvironment {
        Objects.requireNonNull(variables, "variables");
        Objects.requireNonNull(properties, "properties");
        Objects.requireNonNull(home, "home");
    }

    /**
     * The process's own environment.
     *
     * @return the environment
     */
    static AwsEnvironment system() {
        return new AwsEnvironment(System::getenv, System::getProperty, home(System::getenv, System::getProperty));
    }

    /**
     * The user's home folder as the AWS SDKs find it: {@code HOME}, then on Windows {@code USERPROFILE} and
     * {@code HOMEDRIVE} with {@code HOMEPATH}, then the JVM's {@code user.home}. Under {@code sudo} or in a container
     * that sets {@code HOME}, the shared files and the SSO cache are then the same ones the CLI uses.
     *
     * @param variables  the environment variables
     * @param properties the system properties
     * @return the home folder
     */
    static Path home(UnaryOperator<String> variables, UnaryOperator<String> properties) {
        String home = variables.apply("HOME");
        if (home != null && !home.isBlank()) {
            try {
                return Path.of(home);
            } catch (InvalidPathException e) {
                // not a path on this platform: the next source
            }
        }
        String os = properties.apply("os.name");
        if (os != null && os.toLowerCase(Locale.ROOT).startsWith("windows")) {
            String profile = variables.apply("USERPROFILE");
            if (profile != null && !profile.isBlank()) {
                return Path.of(profile);
            }
            String drive = variables.apply("HOMEDRIVE");
            String path = variables.apply("HOMEPATH");
            if (drive != null && !drive.isBlank() && path != null && !path.isBlank()) {
                return Path.of(drive + path);
            }
        }
        return Path.of(properties.apply("user.home"));
    }

    /**
     * An environment variable, if it is set and not blank.
     *
     * @param name the name
     * @return the value
     */
    Optional<String> variable(String name) {
        return nonBlank(variables.apply(name));
    }

    /**
     * A system property, if it is set and not blank.
     *
     * @param name the name
     * @return the value
     */
    Optional<String> property(String name) {
        return nonBlank(properties.apply(name));
    }

    /**
     * The profile to use: {@code aws.profile}, else {@code AWS_PROFILE}, else {@code default}.
     *
     * @return the profile's name
     */
    String profileName() {
        return property("aws.profile").or(() -> variable("AWS_PROFILE")).orElse("default");
    }

    /**
     * The shared credentials file: {@code AWS_SHARED_CREDENTIALS_FILE}, else {@code ~/.aws/credentials}.
     *
     * @return the path
     */
    Path credentialsFile() {
        return variable("AWS_SHARED_CREDENTIALS_FILE").map(this::path).orElse(home.resolve(".aws").resolve("credentials"));
    }

    /**
     * The shared config file: {@code AWS_CONFIG_FILE}, else {@code ~/.aws/config}.
     *
     * @return the path
     */
    Path configFile() {
        return variable("AWS_CONFIG_FILE").map(this::path).orElse(home.resolve(".aws").resolve("config"));
    }

    /**
     * Whether the EC2 instance metadata service may be asked ({@code AWS_EC2_METADATA_DISABLED} or
     * {@code aws.disableEc2Metadata} not {@code true}).
     *
     * @return true unless disabled
     */
    boolean instanceMetadataEnabled() {
        return !"true".equalsIgnoreCase(property("aws.disableEc2Metadata").or(() -> variable("AWS_EC2_METADATA_DISABLED"))
                .orElse("false"));
    }

    /**
     * A path as the AWS SDKs read one: a leading {@code ~} is the home folder.
     *
     * @param value the path
     * @return the path
     */
    Path path(String value) {
        if (value.equals("~")) {
            return home;
        }
        if (value.startsWith("~/") || value.startsWith("~\\")) {
            return home.resolve(value.substring(2));
        }
        return Path.of(value);
    }

    private static Optional<String> nonBlank(String value) {
        return value == null || value.isBlank() ? Optional.empty() : Optional.of(value.strip());
    }
}
