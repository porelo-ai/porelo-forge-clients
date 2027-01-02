package org.fuin.porelo.forge.openapi.templates;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import javax.tools.DiagnosticCollector;
import javax.tools.JavaFileObject;
import javax.tools.ToolProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.openapitools.codegen.DefaultGenerator;
import org.openapitools.codegen.config.CodegenConfigurator;

/**
 * A container the record template does not copy fails the compile of the generated record, naming
 * the field. Harm: a record that changes after it was made, since a caller still holds the list
 * inside it.
 */
class UncopiedContainerTest {
    private static final String STRING = "{\"type\": \"string\"}";
    private static final String LIST = "{\"type\": \"array\", \"items\": %s}";
    private static final String SET = "{\"type\": \"array\", \"uniqueItems\": true, \"items\": %s}";
    private static final String MAP = "{\"type\": \"object\", \"additionalProperties\": %s}";

    private static final Map<String, String> SHAPES = Map.of("list", LIST, "set", SET, "map", MAP);

    @TempDir Path folder;

    @ParameterizedTest(name = "{0}")
    @CsvSource({
        "set of list",
        "set of map",
        "map of list",
        "map of map",
        "list of set",
        "list of list of list",
        "list of map of list"
    })
    void aContainerTheTemplateDoesNotCopyFailsTheCompileNamingTheField(String shape)
            throws Exception {
        assertThat(errors(schema(shape)))
                .as("the compile of a %s", shape)
                .anyMatch(error -> error.contains("held_is_a_container_the_templates_do_not_copy"));
    }

    // Shows that the failures above come from the shape, not from how the test generates.
    @ParameterizedTest(name = "{0}")
    @CsvSource({"list", "set", "map", "list of list", "list of map"})
    void aContainerTheTemplateCopiesCompiles(String shape) throws Exception {
        assertThat(errors(schema(shape))).as("the compile of a %s", shape).isEmpty();
    }

    @Test
    void anOpenMapOfContainersFailsTheCompileToo() throws Exception {
        assertThat(errors(STRING, ", \"additionalProperties\": " + LIST.formatted(STRING)))
                .anyMatch(
                        error ->
                                error.contains(
                                        "additionalProperties_is_a_container_the_templates_do_not_copy"));
    }

    private static String schema(String shape) {
        String schema = STRING;
        for (String container : List.of(shape.split(" of ")).reversed())
            schema = SHAPES.get(container).formatted(schema);
        return schema;
    }

    private List<String> errors(String held) throws Exception {
        return errors(held, "");
    }

    /** Generates a record with the field {@code held} and gives what its compile fails with. */
    private List<String> errors(String held, String beside) throws Exception {
        Path description = folder.resolve("description.json");
        Files.writeString(
                description,
                """
                {"openapi": "3.1.0", "info": {"title": "Shapes", "version": "1"}, "paths": {},
                 "components": {"schemas": {"holder": {"type": "object",
                   "properties": {"held": %s}%s}}}}"""
                        .formatted(held, beside));
        Path output = folder.resolve("generated");
        var configurator =
                new CodegenConfigurator()
                        .setGeneratorName("spring")
                        .setLibrary("spring-boot")
                        .setInputSpec(description.toString())
                        .setOutputDir(output.toString())
                        .setTemplateDir(
                                Path.of("src/main/resources", OpenApiTemplates.RESOURCE_PATH)
                                        .toAbsolutePath()
                                        .toString())
                        .setModelPackage("generated")
                        .addImportMapping("DateTimeFormat", "java.time.OffsetDateTime")
                        .addImportMapping("JsonDeserialize", "java.util.LinkedHashSet")
                        .addImportMapping("SequencedSet", "java.util.SequencedSet")
                        .addTypeMapping("set", "SequencedSet")
                        .addGlobalProperty("models", "")
                        .addGlobalProperty("modelTests", "false")
                        .addGlobalProperty("modelDocs", "false");
        // A record for a schema with additionalProperties comes with Spring Boot 4 alone.
        Map.of(
                        "sourceFolder", "src",
                        "useRecords", "true",
                        "useJspecify", "true",
                        "useSpringBoot4", "true",
                        "useJakartaEe", "true",
                        "openApiNullable", "false",
                        "useBeanValidation", "false",
                        "annotationLibrary", "none",
                        "documentationProvider", "none",
                        "containerDefaultToNull", "true")
                .forEach(configurator::addAdditionalProperty);
        new DefaultGenerator().opts(configurator.toClientOptInput()).generate();

        List<Path> sources;
        try (Stream<Path> files = Files.walk(output)) {
            sources = files.filter(file -> file.toString().endsWith(".java")).toList();
        }
        assertThat(sources)
                .extracting(source -> source.getFileName().toString())
                .contains("Holder.java");
        assertThat(Files.readString(output.resolve("src/generated/Holder.java")))
                .as("the generator writes a record")
                .contains("public record Holder(");
        var compiler = ToolProvider.getSystemJavaCompiler();
        var found = new DiagnosticCollector<JavaFileObject>();
        try (var files = compiler.getStandardFileManager(found, null, null)) {
            compiler.getTask(
                            null,
                            files,
                            found,
                            List.of(
                                    "-proc:none",
                                    "-d",
                                    Files.createDirectories(folder.resolve("classes")).toString(),
                                    "-classpath",
                                    System.getProperty("java.class.path")),
                            null,
                            files.getJavaFileObjectsFromPaths(sources))
                    .call();
        }
        return found.getDiagnostics().stream()
                .filter(each -> each.getKind() == javax.tools.Diagnostic.Kind.ERROR)
                .map(each -> each.getMessage(java.util.Locale.ROOT))
                .toList();
    }
}
