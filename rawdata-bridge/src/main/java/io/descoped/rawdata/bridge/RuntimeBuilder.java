package io.descoped.rawdata.bridge;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PrintStream;
import java.io.UncheckedIOException;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyPairGenerator;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.crypto.KeyAgreement;
import javax.net.ssl.SSLContext;

/**
 * {@code build-runtime}: a Java runtime for the bridge, cut by {@code jlink} to the JDK modules of the chosen
 * providers, with the bridge's jars for them, in one folder that a host starts as
 * {@code <folder>/bin/java -jar <folder>/bridge/rawdata-bridge.jar}. The folder can be moved: the launcher jar names the
 * other jars relative to itself.
 * <pre>
 * java -jar rawdata-bridge-&lt;version&gt;.jar build-runtime [--providers s3,gcs] [--jdk DIR] [--output DIR] [--target-jmods DIR]
 * </pre>
 * The runtime is linked from the JDK given (by default the one running this), so a project chooses its JDK's vendor,
 * version and security patches. {@code --target-jmods} links for another platform from that platform's JDK's
 * {@code jmods} folder, of the same Java version. A runtime for this platform is checked by starting the bridge on it,
 * and, if its providers need TLS, by {@code check-tls} on it. A build that fails removes the folder it made.
 */
final class RuntimeBuilder {

    /**
     * The JDK module of the elliptic-curve algorithms TLS needs, up to JDK 21; from JDK 22 they are in
     * {@code java.base} and the module is empty, and a JDK that no longer has it links without it.
     */
    static final String EC = "jdk.crypto.ec";
    static final String MEMORY = "memory";
    static final String DISCARD = "discard";

    /**
     * The jars and JDK modules every runtime has: the bridge, the API (with the memory and discard providers) and the
     * Avro engine, which the bridge's {@code Flush} uses, with their libraries.
     */
    static final List<String> BASE_JARS = List.of("rawdata-client-api", "service-provider-api", "jspecify",
            "rawdata-client-provider-avro", "avro", "commons-compress", "commons-io", "commons-lang3", "commons-codec",
            "jackson-core", "jackson-databind", "jackson-annotations", "slf4j-api", "slf4j-simple",
            "slf4j-jdk-platform-logging");
    static final List<String> BASE_MODULES = List.of("java.base", "java.desktop", "java.logging", "java.sql",
            "jdk.unsupported");

    /**
     * The providers a runtime may have beyond the base, with their jars, the JDK modules they need, and whether they
     * need TLS.
     */
    enum Provider {
        FILESYSTEM("filesystem", List.of("rawdata-client-provider-filesystem"), List.of(), false),
        GCS("gcs", List.of("rawdata-client-provider-gcs"), List.of("java.net.http", EC), true),
        S3("s3", List.of("rawdata-client-provider-s3"), List.of("java.net.http", "java.xml", EC), true),
        POSTGRES("postgres", List.of("rawdata-client-provider-postgres", "HikariCP", "postgresql", "checker-qual"),
                List.of("java.naming", "java.management", "java.security.jgss", EC), true);

        final String providerName;
        final List<String> jars;
        final List<String> modules;
        final boolean tls;

        Provider(String providerName, List<String> jars, List<String> modules, boolean tls) {
            this.providerName = providerName;
            this.jars = jars;
            this.modules = modules;
            this.tls = tls;
        }

        static Provider named(String name) {
            for (Provider provider : values()) {
                if (provider.providerName.equals(name)) {
                    return provider;
                }
            }
            throw new UsageException("No provider '" + name + "'; the providers are " + names(EnumSet.allOf(Provider.class)));
        }
    }

    /**
     * The resource of the bridge's runtime dependencies as Maven resolved them, written into the jar at build time:
     * one {@code groupId:artifactId:jar[:classifier]:version:scope} a line, as {@code dependency:list} writes them.
     */
    static final String DEPENDENCY_LIST = "runtime-dependencies.txt";
    static final String LAUNCHER = "bridge/rawdata-bridge.jar";
    static final String PROPERTIES = "rawdata-runtime.properties";
    private static final Pattern DEPENDENCY = Pattern.compile(
            "^\\s*([^:\\s]+):([^:\\s]+):jar(?::([^:\\s]+))?:([^:\\s]+):(compile|runtime)\\b");
    private static final Pattern TIMESTAMPED = Pattern.compile("-\\d{8}\\.\\d{6}-\\d+$");
    private static final String JARS = "bridge/jars/";
    private static final long CHECK_SECONDS = 60;

