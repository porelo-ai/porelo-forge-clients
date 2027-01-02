package org.fuin.porelo.forge.openapi.records;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatExceptionOfType;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.assertj.core.api.ThrowableAssert.ThrowingCallable;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

/**
 * Reads JSON into a record the build generated from {@code src/main/openapi/records.json}, as a
 * client would, in the strict reading of its tests and the lenient one of its callers.
 */
class GeneratedRecordTest {
    private static final String COMPLETE =
            """
            {"id": 7, "closed_at": "2026-10-30", "title": "Fix", "+1": 3, "-1": 1, "state": "open", "conclusion": "success",
             "status": "completed", "verdict": "approved"}""";

    private static final ObjectMapper STRICT =
            new ObjectMapper().enable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final ObjectMapper LENIENT =
            new ObjectMapper().disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);

    static Stream<ObjectMapper> readings() {
        return Stream.of(STRICT, LENIENT);
    }

    // Prevents a forge's new field from passing the tests unnoticed, when the records no longer
    // match the forge.
    @Test
    void theStrictReadingRefusesAFieldTheRecordDoesNotKnowByName() {
        String json = COMPLETE.replace("\"state\"", "\"added\": 1, \"state\"");

        assertThatExceptionOfType(JsonProcessingException.class)
                .as("a forge's new field must fail the tests, naming it")
                .isThrownBy(() -> STRICT.readValue(json, Reaction.class))
                .withMessageContaining("\"added\"");
    }

    // Prevents a null in an open map, which its schema does not allow, from reaching a caller the
    // record promises a map without nulls.
    @ParameterizedTest
    @MethodSource("readings")
    void aNullInAnOpenMapFails(ObjectMapper reading) throws Exception {
        String json =
                """
                {"checks": "write", "added": %s}""";

        assertThat(
                        reading.readValue(json.formatted("\"read\""), Permissions.class)
                                .getAdditionalProperty("added"))
                .as("an undeclared property is read")
                .isEqualTo("read");
        assertThatExceptionOfType(JsonProcessingException.class)
                .as("a null the open map's schema does not allow fails")
                .isThrownBy(() -> reading.readValue(json.formatted("null"), Permissions.class));
    }

    // Prevents a caller from breaking when a forge adds a field within one API version.
    @Test
    void theLenientReadingPassesAFieldTheRecordDoesNotKnow() throws Exception {
        String json = COMPLETE.replace("\"state\"", "\"added\": 1, \"state\"");

        assertThat(LENIENT.readValue(json, Reaction.class).id())
                .as("a forge adds fields within one API version, which must not break a caller")
                .isEqualTo(7L);
    }

    // Prevents a caller from reading null where the record promises a value.
    @ParameterizedTest
    @MethodSource("readings")
    void aMissingRequiredFieldFailsByItsName(ObjectMapper reading) {
        String json = COMPLETE.replace("\"id\": 7, ", "");

        assertThatExceptionOfType(JsonProcessingException.class)
                .as("a required field may not be missing in either reading")
                .isThrownBy(() -> reading.readValue(json, Reaction.class))
                .withMessageContaining("'id'");
    }

    // Prevents a caller from reading null where the record promises a value.
    @ParameterizedTest
    @MethodSource("readings")
    void aNullInARequiredFieldThatMayNotBeNullFailsByItsName(ObjectMapper reading) {
        String json = COMPLETE.replace("\"id\": 7", "\"id\": null");

        assertThatExceptionOfType(JsonProcessingException.class)
                .as("the description does not let id be null")
                .isThrownBy(() -> reading.readValue(json, Reaction.class))
                .withMessageContaining("id may not be null");
    }

    // Prevents a forge's answer that the description allows from failing to read.
    @ParameterizedTest
    @MethodSource("readings")
    void aRequiredFieldThatMayBeNullPassesAsNullButNotWhenMissing(ObjectMapper reading)
            throws Exception {
        assertThat(
                        reading.readValue(
                                        COMPLETE.replace("\"2026-10-30\"", "null"), Reaction.class)
                                .closedAt())
                .as("closed_at is required but its type allows null")
                .isNull();
        assertThatExceptionOfType(JsonProcessingException.class)
                .as("being nullable does not make a required field optional")
                .isThrownBy(
                        () ->
                                reading.readValue(
                                        COMPLETE.replace("\"closed_at\": \"2026-10-30\", ", ""),
                                        Reaction.class))
                .withMessageContaining("'closed_at'");
    }

    // Prevents a forge's answer that leaves out or nulls an optional field from failing to read.
    @ParameterizedTest
    @MethodSource("readings")
    void anOptionalFieldPassesWhenAbsentOrNull(ObjectMapper reading) throws Exception {
        Reaction absent =
                reading.readValue(
                        """
                        {"id": 7, "closed_at": null, "status": "queued", "verdict": null}""",
                        Reaction.class);
        Reaction nulled =
                reading.readValue(
                        """
                        {"id": 7, "closed_at": null, "title": null, "+1": null, "state": null,
                         "conclusion": null, "status": "queued", "verdict": null}""",
                        Reaction.class);

        assertThat(absent)
                .as("no optional field is required")
                .isEqualTo(
                        new Reaction(
                                7L,
                                null,
                                null,
                                null,
                                null,
                                null,
                                null,
                                Reaction.StatusEnum.QUEUED,
                                null));
        assertThat(nulled)
                .as("an optional field of any type reads as absent when a forge sends null")
                .isEqualTo(absent);
    }

    // Prevents an enum value a forge adds from passing the tests unnoticed where the description
    // does not let the enum be null.
    @ParameterizedTest
    @MethodSource("readings")
    void anUnknownValueOfAnEnumThatMayNotBeNullFailsNamingIt(ObjectMapper reading) {
        String json = COMPLETE.replace("\"open\"", "\"merged\"");

        assertThatExceptionOfType(JsonProcessingException.class)
                .as("the generator's fromValue throws for a value it does not know")
                .isThrownBy(() -> reading.readValue(json, Reaction.class))
                .withMessageContaining("'merged'");
    }

    // Prevents a caller from failing on a value a forge adds to an enum the description lets be
    // null.
    @Test
    void theLenientReadingReadsAnUnknownValueOfAnEnumThatMayBeNullAsNull() throws Exception {
        String json = COMPLETE.replace("\"success\"", "\"skipped\"");

        assertThat(LENIENT.readValue(json, Reaction.class).conclusion())
                .as("the generator's fromValue returns null for a value it does not know")
                .isNull();
    }

    // Prevents a caller from dereferencing a field that may be absent or null without NullAway
    // noticing.
    @Test
    void aComponentIsNullableExactlyWhenTheDescriptionLetsItBeAbsentOrNull() {
        Map<String, Boolean> nullable =
                Arrays.stream(Reaction.class.getRecordComponents())
                        .collect(
                                Collectors.toMap(
                                        RecordComponent::getName,
                                        component ->
                                                component
                                                        .getAnnotatedType()
                                                        .isAnnotationPresent(Nullable.class)));

        assertThat(nullable)
                .as("only id and status are required and may not be null")
                .containsExactlyInAnyOrderEntriesOf(
                        Map.of(
                                "id", false,
                                "closedAt", true,
                                "title", true,
                                "plus1", true,
                                "_1", true,
                                "state", true,
                                "conclusion", true,
                                "status", false,
                                "verdict", true));
    }

    // Prevents a caller from reading null from a required enum the description does not let be
    // null.
    @ParameterizedTest
    @MethodSource("readings")
    void aNullInARequiredEnumThatMayNotBeNullFailsByItsName(ObjectMapper reading) {
        String json = COMPLETE.replace("\"completed\"", "null");

        assertThatExceptionOfType(JsonProcessingException.class)
                .as("the description does not let status be null")
                .isThrownBy(() -> reading.readValue(json, Reaction.class))
                .withMessageContaining("status may not be null");
    }

    // Prevents a forge's answer that the description allows, a required enum set to null, from
    // failing to read, and its absence from passing.
    @ParameterizedTest
    @MethodSource("readings")
    void aRequiredEnumThatMayBeNullPassesAsNullButNotWhenMissing(ObjectMapper reading)
            throws Exception {
        assertThat(
                        reading.readValue(COMPLETE.replace("\"approved\"", "null"), Reaction.class)
                                .verdict())
                .as("verdict is required but its type allows null")
                .isNull();
        assertThatExceptionOfType(JsonProcessingException.class)
                .as("being nullable does not make a required enum optional")
                .isThrownBy(
                        () ->
                                reading.readValue(
                                        COMPLETE.replace(", \"verdict\": \"approved\"", ""),
                                        Reaction.class))
                .withMessageContaining("'verdict'");
    }

    // Prevents NullAway from silently skipping the generated records, whose @Nullable only counts
    // in a @NullMarked package.
    @Test
    void theGeneratedPackageIsNullMarked() {
        assertThat(Reaction.class.getPackage().isAnnotationPresent(NullMarked.class))
                .as("the generator's package-info.java marks the package")
                .isTrue();
    }

    // Prevents GitHub's reactions from being lost or written back under names the forge does not
    // know.
    @Test
    void jsonNamesThatAreNotJavaNamesAreReadAndWrittenBack() throws Exception {
        Reaction reaction = STRICT.readValue(COMPLETE, Reaction.class);

        assertThat(reaction.plus1()).as("GitHub's \"+1\" reaction").isEqualTo(3);
        assertThat(reaction._1()).as("GitHub's \"-1\" reaction").isEqualTo(1);
        assertThat(STRICT.readTree(STRICT.writeValueAsString(reaction)))
                .as("writing the record gives the forge's own names back")
                .isEqualTo(STRICT.readTree(COMPLETE));
    }

    // Prevents a list whose items the description lets be null, such as a table's cells, from
    // refusing a null item when its record is made.
    @Test
    void aListWhoseItemsMayBeNullKeepsANullItemInAnUnmodifiableCopy() {
        var cells = new java.util.ArrayList<@Nullable Object>(Arrays.asList("a", null, 1));
        var notes = new java.util.ArrayList<@Nullable String>(Arrays.asList("n", null));

        var table = new Table(java.util.List.of(cells), notes, null);
        cells.add("later");
        notes.add("later");

        assertThat(table.rows().get(0))
                .as("a cell may be null, and the row is a copy")
                .containsExactly("a", null, 1);
        assertThat(table.notes())
                .as("a note may be null, and the list is a copy")
                .containsExactly("n", null);
        assertThatExceptionOfType(UnsupportedOperationException.class)
                .as("a row cannot be changed")
                .isThrownBy(() -> table.rows().get(0).clear());
        assertThatExceptionOfType(UnsupportedOperationException.class)
                .as("the rows cannot be changed")
                .isThrownBy(() -> table.rows().clear());
        assertThatExceptionOfType(UnsupportedOperationException.class)
                .as("the notes cannot be changed")
                .isThrownBy(() -> table.notes().clear());
    }

    // Prevents a list whose items the description does not let be null from taking one.
    @Test
    void aListWhoseItemsMayNotBeNullRefusesANullItem() {
        var labels = Arrays.asList("x", null);

        assertThatExceptionOfType(NullPointerException.class)
                .as("a label may not be null, and the failure names the field")
                .isThrownBy(() -> new Table(java.util.List.of(), null, labels))
                .withMessage("labels may not hold null");
    }

    // Prevents a record from changing after it was made, when a caller goes on using the set, map
    // or list it gave, or changes what the record gives back. It holds one field of each shape the
    // template copies: a set, a map, a list of maps and a list of lists.
    @Test
    void aRecordKeepsWhatItWasMadeWithWhenTheCallerChangesItsCollections() {
        var tags = new LinkedHashSet<>(Set.of("a"));
        var counts = new LinkedHashMap<>(Map.of("a", 1));
        var inner = new LinkedHashMap<>(Map.of("a", "b"));
        var item = new ArrayList<Map<String, String>>(List.of(inner));
        var row = new ArrayList<>(List.of("a"));
        var names = new ArrayList<List<String>>(List.of(row));

        var shapes = new Shapes(tags, counts, item, names);
        tags.add("later");
        counts.put("later", 2);
        inner.put("later", "c");
        item.add(Map.of());
        row.add("later");
        names.add(List.of());

        var labels = new ArrayList<>(List.of("a"));
        var table = new Table(List.of(), null, labels);
        labels.add("later");

        assertThat(table.labels()).as("the plain list").containsExactly("a");
        assertThat(shapes.tags()).as("the set").containsExactly("a");
        assertThat(shapes.counts()).as("the map").isEqualTo(Map.of("a", 1));
        assertThat(shapes.item()).as("the list of maps").isEqualTo(List.of(Map.of("a", "b")));
        assertThat(shapes.names()).as("the list of lists").isEqualTo(List.of(List.of("a")));
        for (ThrowingCallable change :
                List.<ThrowingCallable>of(
                        () -> table.labels().clear(),
                        () -> shapes.tags().clear(),
                        () -> shapes.counts().clear(),
                        () -> shapes.item().clear(),
                        () -> shapes.item().get(0).clear(),
                        () -> shapes.names().clear(),
                        () -> shapes.names().get(0).clear())) {
            assertThatExceptionOfType(UnsupportedOperationException.class).isThrownBy(change);
        }
    }

    // Prevents a set from losing the order a forge gave its items in, which Jackson keeps only for
    // a
    // type that has an order: these items come back sorted from a plain hash set.
    @ParameterizedTest
    @MethodSource("readings")
    void aSetKeepsTheOrderItWasReadIn(ObjectMapper reading) throws Exception {
        String json = "{\"tags\": [\"c\", \"a\", \"d\", \"b\"]}";

        assertThat(reading.readValue(json, Shapes.class).tags())
                .as("in a record")
                .containsExactly("c", "a", "d", "b");
        assertThat(reading.readValue(json, Permissions.class).getTags())
                .as("in a class")
                .containsExactly("c", "a", "d", "b");
    }

    // Prevents a null item from failing without a word of which field held it.
    @Test
    void aNullItemIsRefusedByItsFieldsName() {
        var nothing = new ArrayList<@Nullable String>(Arrays.asList("a", null));

        refused("tags", () -> new Shapes(new LinkedHashSet<>(nothing), null, null, null));
        refused("item", () -> new Shapes(null, null, Arrays.asList(Map.of(), null), null));
        refused("names", () -> new Shapes(null, null, null, Arrays.asList(List.of(), null)));
        refused("names", () -> new Shapes(null, null, null, List.of(nothing)));
    }

    private static void refused(String field, ThrowingCallable made) {
        assertThatExceptionOfType(NullPointerException.class)
                .isThrownBy(made)
                .withMessage(field + " may not hold null");
    }
}
