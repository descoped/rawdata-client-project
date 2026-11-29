package io.descoped.rawdata.bridge;

import io.descoped.rawdata.bridge.RuntimeBuilder.Options;
import io.descoped.rawdata.bridge.RuntimeBuilder.Provider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.PrintStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.URISyntaxException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeSet;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.spi.ToolProvider;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code build-runtime}: the runtime it links with the JDK running the tests, the provider sets against Maven's
 * dependencies and jdeps, and the command line.
 */
class RuntimeBuilderTest {

    private static final Path JDK = Path.of(System.getProperty("java.home"));

    @TempDir
    Path folder;

    /**
     * The bridge's code as the tests have it (target/classes), and its dependencies from the test class path.
     */
    private static RuntimeBuilder builder(ByteArrayOutputStream out) throws IOException, URISyntaxException {
        Path code = Path.of(RawdataBridge.class.getProtectionDomain().getCodeSource().getLocation().toURI());
        return new RuntimeBuilder(code, dependencyJars(), new PrintStream(out, true, StandardCharsets.UTF_8));
    }

    private static Map<String, Path> dependencyJars() throws IOException {
        Map<String, Path> jars = new LinkedHashMap<>();
        List<Path> classPath = new ArrayList<>();
        for (String entry : System.getProperty("java.class.path").split(java.io.File.pathSeparator)) {
            classPath.add(Path.of(entry));
        }
        for (Map.Entry<String, String> dependency : RuntimeBuilder.dependencies().entrySet()) {
            for (Path entry : classPath) {
                boolean jar = entry.getFileName().toString().equals(dependency.getValue());
                boolean reactorClasses = entry.endsWith(Path.of(dependency.getKey(), "target", "classes"));
                if (jar || reactorClasses) {
                    jars.put(dependency.getKey(), entry);
                }
            }
        }
        return jars;
    }

    /**
     * A runtime of the filesystem provider: linked, its jars and no others, a launcher that names them, the properties,
     * and the bridge started on it by the build's own check.
     */
    @Test
    void buildsARuntimeOfTheChosenProviders() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Path runtime = folder.resolve("runtime");
        builder(out).build(new Options(JDK, EnumSet.of(Provider.FILESYSTEM), runtime, null));
        String printed = out.toString(StandardCharsets.UTF_8);
        assertTrue(printed.contains("Checked: the bridge"), printed);

        Properties properties = new Properties();
        try (InputStream file = Files.newInputStream(runtime.resolve(RuntimeBuilder.PROPERTIES))) {
            properties.load(file);
        }
        assertEquals("discard,filesystem,memory", properties.getProperty("rawdata.bridge.providers"));
        assertEquals(String.valueOf(RawdataBridge.PROTOCOL_VERSION), properties.getProperty("rawdata.bridge.protocol"));
        assertEquals(RuntimeBuilder.LAUNCHER, properties.getProperty("rawdata.bridge.launcher"));

        Set<String> jars = new TreeSet<>();
        try (var listed = Files.list(runtime.resolve("bridge/jars"))) {
            listed.forEach(jar -> jars.add(jar.getFileName().toString()));
        }
        assertTrue(jars.stream().anyMatch(jar -> jar.startsWith("rawdata-client-provider-filesystem")), jars.toString());
        assertFalse(jars.stream().anyMatch(jar -> jar.startsWith("postgresql") || jar.startsWith("HikariCP")
                || jar.startsWith("rawdata-client-provider-s3")), "only the chosen providers: " + jars);