    /**
     * A command line that is wrong: answered with the usage, exit status 2.
     */
    static final class UsageException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UsageException(String message) {
            super(message);
        }
    }

    /**
     * The options of a build.
     */
    record Options(Path jdk, Set<Provider> providers, Path output, Path targetJmods) {
    }

    private final Path bridgeCode;
    private final Map<String, Path> jarsByArtifact;
    private final PrintStream out;

    /**
     * A builder of the bridge's own code (its jar, or its classes folder in tests) and its dependencies' jars by
     * artifact id.
     */
    RuntimeBuilder(Path bridgeCode, Map<String, Path> jarsByArtifact, PrintStream out) {
        this.bridgeCode = bridgeCode;
        this.jarsByArtifact = jarsByArtifact;
        this.out = out;
    }

    /**
     * Runs {@code build-runtime} from the bridge's jar, with the jars in {@code lib/} beside it.
     *
     * @return the exit status: 0 built, 1 failed, 2 a wrong command line
     */
    static int run(List<String> arguments, PrintStream out, PrintStream err) {
        try {
            Options options = parse(arguments, Path.of(System.getProperty("java.home")));
            if (options == null) {
                out.println(usage());
                return 0;
            }
            Path self = Path.of(RawdataBridge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (!Files.isRegularFile(self)) {
                throw new IllegalStateException("build-runtime runs from the bridge's jar: java -jar rawdata-bridge-<version>.jar build-runtime");
            }
            Map<String, Path> jars = new LinkedHashMap<>();
            runtimeDependencies().forEach((artifact, file) -> jars.put(artifact, self.resolveSibling("lib").resolve(file)));
            new RuntimeBuilder(self, jars, out).build(options);
            return 0;
        } catch (UsageException e) {
            err.println("build-runtime: " + e.getMessage());
            err.println(usage());
            return 2;
        } catch (RuntimeException | IOException | URISyntaxException e) {
            err.println("build-runtime failed: " + e.getMessage());
            return 1;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            err.println("build-runtime interrupted");
            return 1;
        }
    }

    static String usage() {
        return String.join(System.lineSeparator(),
                "Usage: java -jar rawdata-bridge-<version>.jar build-runtime [options]",
                "  --providers LIST     the providers, separated by commas: " + names(EnumSet.allOf(Provider.class))
                        + " (default all; memory and discard are always there)",
                "  --jdk DIR            the JDK to link from, 17 or later (default: the one running this)",
                "  --output DIR         the runtime's folder, which must not exist (default: rawdata-runtime)",
                "  --target-jmods DIR   another platform's JDK's jmods folder, of the same Java version, to link for it",
                "The runtime starts the bridge as: DIR/bin/java -jar DIR/" + LAUNCHER);
    }

    /**
     * The options of a command line; null for {@code --help}.
     */
    static Options parse(List<String> arguments, Path runningJdk) {
        Path jdk = runningJdk;
        Set<Provider> providers = EnumSet.allOf(Provider.class);
        Path output = Path.of("rawdata-runtime");
        Path targetJmods = null;
        for (Iterator<String> words = arguments.iterator(); words.hasNext(); ) {
            String option = words.next();
            if (option.equals("--help") || option.equals("-h")) {
                return null;
            }
            if (!option.startsWith("--")) {
                throw new UsageException("Unknown argument: " + option);
            }
            if (!words.hasNext()) {
                throw new UsageException(option + " needs a value");
            }
            String value = words.next();
            switch (option) {
                case "--jdk":
                    jdk = Path.of(value);
                    break;
                case "--providers":
                    providers = providersOf(value);
                    break;
                case "--output":
                    output = Path.of(value);
                    break;
                case "--target-jmods":
                    targetJmods = Path.of(value);
                    break;
                default:
                    throw new UsageException("Unknown option: " + option);
            }
        }
        return new Options(jdk, providers, output, targetJmods);
    }

    private static Set<Provider> providersOf(String list) {
        Set<Provider> providers = EnumSet.noneOf(Provider.class);
        for (String name : list.split(",")) {
            String trimmed = name.trim().toLowerCase(Locale.ROOT);
            if (trimmed.equals("all")) {
                providers.addAll(EnumSet.allOf(Provider.class));
            } else if (!trimmed.isEmpty() && !trimmed.equals(MEMORY) && !trimmed.equals(DISCARD)) {
                providers.add(Provider.named(trimmed));
            }
        }
        return providers;
    }

    /**
     * The bridge's runtime dependencies from {@link #DEPENDENCY_LIST}: artifact id to the jar's file name in
     * {@code lib/}, named by the base version as {@code copy-dependencies} names them (a timestamped SNAPSHOT as
     * {@code -SNAPSHOT}).
     */
    static Map<String, String> runtimeDependencies() throws IOException {
        try (InputStream listed = RuntimeBuilder.class.getResourceAsStream(DEPENDENCY_LIST)) {
            if (listed == null) {
                throw new IllegalStateException("The bridge has no " + DEPENDENCY_LIST + ": it was not built by Maven");
            }
            return parseDependencies(new String(listed.readAllBytes(), StandardCharsets.UTF_8));
        }
    }

    /**
     * The jars of a {@code dependency:list}, by artifact id.
     */
    static Map<String, String> parseDependencies(String list) {
        Map<String, String> jars = new LinkedHashMap<>();
        for (String line : list.split("\\R")) {
            Matcher dependency = DEPENDENCY.matcher(line);
            if (dependency.find()) {
                String version = TIMESTAMPED.matcher(dependency.group(4)).replaceFirst("-SNAPSHOT");
                String classifier = dependency.group(3) == null ? "" : "-" + dependency.group(3);
                jars.put(dependency.group(2), dependency.group(2) + "-" + version + classifier + ".jar");
            }
        }
        return jars;
    }

    /**
     * Links the runtime, copies the jars, writes the launcher and the properties, and checks it. A build that fails
     * removes the folder it made.
     */
    void build(Options options) throws IOException, InterruptedException {
        Path folder = options.output();
        if (Files.exists(folder)) {
            throw new FileAlreadyExistsException(folder + " exists: remove it, or give --output another folder");
        }
        try {
            link(options);
            List<String> providers = copyJars(options, folder);
            if (options.targetJmods() == null) {
                check(folder, providers, options.providers().stream().anyMatch(provider -> provider.tls));
            } else {
                out.println("Not started: it is for another platform");
            }
            out.println("Built " + folder.toAbsolutePath() + ": " + String.join(", ", providers) + ", "
                    + (size(folder) + 512 * 1024) / (1024 * 1024) + " MB");
        } catch (IOException | InterruptedException | RuntimeException e) {
            delete(folder);
            throw e;
        }
    }

    /**
     * Links the runtime's JDK modules into the output folder with the JDK's jlink.
     */
    private void link(Options options) throws IOException, InterruptedException {
        Path jlink = tool(options.jdk(), "jlink");
        int feature = featureVersion(options.jdk());
        Path jmods = options.targetJmods() != null ? options.targetJmods() : options.jdk().resolve("jmods");
        boolean hasJmods = Files.isRegularFile(jmods.resolve("java.base.jmod"));
        if (options.targetJmods() != null && !hasJmods) {
            throw new IllegalArgumentException(jmods + " is no jmods folder: give --target-jmods the jmods folder of the target platform's JDK");
        }
        if (!hasJmods && feature < 24) {
            throw new IllegalArgumentException(options.jdk() + " has no jmods folder; JDK " + feature
                    + " cannot link without it: install the JDK's jmods, or give --jdk another JDK");
        } // JDK 24 and later may link from their own runtime image (JEP 493)
        Set<String> modules = modulesOf(options.providers());
        if (hasJmods ? !Files.isRegularFile(jmods.resolve(EC + ".jmod")) : feature >= 22) {
            modules.remove(EC); // the elliptic curves are in java.base
        }
        List<String> command = new ArrayList<>(List.of(jlink.toString()));
        if (hasJmods) {
            command.addAll(List.of("--module-path", jmods.toString()));
        }
        command.addAll(List.of("--add-modules", String.join(",", modules), "--strip-debug", "--no-header-files",
                "--no-man-pages", "--compress=" + (feature >= 21 ? "zip-6" : "2"), "--output", options.output().toString()));
        out.println("Linking " + modules.size() + " modules from " + options.jdk() + (options.targetJmods() != null ? " for " + jmods : ""));
        Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
        String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
        int status = process.waitFor();
        if (status != 0) {
            throw new IllegalStateException("jlink failed (" + status + "): " + output);
        }
        if (!output.isEmpty()) {
            out.println(output);
        }
    }

    /**
     * Copies the bridge and the jars of the providers, and writes the launcher and the properties.
     *
     * @return the runtime's providers, sorted
     */
    private List<String> copyJars(Options options, Path folder) throws IOException {
        Files.createDirectories(folder.resolve(JARS));
        List<String> classPath = new ArrayList<>();
        classPath.add(copy(bridgeCode, folder));
        for (String artifact : jarsOf(options.providers())) {
            Path jar = jarsByArtifact.get(artifact);
            if (jar == null || !Files.exists(jar)) {
                throw new IllegalStateException("The bridge's dependency " + artifact + " is missing" + (jar == null ? "" : ": " + jar));
            }
            classPath.add(copy(jar, folder));
        }
        writeLauncher(folder.resolve(LAUNCHER), classPath);
        Set<String> providers = new TreeSet<>(List.of(DISCARD, MEMORY));
        options.providers().forEach(provider -> providers.add(provider.providerName));
        Properties properties = new Properties();
        properties.setProperty("rawdata.bridge.version", RawdataBridge.bridgeVersion());
        properties.setProperty("rawdata.bridge.protocol", String.valueOf(RawdataBridge.PROTOCOL_VERSION));
        properties.setProperty("rawdata.bridge.providers", String.join(",", providers));
        properties.setProperty("rawdata.bridge.launcher", LAUNCHER);
        try (OutputStream file = Files.newOutputStream(folder.resolve(PROPERTIES))) {
            properties.store(file, "rawdata-bridge runtime: start it with bin/java -jar " + LAUNCHER);
        }
        return List.copyOf(providers);
    }

    /**
     * The jars of a runtime with these providers, by artifact id, in class path order.
     */
    static List<String> jarsOf(Set<Provider> providers) {
        Set<String> jars = new LinkedHashSet<>(BASE_JARS);
        providers.forEach(provider -> jars.addAll(provider.jars));
        return List.copyOf(jars);
    }

    /**
     * The JDK modules of a runtime with these providers.
     */
    static Set<String> modulesOf(Set<Provider> providers) {
        Set<String> modules = new TreeSet<>(BASE_MODULES);
        providers.forEach(provider -> modules.addAll(provider.modules));
        return modules;
    }

    private static String names(Set<Provider> providers) {
        return providers.stream().map(provider -> provider.providerName).collect(Collectors.joining(", "));
    }

    /**
     * A tool of a JDK, such as jlink; a JRE has none.
     */
    static Path tool(Path jdk, String name) {
        for (String file : List.of(name, name + ".exe")) {
            Path tool = jdk.resolve("bin").resolve(file);
            if (Files.isExecutable(tool)) {
                return tool;
            }
        }
        throw new IllegalArgumentException(jdk + " has no " + name + " (a JRE, or no Java at all): give --jdk a JDK 17 or later");
    }

    /**
     * A JDK's Java version, from its {@code release} file: 17 for 17.0.17.
     */
    static int featureVersion(Path jdk) throws IOException {
        Path release = jdk.resolve("release");
        if (Files.isRegularFile(release)) {
            Matcher version = Pattern.compile("(?m)^JAVA_VERSION=\"(\\d+)").matcher(Files.readString(release, StandardCharsets.UTF_8));
            if (version.find()) {
                int feature = Integer.parseInt(version.group(1));
                if (feature < 17) {
                    throw new IllegalArgumentException(jdk + " is Java " + feature + ": the bridge needs 17 or later");
                }
                return feature;
            }
        }
        throw new IllegalArgumentException(jdk + " has no release file naming its JAVA_VERSION: give --jdk a JDK 17 or later");
    }

    /**
     * Copies a jar (or, in tests, a classes folder) into the runtime: its class path entry, relative to the launcher.
     */
    private static String copy(Path source, Path folder) throws IOException {
        String name = source.getFileName().toString();
        Path target = folder.resolve(JARS).resolve(name);
        if (Files.isDirectory(source)) {
            try (Stream<Path> files = Files.walk(source)) {
                for (Path file : (Iterable<Path>) files::iterator) {
                    Path copied = target.resolve(source.relativize(file).toString());
                    if (Files.isDirectory(file)) {
                        Files.createDirectories(copied);
                    } else {
                        Files.copy(file, copied);
                    }
                }
            }
            return "jars/" + name + "/";
        }
        Files.copy(source, target);
        return "jars/" + name;
    }

    /**
     * A jar of a manifest only, which names the main class and the jars, relative to itself.
     */
    private static void writeLauncher(Path launcher, List<String> classPath) throws IOException {
        Manifest manifest = new Manifest();
        Attributes main = manifest.getMainAttributes();
        main.put(Attributes.Name.MANIFEST_VERSION, "1.0");
        main.put(Attributes.Name.MAIN_CLASS, RawdataBridge.class.getName());
        main.put(Attributes.Name.CLASS_PATH, String.join(" ", classPath));
        try (OutputStream file = Files.newOutputStream(launcher); JarOutputStream jar = new JarOutputStream(file, manifest)) {
            jar.flush();
        }
    }

    /**
     * Starts the bridge on the runtime, as a host does, and checks that it has the providers; and, for providers that
     * need TLS, runs {@code check-tls} on it. The bridge is killed if it does not answer within
     * {@link #CHECK_SECONDS}, and whatever happens.
     */
    private void check(Path folder, List<String> providers, boolean tls) throws IOException, InterruptedException {
        Path java = tool(folder, "java");
        String launcher = folder.resolve(LAUNCHER).toString();
        Process process = new ProcessBuilder(java.toString(), "-Xmx64m", "-XX:+UseSerialGC", "-jar", launcher)
                .redirectError(ProcessBuilder.Redirect.INHERIT).start();
        CompletableFuture<Void> watchdog = CompletableFuture.runAsync(process::destroyForcibly,
                CompletableFuture.delayedExecutor(CHECK_SECONDS, TimeUnit.SECONDS));
        try {
            List<String> found;
            String version;
            try (BridgeRawdataClient client = new BridgeRawdataClient(new BridgeConnection(process),
                    Map.of(BridgeRawdataClient.PROVIDER, MEMORY))) {
                found = client.providers();
                version = client.bridgeVersion();
            }
            if (!process.waitFor(CHECK_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException("The bridge on the runtime did not exit cleanly");
            }
            if (!new TreeSet<>(found).equals(new TreeSet<>(providers))) {
                throw new IllegalStateException("The bridge on the runtime has the providers " + found + ", not " + providers);
            }
            out.println("Checked: the bridge " + version + " starts on it, with " + String.join(", ", found));
        } catch (RuntimeException e) {
            throw new IllegalStateException("The bridge did not start on the runtime: " + e.getMessage(), e);
        } finally {
            watchdog.cancel(false);
            if (process.isAlive()) {
                process.destroyForcibly();
            }
        }
        if (tls) {
            Process probe = new ProcessBuilder(java.toString(), "-Xmx64m", "-jar", launcher, "check-tls")
                    .redirectErrorStream(true).start();
            String printed = new String(probe.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            if (!probe.waitFor(CHECK_SECONDS, TimeUnit.SECONDS) || probe.exitValue() != 0) {
                probe.destroyForcibly();
                throw new IllegalStateException("TLS does not work on the runtime: " + printed);
            }
            out.println("Checked: " + printed);
        }
    }

    /**
     * {@code check-tls}: what the providers' HTTPS and the PostgreSQL driver's TLS need of a runtime: a default TLS
     * context and the elliptic curves of its key exchange.
     *
     * @return the exit status: 0 if they work
     */
    static int checkTls(PrintStream out, PrintStream err) {
        try {
            SSLContext tls = SSLContext.getDefault();
            String[] protocols = tls.getSupportedSSLParameters().getProtocols();
            KeyPairGenerator.getInstance("EC").generateKeyPair();
            KeyAgreement.getInstance("ECDH");
            KeyAgreement.getInstance("XDH");
            out.println("TLS (" + String.join(", ", protocols) + ") with EC and XDH key exchange");
            return 0;
        } catch (GeneralSecurityException | RuntimeException e) {
            err.println("TLS does not work: " + e);
            return 1;
        }
    }

    private static long size(Path folder) throws IOException {
        try (Stream<Path> files = Files.walk(folder)) {
            return files.filter(Files::isRegularFile).mapToLong(file -> {
                try {
                    return Files.size(file);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            }).sum();
        }
    }

    /**
     * Removes the folder of a failed build.
     */
    private static void delete(Path folder) {
        if (!Files.exists(folder)) {
            return;
        }
        try (Stream<Path> files = Files.walk(folder)) {
            for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(file);
            }
        } catch (IOException e) {
            // what is left is reported by the next build's "exists"
        }
    }
}
