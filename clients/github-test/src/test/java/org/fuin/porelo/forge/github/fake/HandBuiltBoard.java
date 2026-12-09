package org.fuin.porelo.forge.github.fake;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;

/**
 * A small board built by hand, so the control tests need no generator: one repository {@code
 * fake-org/one} with issues #1 to #3, the first two on the board, and a status field with the
 * options Todo and Done.
 */
final class HandBuiltBoard {
    static final Instant START = Instant.parse("2026-01-01T00:00:00Z");

    private HandBuiltBoard() {}

    static Board make() {
        Board board = new Board("fake-org", 1, Clock.fixed(START, ZoneOffset.UTC));
        board.change(
                b -> {
                    long fieldId = b.next();
                    Board.Field status =
                            new Board.Field(
                                    Board.nodeId("PVTSSF", fieldId),
                                    fieldId,
                                    Edits.STATUS,
                                    "SINGLE_SELECT");
                    status.options.add(new Board.Option("opt-todo", "Todo", "GRAY", ""));
                    status.options.add(new Board.Option("opt-done", "Done", "GREEN", ""));
                    b.fields.add(status);
                    long repoId = b.next();
                    Board.Repo repo =
                            new Board.Repo(Board.nodeId("R", repoId), repoId, "fake-org", "one");
                    b.repos.put(repo.id, repo);
                    for (int number = 1; number <= 3; number++) {
                        long issueId = b.next();
                        Board.Issue issue =
                                new Board.Issue(
                                        Board.nodeId("I", issueId),
                                        issueId,
                                        number,
                                        repo,
                                        "Issue " + number,
                                        "",
                                        START);
                        repo.lastNumber = number;
                        b.issues.put(issue.id, issue);
                        if (number <= 2) {
                            long itemId = b.next();
                            b.items.add(
                                    new Board.Item(
                                            Board.nodeId("PVTI", itemId), itemId, issue.id, START));
                        }
                    }
                });
        return board;
    }

    static Board.Issue issue(Board board, int number) {
        for (Board.Issue issue : board.issues.values()) if (issue.number == number) return issue;
        throw new AssertionError("No issue #" + number);
    }
}