        try (JarFile launcher = new JarFile(runtime.resolve(RuntimeBuilder.LAUNCHER).toFile())) {
            Attributes main = launcher.getManifest().getMainAttributes();
            assertEquals(RawdataBridge.class.getName(), main.getValue(Attributes.Name.MAIN_CLASS));
            for (String entry : main.getValue(Attributes.Name.CLASS_PATH).split(" ")) {
                assertTrue(Files.exists(runtime.resolve("bridge").resolve(entry)), "the launcher names jars it has: " + entry);
            }
        }
        assertTrue(Files.isDirectory(runtime.resolve("legal")), "jlink keeps the JDK's legal notices");
        String release = Files.readString(runtime.resolve("release"), StandardCharsets.UTF_8);
        assertFalse(release.contains("java.net.http"), "no module the provider does not need: " + release);
        assertTrue(release.contains("java.desktop"), release);
    }

    /**
     * With another platform's jmods (here, this JDK's own), the runtime is linked but not started.
     */
    @Test
    void aRuntimeForAnotherPlatformIsNotStarted() throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        Path runtime = folder.resolve("other");
        builder(out).build(new Options(JDK, EnumSet.noneOf(Provider.class), runtime, JDK.resolve("jmods")));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Not started"), out.toString(StandardCharsets.UTF_8));
        assertTrue(Files.isRegularFile(runtime.resolve(RuntimeBuilder.LAUNCHER)));
    }

    /**
     * Refusals that say what to do: an output that exists, a folder without jlink, a JDK older than 17, a folder that
     * is no jmods folder.
     */
    @Test
    void refusesWhatItCannotBuildFrom() throws Exception {
        RuntimeBuilder builder = builder(new ByteArrayOutputStream());
        Set<Provider> none = EnumSet.noneOf(Provider.class);
        Files.createDirectories(folder.resolve("exists"));
        assertThrows(FileAlreadyExistsException.class, () -> builder.build(new Options(JDK, none, folder.resolve("exists"), null)));

        Path jre = Files.createDirectories(folder.resolve("jre/bin"));
        RuntimeException noJlink = assertThrows(IllegalArgumentException.class,
                () -> builder.build(new Options(jre.getParent(), none, folder.resolve("a"), null)));
        assertTrue(noJlink.getMessage().contains("give --jdk a JDK"), noJlink.getMessage());

        Path old = fakeJdk("old", "JAVA_VERSION=\"11.0.2\"");
        RuntimeException tooOld = assertThrows(IllegalArgumentException.class,
                () -> builder.build(new Options(old, none, folder.resolve("b"), null)));
        assertTrue(tooOld.getMessage().contains("17 or later"), tooOld.getMessage());
        Path unknown = fakeJdk("unknown", "IMPLEMENTOR=\"x\"");
        assertThrows(IllegalArgumentException.class, () -> builder.build(new Options(unknown, none, folder.resolve("c"), null)));
        Path noJmods = fakeJdk("nojmods", "JAVA_VERSION=\"17.0.1\"");
        RuntimeException jmodsMissing = assertThrows(IllegalArgumentException.class,
                () -> builder.build(new Options(noJmods, none, folder.resolve("d"), null)));
        assertTrue(jmodsMissing.getMessage().contains("no jmods folder"), jmodsMissing.getMessage());

        RuntimeException notJmods = assertThrows(IllegalArgumentException.class,
                () -> builder.build(new Options(JDK, none, folder.resolve("e"), folder)));
        assertTrue(notJmods.getMessage().contains("--target-jmods"), notJmods.getMessage());
    }

    private Path fakeJdk(String name, String release) throws IOException {
        Path jdk = Files.createDirectories(folder.resolve(name));
        Path jlink = Files.createFile(Files.createDirectories(jdk.resolve("bin")).resolve("jlink"));
        if (!jlink.toFile().setExecutable(true)) {
            Files.setPosixFilePermissions(jlink, PosixFilePermissions.fromString("rwxr-xr-x"));
        }
        Files.writeString(jdk.resolve("release"), release + "\n", StandardCharsets.UTF_8);
        return jdk;
    }

    /**
     * The command line: defaults, every option, all, and the errors that answer with the usage.
     */
    @Test
    void theCommandLine() {
        Options defaults = RuntimeBuilder.parse(List.of(), JDK);
        assertNotNull(defaults);
        assertEquals(JDK, defaults.jdk());
        assertEquals(EnumSet.allOf(Provider.class), defaults.providers());
        assertEquals(Path.of("rawdata-runtime"), defaults.output());
        assertNull(defaults.targetJmods());

        Options given = RuntimeBuilder.parse(List.of("--providers", "s3, GCS,memory,discard", "--jdk", "/j", "--output", "/o",
                "--target-jmods", "/m"), JDK);
        assertNotNull(given);
        assertEquals(EnumSet.of(Provider.S3, Provider.GCS), given.providers());
        assertEquals(Path.of("/j"), given.jdk());
        assertEquals(Path.of("/o"), given.output());
        assertEquals(Path.of("/m"), given.targetJmods());
        Options all = RuntimeBuilder.parse(List.of("--providers", "all"), JDK);
        assertNotNull(all);
        assertEquals(EnumSet.allOf(Provider.class), all.providers());
        assertNull(RuntimeBuilder.parse(List.of("--help"), JDK));

        for (List<String> wrong : List.of(List.of("--providers", "nope"), List.of("--output"), List.of("--colour", "red"),
                List.of("stray"))) {
            assertThrows(RuntimeBuilder.UsageException.class, () -> RuntimeBuilder.parse(wrong, JDK), wrong.toString());
        }
        assertTrue(RuntimeBuilder.usage().contains("--providers"));
    }

    /**
     * The entry point answers a wrong command line with the usage (2), --help with it (0), and refuses to run from
     * classes (1): it reads its jars from lib/ beside its jar.
     */
    @Test
    void theEntryPoint() {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ByteArrayOutputStream err = new ByteArrayOutputStream();
        PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8);
        assertEquals(2, RuntimeBuilder.main(List.of("--colour", "red"), o, e));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("Usage"), err.toString(StandardCharsets.UTF_8));
        assertEquals(0, RuntimeBuilder.main(List.of("--help"), o, e));
        assertTrue(out.toString(StandardCharsets.UTF_8).contains("Usage"));
        err.reset();
        assertEquals(1, RuntimeBuilder.main(List.of("--output", folder.resolve("x").toString()), o, e));
        assertTrue(err.toString(StandardCharsets.UTF_8).contains("runs from the bridge's jar"), err.toString(StandardCharsets.UTF_8));
    }

    /**
     * Every runtime dependency Maven resolves is in exactly one set, the base or one provider's: a new dependency
     * fails here until it is placed.
     */
    @Test
    void everyDependencyIsInOneSet() throws IOException {
        Set<String> placed = new HashSet<>(RuntimeBuilder.BASE_JARS);
        for (Provider provider : Provider.values()) {
            for (String jar : provider.jars) {
                assertTrue(placed.add(jar), jar + " is in two sets");
            }
        }
        assertEquals(new TreeSet<>(RuntimeBuilder.dependencies().keySet()), new TreeSet<>(placed),
                "the sets in RuntimeBuilder are the bridge's runtime dependencies");
    }

    /**
     * jdeps finds no JDK module in a set's jars that the set does not link.
     */
    @Test
    void theSetsLinkTheModulesJdepsFinds() throws Exception {
        ToolProvider jdeps = ToolProvider.findFirst("jdeps").orElseThrow();
        Map<String, Path> jars = dependencyJars();
        String modulePath = String.join(java.io.File.pathSeparator, jars.values().stream().map(Path::toString).toList());
        Map<String, Set<String>> needs = new LinkedHashMap<>();
        for (Map.Entry<String, Path> jar : jars.entrySet()) {
            StringWriter printed = new StringWriter();
            StringWriter errors = new StringWriter();
            int status = jdeps.run(new PrintWriter(printed), new PrintWriter(errors), "--multi-release", "17",
                    "--ignore-missing-deps", "--print-module-deps", "--module-path", modulePath, jar.getValue().toString());
            assertEquals(0, status, jar.getKey() + ": " + errors);
            Set<String> modules = new TreeSet<>();
            for (String module : printed.toString().strip().split(",")) {
                if (module.startsWith("java.") || module.startsWith("jdk.")) {
                    modules.add(module.strip());
                }
            }
            needs.put(jar.getKey(), modules);
        }
        for (String jar : RuntimeBuilder.BASE_JARS) {
            assertTrue(RuntimeBuilder.BASE_MODULES.containsAll(needs.get(jar)), jar + " needs " + needs.get(jar));
        }
        for (Provider provider : Provider.values()) {
            Set<String> linked = RuntimeBuilder.modulesOf(EnumSet.of(provider));
            for (String jar : provider.jars) {
                assertTrue(linked.containsAll(needs.get(jar)), provider + ": " + jar + " needs " + needs.get(jar));
            }
        }
    }
}
