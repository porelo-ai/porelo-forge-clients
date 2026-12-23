package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

import java.net.http.HttpClient;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import org.fuin.porelo.forge.github.Batch;
import org.fuin.porelo.forge.github.GitHubGraphQl;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectField;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItem;
import org.fuin.porelo.forge.github.Strictness;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.junit.jupiter.api.Test;

/** A generated board with the fields a program maps by name. */
class NamedFieldsTest {
    private static final String TOKEN = "synthetic-access-token";

    private static final List<FieldSpec> FIELDS =
            List.of(
                    FieldSpec.singleSelect(
                            "Status",
                            "Idea",
                            "Backlog",
                            "Ready",
                            "Implementing",
                            "Review",
                            "Finished",
                            "Rejected"),
                    FieldSpec.singleSelect("Size", "XS", "S", "M", "L", "XL"),
                    FieldSpec.singleSelect("Risk", "harm", "ordinary", "small"),
                    FieldSpec.number("Rank"),
                    FieldSpec.text("Notes"));

    private static Board board() {
        return BoardGenerator.generate(
                "fake-org",
                1,
                BoardShape.small(),
                5,
                Clock.fixed(Instant.parse("2026-06-01T00:00:00Z"), ZoneOffset.UTC),
                FIELDS);
    }

    // Prevents a program that maps the board's fields by name from finding none of its own: the
    // project answers exactly the fields asked for, options in their order.
    @Test
    void theProjectHasTheFieldsNamedWithTheirOptionsInOrder() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);

            List<ProjectField> fields = graphQl.projectFields(TOKEN, "fake-org", 1, null).fields();

            assertThat(fields)
                    .extracting(ProjectField::name, ProjectField::dataType)
                    .containsExactly(
                            org.assertj.core.groups.Tuple.tuple("Status", "SINGLE_SELECT"),
                            org.assertj.core.groups.Tuple.tuple("Size", "SINGLE_SELECT"),
                            org.assertj.core.groups.Tuple.tuple("Risk", "SINGLE_SELECT"),
                            org.assertj.core.groups.Tuple.tuple("Rank", "NUMBER"),
                            org.assertj.core.groups.Tuple.tuple("Notes", "TEXT"));
            assertThat(fields.get(1).options())
                    .extracting(FieldOption::name)
                    .containsExactly("XS", "S", "M", "L", "XL");
        }
    }

    // Prevents named fields from staying empty, so a program's reading of them is never tried:
    // each holds values on some items, a single-select one of its own options.
    @Test
    void itemsHoldValuesOfEveryNamedField() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);
            Map<String, ProjectField> byId =
                    graphQl.projectFields(TOKEN, "fake-org", 1, null).fields().stream()
                            .collect(Collectors.toMap(ProjectField::id, field -> field));
            List<ProjectItem> items = graphQl.projectItems(TOKEN, "fake-org", 1, null, 100).items();

            Map<String, Long> filled =
                    items.stream()
                            .flatMap(item -> item.values().stream())
                            .filter(value -> byId.containsKey(value.fieldId()))
                            .collect(
                                    Collectors.groupingBy(
                                            value -> byId.get(value.fieldId()).name(),
                                            Collectors.counting()));
            assertThat(filled).containsOnlyKeys("Status", "Size", "Risk", "Rank", "Notes");
            assertThat(filled.values()).allSatisfy(count -> assertThat(count).isPositive());
            assertThat(items)
                    .flatExtracting(ProjectItem::values)
                    .filteredOn(value -> byId.get(value.fieldId()).name().equals("Risk"))
                    .allSatisfy(
                            value -> assertThat(value.name()).isIn("harm", "ordinary", "small"));
        }
    }

    // Prevents a save to a named field from being refused as to an unknown field.
    @Test
    void aValueOfANamedFieldIsSaved() throws Exception {
        try (var github = FakeGitHub.start(board(), CostModel.measured())) {
            var graphQl =
                    new GitHubGraphQl(
                            github.base(),
                            new Http(HttpClient.newHttpClient(), HttpObserver.NONE),
                            Strictness.STRICT);
            ProjectField size = graphQl.projectFields(TOKEN, "fake-org", 1, null).fields().get(1);
            ProjectItem item =
                    graphQl.projectItems(TOKEN, "fake-org", 1, null, 1).items().getFirst();

            Batch<String> saved =
                    graphQl.changeIssues(
                            TOKEN,
                            github.board().projectId(),
                            List.of(
                                    new ItemChange.Value(
                                            new FieldValue(
                                                    item.id(),
                                                    size.id(),
                                                    size.options().getLast().id(),
                                                    null,
                                                    null))));

            assertThat(saved.outcomes())
                    .singleElement()
                    .satisfies(o -> assertThat(o.kind()).isEqualTo(Batch.Kind.SAVED));
        }
    }

    // Prevents a board without a status field, which the generator places items by, or with two
    // fields of one name, which no program could map.
    @Test
    void fieldsWithoutAStatusOrWithANameTwiceAreRefused() {
        Clock clock = Clock.systemUTC();
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                BoardGenerator.generate(
                                        "o",
                                        1,
                                        BoardShape.small(),
                                        1,
                                        clock,
                                        List.of(FieldSpec.number("Rank"))));
        assertThatIllegalArgumentException()
                .isThrownBy(
                        () ->
                                BoardGenerator.generate(
                                        "o",
                                        1,
                                        BoardShape.small(),
                                        1,
                                        clock,
                                        List.of(
                                                FieldSpec.singleSelect("Status", "A"),
                                                FieldSpec.number("Rank"),
                                                FieldSpec.text("Rank"))));
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FieldSpec.singleSelect("Size"))
                .withMessageContaining("Size");
    }
}
