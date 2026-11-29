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
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.TimeUnit;
import java.util.jar.Attributes;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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
 * {@code jmods} folder, of the same Java version. A runtime for this platform is checked by starting the bridge on it.
 */
final class RuntimeBuilder {

    /**
     * The jars and JDK modules every runtime has: the bridge, the API (with the memory and discard providers) and the
     * Avro engine, which the bridge's {@code Flush} uses, with their libraries.
     */
    static final List<String> BASE_JARS = List.of("rawdata-client-api", "service-provider-api",
            "rawdata-client-provider-avro", "avro", "commons-compress", "commons-io", "commons-lang3", "commons-codec",
            "jackson-core", "jackson-databind", "jackson-annotations", "slf4j-api", "slf4j-simple",
            "slf4j-jdk-platform-logging");
    static final List<String> BASE_MODULES = List.of("java.base", "java.desktop", "java.logging", "java.sql",
            "jdk.unsupported");

    /**
     * The providers a runtime may have beyond the base, with their jars and the JDK modules they need.
     */
    enum Provider {
        FILESYSTEM("filesystem", List.of("rawdata-client-provider-filesystem"), List.of()),
        GCS("gcs", List.of("rawdata-client-provider-gcs"), List.of("java.net.http", "jdk.crypto.ec")),
        S3("s3", List.of("rawdata-client-provider-s3"), List.of("java.net.http", "java.xml", "jdk.crypto.ec")),
        POSTGRES("postgres", List.of("rawdata-client-provider-postgres", "HikariCP", "postgresql", "checker-qual"),
                List.of("java.sql", "java.naming", "java.management", "java.security.jgss", "jdk.crypto.ec"));

        final String providerName;
        final List<String> jars;
        final List<String> modules;

        Provider(String providerName, List<String> jars, List<String> modules) {
            this.providerName = providerName;
            this.jars = jars;
            this.modules = modules;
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
     * The bridge's runtime dependencies as Maven resolved them, written into the jar at build time: one
     * {@code groupId:artifactId:jar:version:scope} a line, as {@code dependency:list} writes them.
     */
    static final String DEPENDENCIES = "runtime-dependencies.txt";
    static final String LAUNCHER = "bridge/rawdata-bridge.jar";
    static final String PROPERTIES = "rawdata-runtime.properties";
    private static final Pattern DEPENDENCY = Pattern.compile("^\\s*([^:\\s]+):([^:\\s]+):jar:([^:\\s]+):(compile|runtime)\\b");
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
     * What a build needs: the options, the bridge's own code (its jar, or its classes folder in tests), and its
     * dependencies by artifact id.
     */
    record Options(Path jdk, Set<Provider> providers, Path output, Path targetJmods) {
    }

    private final Path bridgeCode;
    private final Map<String, Path> dependencies;
    private final PrintStream out;

    RuntimeBuilder(Path bridgeCode, Map<String, Path> dependencies, PrintStream out) {
        this.bridgeCode = bridgeCode;
        this.dependencies = dependencies;
        this.out = out;
    }

    /**
     * Runs {@code build-runtime} from the bridge's jar, with the jars in {@code lib/} beside it.
     *
     * @return the exit status: 0 built, 1 failed, 2 a wrong command line
     */
    static int main(List<String> arguments, PrintStream out, PrintStream err) {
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
            for (Map.Entry<String, String> dependency : dependencies().entrySet()) {
                jars.put(dependency.getKey(), self.resolveSibling("lib").resolve(dependency.getValue()));
            }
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
        for (int i = 0; i < arguments.size(); i++) {
            String option = arguments.get(i);
            if (option.equals("--help") || option.equals("-h")) {
                return null;
            }
            if (i + 1 == arguments.size() || !option.startsWith("--")) {
                throw new UsageException(option.startsWith("--") ? option + " needs a value" : "Unknown argument: " + option);
            }
            String value = arguments.get(++i);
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
            } else if (!trimmed.isEmpty() && !trimmed.equals("memory") && !trimmed.equals("discard")) {
                providers.add(Provider.named(trimmed));
            }
        }
        return providers;
    }

    /**
     * The bridge's runtime dependencies from {@link #DEPENDENCIES}: artifact id to jar file name.
     */
    static Map<String, String> dependencies() throws IOException {
        try (InputStream listed = RuntimeBuilder.class.getResourceAsStream(DEPENDENCIES)) {
            if (listed == null) {
                throw new IllegalStateException("The bridge has no " + DEPENDENCIES + ": it was not built by Maven");
            }
            Map<String, String> jars = new LinkedHashMap<>();
            for (String line : new String(listed.readAllBytes(), StandardCharsets.UTF_8).split("\\R")) {
                Matcher dependency = DEPENDENCY.matcher(line);
                if (dependency.find()) {
                    jars.put(dependency.group(2), dependency.group(2) + "-" + dependency.group(3) + ".jar");
                }
            }
            return jars;
        }
    }

