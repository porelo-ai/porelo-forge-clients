package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.module.SimpleModule;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

/**
 * Every value the client binds is written and read back with the mapper it uses at run time: on the
 * JVM under the tracing agent, which records the reachability metadata the jar ships, and in a
 * native image built with no metadata but the module's own, which then must read them all.
 */
class GitHubModelRoundTripTest {
    /** Written by the JVM run, read by the native image the same build makes after it. */
    static final Path SAMPLES = Path.of("target", "github-model-samples.json");

    private static final ObjectMapper MAPPER = GitHubJson.mapper(Strictness.STRICT);

    // "runtime" in a native image; the tracing agent's JVM run sets it to "agent".
    private static final boolean NATIVE =
            "runtime".equals(System.getProperty("org.graalvm.nativeimage.imagecode"));

    @BeforeAll
    static void writeTheSamplesOnTheJvm() throws Exception {
        if (!NATIVE) GitHubModelSamples.write(MAPPER, SAMPLES);
    }

    // Prevents a model class from shipping without the metadata a native user needs to bind it.
    @Test
    @DisabledIfSystemProperty(named = "org.graalvm.nativeimage.imagecode", matches = "runtime")
    void everyModelClassHasASample() throws Exception {
        var sampled = new ArrayList<String>();
        for (JsonNode sample : samples()) sampled.add(sample.path("type").asText());
        for (Class<?> type : GitHubModelSamples.modelClasses()) {
            if (type.isInterface() && !GitHubModelSamples.isUnion(type)) continue;
            assertThat(sampled)
                    .as("the model class %s is read back", type.getName())
                    .contains(type.getName());
        }
    }

    // Prevents a record read from a forge from handing out a list, set or map its caller, or
    // another thread, could change after the record is made.
    @Test
    @DisabledIfSystemProperty(named = "org.graalvm.nativeimage.imagecode", matches = "runtime")
    void everyListSetAndMapOfARecordReadIsUnmodifiable() throws Exception {
        var changeable = new ArrayList<String>();
        var seen = new java.util.TreeSet<String>();
        for (JsonNode sample : samples()) {
            String type = sample.path("type").asText();
            JsonNode json = sample.path("json");
            ObjectMapper reader =
                    sample.path("read").asBoolean(true)
                            ? MAPPER
                            : through(
                                    sample.path("interface").asText(),
                                    sample.path("variant").asText());
            Object value = reader.treeToValue(json, Class.forName(type));
            if (value != null) collectChangeable(value, type, false, changeable, seen);
        }
        assertThat(seen)
                .as(
                        "the samples carry a list, a map and a list of maps, and the first two inside an untyped value")
                .contains("list of maps", "list", "map", "untyped list", "untyped map");
        assertThat(changeable).as("no list, set or map read can be changed").isEmpty();
    }

    private static void collectChangeable(
            Object value,
            String path,
            boolean untyped,
            List<String> changeable,
            java.util.Set<String> seen)
            throws Exception {
        String prefix = untyped ? "untyped " : "";
        if (value instanceof java.util.Map<?, ?> map) {
            seen.add(prefix + "map");
            for (var entry : map.entrySet()) {
                if (entry.getValue() != null) {
                    collectChangeable(
                            entry.getValue(),
                            path + "." + entry.getKey(),
                            untyped,
                            changeable,
                            seen);
                }
            }
            // Last, since a change that succeeds empties what is still to be walked.
            if (!refusesChange(map::clear)) changeable.add(path);
        } else if (value instanceof java.util.Collection<?> items) {
            seen.add(prefix + (items instanceof java.util.Set<?> ? "set" : "list"));
            if (!untyped && items.stream().anyMatch(java.util.Map.class::isInstance))
                seen.add("list of maps");
            int index = 0;
            for (Object item : items) {
                if (item != null) {
                    collectChangeable(item, path + "[" + index + "]", untyped, changeable, seen);
                }
                index++;
            }
            if (!refusesChange(items::clear)) changeable.add(path);
        } else if (value.getClass().isRecord()) {
            for (var component : value.getClass().getRecordComponents()) {
                Object part = component.getAccessor().invoke(value);
                if (part == null) continue;
                boolean untypedPart = component.getType() == Object.class;
                collectChangeable(
                        part, path + "." + component.getName(), untypedPart, changeable, seen);
            }
        }
    }

    private static boolean refusesChange(Runnable change) {
        try {
            change.run();
            return false;
        } catch (UnsupportedOperationException expected) {
            return true;
        }
    }

