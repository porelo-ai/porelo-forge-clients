package org.fuin.porelo.forge.github.fake;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;
import static org.assertj.core.api.Assertions.assertThatNoException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.function.UnaryOperator;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

/** The upper bounds of a shape, so a shape file cannot exhaust memory or overflow a count. */
class ShapeBoundsTest {
    /**
     * The largest counts the bounds allow, with bodies and comments small enough that the board's
     * estimated size stays within its bound.
     */
    private static BoardShape largest() {
        return new BoardShape(
                1_000,
                200_000,
                0,
                1_000_000,
                0.5,
                1_000,
                100,
                0.5,
                200,
                100,
                0,
                Map.of(50, 100, 90, 200, 99, 300),
                BoardShape.MOST_TITLE_BYTES,
                100,
                100);
    }

    private static BoardShape with(UnaryOperator<Object[]> change) {
        BoardShape base = largest();
        Object[] parts = {
            base.repositories(),
            base.items(),
            base.drafts(),
            base.issuesOffBoard(),
            base.closedShare(),
            base.stories(),
            base.subIssuesPerStory(),
            base.blockedShare(),
            base.labelsPerRepository(),
            base.labelsPerIssue(),
            base.commentsPerIssue(),
            base.bodyBytes(),
            base.titleBytes(),
            base.statusOptions(),
            base.extraFields()
        };
        Object[] p = change.apply(parts);
        @SuppressWarnings("unchecked")
        Map<Integer, Integer> body = (Map<Integer, Integer>) p[11];
        return new BoardShape(
                (int) p[0],
                (int) p[1],
                (int) p[2],
                (int) p[3],
                (double) p[4],
                (int) p[5],
                (double) p[6],
                (double) p[7],
                (int) p[8],
                (double) p[9],
                (double) p[10],
                body,
                (int) p[12],
                (int) p[13],
                (int) p[14]);
    }

    private static Arguments past(String what, int index, Object value) {
        return Arguments.of(
                what,
                (UnaryOperator<Object[]>)
                        parts -> {
                            parts[index] = value;
                            return parts;
                        });
    }

    static Stream<Arguments> refused() {
        return Stream.of(
                past("repositories", 0, 1_001),
                past("items", 1, 200_001),
                past("issues off the board", 3, 1_000_001),
                past("labels per repository", 8, 201),
                past("status options", 13, 101),
                past("extra fields", 14, 101),
                past("sub-issues per story", 6, 100.5),
                past("labels per issue", 9, 100.5),
                past("comments per issue", 10, 100.5),
                past("a NaN share", 4, Double.NaN),
                past("an infinite share", 7, Double.POSITIVE_INFINITY),
                past("a NaN mean", 6, Double.NaN),
                past("an infinite mean", 9, Double.POSITIVE_INFINITY),
                past("an infinite mean of comments", 10, Double.POSITIVE_INFINITY),
                past("a title's size", 12, BoardShape.MOST_TITLE_BYTES + 1),
                past("a body's size", 11, Map.of(50, 1, 90, 2, 99, BoardShape.MOST_BODY_BYTES + 1)),
                past("a negative body size", 11, Map.of(50, -1)),
                past("a body percentile not read", 11, Map.of(50, 100, 75, 200)),
                past("stories", 5, BoardShape.MOST_STORIES + 1),
                past("bodies of more than 2 GB", 11, Map.of(50, 10_000, 90, 10_000, 99, 10_000)),
                past("comments of more than 2 GB", 10, 20.0));
    }

    // Prevents a shape from asking for more than memory holds, or for counts whose sums
    // overflow, or from passing NaN, which every comparison lets through.
    @ParameterizedTest(name = "{0}")
    @MethodSource("refused")
    void aShapePastItsBoundsIsRefused(String what, UnaryOperator<Object[]> change) {
        assertThatIllegalArgumentException().isThrownBy(() -> with(change));
    }

    // Prevents the bounds from refusing the largest shape they name, or the shapes tests use.
    @Test
    void theLargestShapeIsTaken() {
        assertThatNoException().isThrownBy(ShapeBoundsTest::largest);
        assertThatNoException().isThrownBy(BoardShape::real);
        assertThatNoException().isThrownBy(BoardShape::large);
        assertThatNoException()
                .as("the largest body at every percentile, on a board of real size")
                .isThrownBy(
                        () ->
                                with(
                                        parts -> {
                                            parts[1] = 3_500;
                                            parts[3] = 0;
                                            parts[11] =
                                                    Map.of(
                                                            50,
                                                            BoardShape.MOST_BODY_BYTES,
                                                            90,
                                                            BoardShape.MOST_BODY_BYTES,
                                                            99,
                                                            BoardShape.MOST_BODY_BYTES);
                                            return parts;
                                        }));
    }

    // Prevents a shape file of any size from being read whole into memory before it is judged.
    @Test
    void aShapeFileAboveOneMegabyteIsRefused(@TempDir Path folder) throws Exception {
        String shape = Raw.JSON.writeValueAsString(BoardShape.small());
        Path exact = folder.resolve("exact.json");
        Files.writeString(exact, shape + " ".repeat(Shapes.MOST_BYTES - shape.length()));
        Path above = folder.resolve("above.json");
        Files.writeString(
                above,
                shape + " ".repeat(Shapes.MOST_BYTES - shape.length() + 1),
                StandardCharsets.UTF_8);

        assertThat(FakeGitHubMain.parse(new String[] {"--shape", exact.toString()}).shape())
                .isEqualTo(BoardShape.small());
        assertThatIllegalArgumentException()
                .isThrownBy(() -> FakeGitHubMain.parse(new String[] {"--shape", above.toString()}))
                .withMessageContaining("1 MB");
    }
}