    /**
     * Links the runtime, copies the jars, writes the launcher and the properties, and checks it.
     */
    void build(Options options) throws IOException, InterruptedException {
        Path jlink = tool(options.jdk(), "jlink");
        int feature = featureVersion(options.jdk());
        if (Files.exists(options.output())) {
            throw new FileAlreadyExistsException(options.output() + " exists: remove it, or give --output another folder");
        }
        Path jmods = options.targetJmods() != null ? options.targetJmods() : options.jdk().resolve("jmods");
        if (options.targetJmods() != null && !Files.isRegularFile(jmods.resolve("java.base.jmod"))) {
            throw new IllegalArgumentException(jmods + " is no jmods folder: give --target-jmods the jmods folder of the target platform's JDK");
        }
        List<String> jars = jarsOf(options.providers());
        Set<String> modules = modulesOf(options.providers());
        List<String> command = new ArrayList<>(List.of(jlink.toString()));
        if (Files.isRegularFile(jmods.resolve("java.base.jmod"))) {
            command.addAll(List.of("--module-path", jmods.toString()));
        } else if (feature < 24) {
            throw new IllegalArgumentException(options.jdk() + " has no jmods folder; JDK " + feature
                    + " cannot link without it: install the JDK's jmods, or give --jdk another JDK");
        } // JDK 24 and later may link from their own runtime image (JEP 493)
        command.addAll(List.of("--add-modules", String.join(",", modules), "--strip-debug", "--no-header-files",
                "--no-man-pages", "--compress=" + (feature >= 21 ? "zip-6" : "2"), "--output", options.output().toString()));
        out.println("Linking " + modules.size() + " modules from " + options.jdk() + (options.targetJmods() != null ? " for " + jmods : ""));
        run(command);
        Path folder = options.output();
        Files.createDirectories(folder.resolve(JARS));
        List<String> classPath = new ArrayList<>();
        classPath.add(copy(bridgeCode, folder));
        for (String artifact : jars) {
            Path jar = dependencies.get(artifact);
            if (jar == null || !Files.exists(jar)) {
                throw new IllegalStateException("The bridge's dependency " + artifact + " is missing" + (jar == null ? "" : ": " + jar));
            }
            classPath.add(copy(jar, folder));
        }
        writeLauncher(folder.resolve(LAUNCHER), classPath);
        List<String> providers = new ArrayList<>(List.of("discard", "memory"));
        options.providers().forEach(provider -> providers.add(provider.providerName));
        Properties properties = new Properties();
        properties.setProperty("rawdata.bridge.version", RawdataBridge.bridgeVersion());
        properties.setProperty("rawdata.bridge.protocol", String.valueOf(RawdataBridge.PROTOCOL_VERSION));
        properties.setProperty("rawdata.bridge.providers", providers.stream().sorted().collect(Collectors.joining(",")));
        properties.setProperty("rawdata.bridge.launcher", LAUNCHER);
        try (OutputStream file = Files.newOutputStream(folder.resolve(PROPERTIES))) {
            properties.store(file, "rawdata-bridge runtime: start it with bin/java -jar " + LAUNCHER);
        }
        if (options.targetJmods() == null) {
            check(folder, providers);
        } else {
            out.println("Not started: it is for another platform");
        }
        out.println("Built " + folder.toAbsolutePath() + ": " + String.join(", ", providers.stream().sorted().toList())
                + ", " + (size(folder) + 512 * 1024) / (1024 * 1024) + " MB");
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

    private void run(List<String> command) throws IOException, InterruptedException {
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
     * Starts the bridge on the runtime, as a host does, and checks that it has the providers.
     */
    private void check(Path folder, List<String> providers) throws IOException, InterruptedException {
        Path java = tool(folder, "java");
        Process process = new ProcessBuilder(java.toString(), "-Xmx64m", "-XX:+UseSerialGC", "-jar",
                folder.resolve(LAUNCHER).toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
        BridgeRawdataClient client;
        try {
            client = new BridgeRawdataClient(new BridgeConnection(process), Map.of(BridgeRawdataClient.PROVIDER, "memory"));
        } catch (RuntimeException e) {
            process.destroyForcibly();
            throw new IllegalStateException("The bridge did not start on the runtime: " + e.getMessage(), e);
        }
        List<String> found = client.providers();
        client.close();
        if (!process.waitFor(CHECK_SECONDS, TimeUnit.SECONDS) || process.exitValue() != 0) {
            process.destroyForcibly();
            throw new IllegalStateException("The bridge on the runtime did not exit cleanly");
        }
        if (!new TreeSet<>(found).equals(new TreeSet<>(providers))) {
            throw new IllegalStateException("The bridge on the runtime has the providers " + found + ", not " + providers);
        }
        out.println("Checked: the bridge " + client.bridgeVersion() + " starts on it, with " + String.join(", ", found));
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
}