    // Prevents the agent's recording from shipping a test class or a test library's to native
    // users.
    @Test
    @DisabledIfSystemProperty(named = "org.graalvm.nativeimage.imagecode", matches = "runtime")
    void theShippedMetadataNamesOnlyWhatAUserHas() throws Exception {
        Path main =
                Path.of(
                        GitHubClient.class
                                .getProtectionDomain()
                                .getCodeSource()
                                .getLocation()
                                .toURI());
        JsonNode metadata;
        try (var in =
                GitHubClient.class.getResourceAsStream(
                        "/META-INF/native-image/org.fuin.porelo/porelo-forge-client-github/"
                                + "reachability-metadata.json")) {
            assertThat(in).as("the jar ships its native-image metadata").isNotNull();
            metadata = MAPPER.readTree(in);
        }
        var named = new ArrayList<String>();
        metadata.findValues("type").forEach(type -> named.add(type.asText()));
        assertThat(named).as("the metadata names the classes it registers").isNotEmpty();
        var foreign = new ArrayList<String>();
        for (String name : named) {
            String plain = name.replace("[]", "");
            if (plain.isEmpty() || !Character.isJavaIdentifierStart(plain.charAt(0))) continue;
            Class<?> type;
            try {
                type = Class.forName(plain, false, getClass().getClassLoader());
            } catch (ClassNotFoundException ex) {
                foreign.add(name + " (not on the class path)");
                continue;
            }
            var source = type.getProtectionDomain().getCodeSource();
            if (source == null) continue;
            Path location = Path.of(source.getLocation().toURI());
            boolean ofTheClient = location.equals(main);
            boolean ofARuntimeLibrary =
                    location.toString().contains("com/fasterxml/jackson")
                            || location.toString().contains("org/jspecify");
            if (!ofTheClient && !ofARuntimeLibrary) foreign.add(name + " (from " + location + ")");
        }
        assertThat(foreign).as("only the client's and its run-time libraries' classes").isEmpty();
    }

    // Prevents the native image from missing a class, its accessors, its array or a union's reader.
    @Test
    void everySampleReadsBackAsItWasWritten() throws Exception {
        var failed = new ArrayList<String>();
        for (JsonNode sample : samples()) {
            String type = sample.path("type").asText();
            JsonNode json = sample.path("json");
            try {
                // A write-only sample is read through its variant; writing it is what is checked.
                ObjectMapper reader =
                        sample.path("read").asBoolean(true)
                                ? MAPPER
                                : through(
                                        sample.path("interface").asText(),
                                        sample.path("variant").asText());
                Object value = reader.treeToValue(json, Class.forName(type));
                String expect = sample.path("expect").asText();
                if (expect.equals(Void.class.getName())) {
                    if (value != null) failed.add(type + ": expected no value, read " + value);
                    continue;
                }
                if (value == null || !Class.forName(expect).isInstance(value)) {
                    failed.add(type + ": expected a " + expect + ", read " + value);
                    continue;
                }
                // Through text, as the sample was, so a number is read as the same kind of node.
                JsonNode written = MAPPER.readTree(MAPPER.writeValueAsString(value));
                if (!written.equals(json)) {
                    failed.add(type + ": wrote " + written + " for " + json);
                }
            } catch (Exception | LinkageError ex) {
                failed.add(type + ": " + ex);
            }
        }
        assertThat(failed).as("every sample is read back as it was written").isEmpty();
    }

    // Prevents an interface component from going unsampled once it is no longer what the list
    // says.
    @Test
    @DisabledIfSystemProperty(named = "org.graalvm.nativeimage.imagecode", matches = "runtime")
    void theComponentsNeverSetAreInterfacesWithoutAVariantOrReader() throws Exception {
        assertThat(GitHubModelSamples.staleNeverSet(GitHubModelSamples.NEVER_SET))
                .as("each component never set is still one no sample can set")
                .isEmpty();
        assertThat(
                        GitHubModelSamples.staleNeverSet(
                                Set.of(
                                        "IssuesUpdateRequest.type",
                                        "IssuesUpdateRequest.gone",
                                        "Commit.author",
                                        "Nothing.here")))
                .as("a variant, a missing component, a reader and a missing record are each named")
                .containsExactly(
                        "Commit.author (a reader chooses its variant)",
                        "IssuesUpdateRequest.gone (no such component)",
                        "IssuesUpdateRequest.type (its interface has a variant)",
                        "Nothing.here (no such record)");
    }

    /** The client's mapper, reading an interface as the variant named. */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ObjectMapper through(String face, String variant) throws Exception {
        var module = new SimpleModule();
        module.addAbstractTypeMapping((Class) Class.forName(face), (Class) Class.forName(variant));
        return MAPPER.copy().registerModule(module);
    }

    private static List<JsonNode> samples() throws Exception {
        assertThat(SAMPLES)
                .as("the JVM run writes the samples before the native image reads them")
                .exists();
        var list = new ArrayList<JsonNode>();
        MAPPER.readTree(Files.readString(SAMPLES)).forEach(list::add);
        assertThat(list).as("samples were written").isNotEmpty();
        return list;
    }
}
