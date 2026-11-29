package io.descoped.rawdata.provider.s3;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * The profiles of the shared AWS files, {@code ~/.aws/config} and {@code ~/.aws/credentials}, as the AWS SDKs read
 * them: a section {@code [profile name]} (or {@code [default]}) in the config file and {@code [name]} in the
 * credentials file, {@code key = value} lines, comments starting with {@code #} or {@code ;}, and indented
 * sub-properties, which are skipped. A key in the credentials file wins over the same key in the config file. A file
 * that does not exist has no profiles. The config file's {@code [sso-session name]} sections are kept apart, for the
 * profiles that name one.
 */
final class AwsProfiles {

    /** How an {@code [sso-session name]} section is keyed while a file is parsed: no profile's name starts so. */
    private static final String SSO_SESSION = "[sso-session]";

    private final Map<String, Map<String, String>> profiles;
    private final Map<String, Map<String, String>> ssoSessions;

    private AwsProfiles(Map<String, Map<String, String>> profiles, Map<String, Map<String, String>> ssoSessions) {
        this.profiles = profiles;
        this.ssoSessions = ssoSessions;
    }

    /**
     * Reads the files the environment names.
     *
     * @param environment the environment
     * @return the profiles
     * @throws IOException if a file exists but cannot be read
     */
    static AwsProfiles read(AwsEnvironment environment) throws IOException {
        Map<String, Map<String, String>> config = parse(lines(environment.configFile()), true);
        Map<String, Map<String, String>> ssoSessions = new HashMap<>();
        config.keySet().removeIf(name -> {
            if (name.startsWith(SSO_SESSION)) {
                ssoSessions.put(name.substring(SSO_SESSION.length()), config.get(name));
                return true;
            }
            return false;
        });
        Map<String, Map<String, String>> profiles = new HashMap<>();
        merge(profiles, config);
        merge(profiles, parse(lines(environment.credentialsFile()), false));
        return new AwsProfiles(profiles, ssoSessions);
    }

    /**
     * A profile's properties, keys in lower case.
     *
     * @param name the profile's name
     * @return the properties, if the profile exists
     */
    Optional<Map<String, String>> profile(String name) {
        return Optional.ofNullable(profiles.get(name)).map(Map::copyOf);
    }

    /**
     * An {@code [sso-session name]} section's properties, keys in lower case.
     *
     * @param name the session's name
     * @return the properties, if the config file has the section
     */
    Optional<Map<String, String>> ssoSession(String name) {
        return Optional.ofNullable(ssoSessions.get(name)).map(Map::copyOf);
    }

    private static List<String> lines(Path file) throws IOException {
        try {
            return Files.readAllLines(file, StandardCharsets.UTF_8);
        } catch (NoSuchFileException e) {
            return List.of();
        }
    }

    private static void merge(Map<String, Map<String, String>> into, Map<String, Map<String, String>> from) {
        from.forEach((name, properties) -> into.computeIfAbsent(name, n -> new LinkedHashMap<>()).putAll(properties));
    }

    /**
     * The profiles of one file.
     *
     * @param lines  the file's lines
     * @param config true for the config file, whose sections are {@code [profile name]} and {@code [default]}
     */
    static Map<String, Map<String, String>> parse(List<String> lines, boolean config) {
        Map<String, Map<String, String>> profiles = new HashMap<>();
        Map<String, String> current = null;
        for (String raw : lines) {
            String line = raw.strip();
            if (line.startsWith("[")) {
                String name = section(line, config);
                current = name == null ? null : profiles.computeIfAbsent(name, n -> new LinkedHashMap<>());
            } else if (current != null && !raw.isEmpty() && !Character.isWhitespace(raw.charAt(0))) { // not a sub-property, such as s3's
                property(line, current);
            }
        }
        return profiles;
    }

    /**
     * Adds a property line to a profile; a comment, an empty line or a line that is not a property adds nothing.
     */
    private static void property(String line, Map<String, String> profile) {
        int equals = line.indexOf('=');
        if (!line.startsWith("#") && !line.startsWith(";") && equals > 0) {
            String key = line.substring(0, equals).strip().toLowerCase(Locale.ROOT);
            profile.put(key, withoutComment(line.substring(equals + 1)).strip());
        }
    }

    /**
     * The profile a section header names; in the config file an {@code [sso-session x]} section as {@code x} after
     * {@link #SSO_SESSION}; null for another section ({@code [services x]}) or a malformed header.
     */
    private static String section(String line, boolean config) {
        int end = line.indexOf(']');
        if (end < 0) {
            return null;
        }
        String name = line.substring(1, end).strip();
        if (!config) {
            return name.isEmpty() ? null : name;
        }
        if (name.equals("default")) {
            return name;
        }
        if (name.startsWith("sso-session ") || name.startsWith("sso-session\t")) {
            String session = name.substring("sso-session".length()).strip();
            return session.isEmpty() ? null : SSO_SESSION + session;
        }
        if (name.startsWith("profile ") || name.startsWith("profile\t")) {
            String profile = name.substring("profile".length()).strip();
            return profile.isEmpty() ? null : profile;
        }
        return null;
    }

    /**
     * A value without a comment that follows it after whitespace, as the AWS CLI reads one.
     */
    private static String withoutComment(String value) {
        for (int i = 1; i < value.length(); i++) {
            char c = value.charAt(i);
            if ((c == '#' || c == ';') && Character.isWhitespace(value.charAt(i - 1))) {
                return value.substring(0, i);
            }
        }
        return value;
    }
}
