package org.fuin.porelo.forge.github;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.Look;
import org.fuin.porelo.forge.github.GitHubGraphQl.StateReason;
import org.fuin.porelo.forge.github.GitHubGraphQl.Written;
import org.jspecify.annotations.Nullable;

/**
 * The board steps the issue recorder makes beside its operations, each a recording of its own: a
 * poll's look, a write that reads its items back, and the REST item list's page tags across a
 * removal and an add. The live run and the offline replay make the same calls through these.
 */
final class GitHubBoardSteps {
    private GitHubBoardSteps() {}

    /** The recordings these steps write, each under its own name. */
    static final List<String> NAMES =
            List.of(
                    "look",
                    "changeIssuesReadBack",
                    "projectItemsPageTags",
                    "projectItemsCursorGone");

    /** Small enough that the recording's board of five items reads as three pages. */
    static final int PAGE_SIZE = 2;

    /** The number the read-back step writes, which no earlier operation sets. */
    static final double READ_BACK_NUMBER = 5;

    /** What GitHub answers each page once an item of the first page is gone, as measured. */
    static final List<Integer> AFTER_REMOVAL = List.of(200, 304, 304);

    /** What GitHub answers each page once that issue is on the board again, as measured. */
    static final List<Integer> AFTER_ADD = List.of(304, 304, 200);

    /**
     * What the look asks: the project, the recording's two repositories and one it does not hold,
     * one known issue and one unknown.
     */
    record LookContext(
            String projectId,
            List<String> repositories,
            String unknownRepository,
            String knownIssueId,
            String unknownIssueId) {
        LookContext {
            repositories = List.copyOf(repositories);
        }

        List<String> asked() {
            List<String> asked = new ArrayList<>(repositories);
            asked.add(unknownRepository);
            return asked;
        }
    }

    static Look look(GitHubGraphQl graphql, String token, LookContext c) {
        return graphql.look(
                token, c.projectId(), c.asked(), List.of(c.knownIssueId(), c.unknownIssueId()));
    }

    /**
     * What the read-back write changes: a number on an item, an issue closed, another's labels and
     * a sub-issue added, each of its own target.
     */
    record ReadBackContext(
            String projectId,
            String itemId,
            String numberFieldId,
            String closedIssueId,
            String labeledIssueId,
            String labelId,
            String parentId,
            String subId) {}

    static List<ItemChange> readBackChanges(ReadBackContext c) {
        return List.of(
                new ItemChange.Value(
                        FieldValue.number(c.itemId(), c.numberFieldId(), READ_BACK_NUMBER)),
                new ItemChange.Close(c.closedIssueId(), StateReason.COMPLETED),
                new ItemChange.Labels(c.labeledIssueId(), List.of(c.labelId())),
                new ItemChange.AddSub(c.parentId(), c.subId(), false));
    }

    static Written readBack(GitHubGraphQl graphql, String token, ReadBackContext c) {
        return graphql.changeIssuesReadBack(token, c.projectId(), readBackChanges(c));
    }

    /**
     * The REST item list read page by page three times: first without tags, then with those tags
     * after the first page's first item was taken off the board, then with the tags of the second
     * read after its issue was put back. The cursors are the {@code after} each page was read with,
     * the first null, as GitHub's {@code Link} named them; a recording drops a link's query.
     *
     * @param removedPage the page, from 1, that held the removed item
     * @param removedItemId the removed item's node id
     * @param removedContentId its issue's node id, put back on the board
     * @param addedItemId the item GitHub made for the issue put back
     */
    record PagesContext(
            String owner,
            int projectNumber,
            String projectId,
            int perPage,
            List<Long> fieldIds,
            // The first page is read with no cursor, which the strict reader otherwise refuses.
            @com.fasterxml.jackson.annotation.JsonSetter(
                            contentNulls = com.fasterxml.jackson.annotation.Nulls.SET)
                    List<@Nullable String> cursors,
            int removedPage,
            String removedItemId,
            String removedContentId,
            String addedItemId,
            List<String> tagsRead,
            List<Integer> statusesAfterRemoval,
            List<String> tagsAfterRemoval,
            List<Integer> statusesAfterAdd) {
        PagesContext {
            fieldIds = List.copyOf(fieldIds);
            // A list copy refuses null, and the first cursor is null.
            cursors = java.util.Collections.unmodifiableList(new ArrayList<>(cursors));
            tagsRead = List.copyOf(tagsRead);
            statusesAfterRemoval = List.copyOf(statusesAfterRemoval);
            tagsAfterRemoval = List.copyOf(tagsAfterRemoval);
            statusesAfterAdd = List.copyOf(statusesAfterAdd);
        }
    }

    /**
     * The second page read at the cursor that names the first page's last item, before and after
     * that item was taken off the board: once with the tag of the first read, once without.
     *
     * @param cursor the {@code after} of the second page, naming the removed item
     * @param removedItemId the first page's last item, taken off the board
     * @param removedContentId its issue's node id
     * @param pageItems the second page's items, by node id, as first read
     * @param pageTag the second page's tag, as first read
     * @param statusWithTag what the second page answered with its tag once the item was gone
     * @param statusWithout what it answered without a tag
     * @param itemsWithout the items it answered without a tag
     * @param tagWithout the tag it answered without a tag
     * @param nextWithout whether that answer named a next page
     */
    record CursorGoneContext(
            String owner,
            int projectNumber,
            String projectId,
            int perPage,
            List<Long> fieldIds,
            String cursor,
            String removedItemId,
            String removedContentId,
            List<String> pageItems,
            String pageTag,
            int statusWithTag,
            int statusWithout,
            List<String> itemsWithout,
            String tagWithout,
            boolean nextWithout) {
        CursorGoneContext {
            fieldIds = List.copyOf(fieldIds);
            pageItems = List.copyOf(pageItems);
            itemsWithout = List.copyOf(itemsWithout);
        }
    }

    static List<String> ids(CursorPage<ProjectItemSummary> page) {
        return page.items().stream().map(ProjectItemSummary::id).toList();
    }

    /** One page of the item list, read with the tag given or none. */
    static Conditional<CursorPage<ProjectItemSummary>> page(
            GitHubClient client,
            String token,
            String owner,
            int projectNumber,
            int perPage,
            List<Long> fieldIds,
            @Nullable String cursor,
            @Nullable String tag) {
        return client.projectItemsIfChanged(
                token, owner, projectNumber, cursor, perPage, fieldIds, tag);
    }

    /** Every page at its cursor, each with the tag in its place. */
    static List<Conditional<CursorPage<ProjectItemSummary>>> pages(
            GitHubClient client,
            String token,
            PagesContext c,
            List<? extends @Nullable String> tags) {
        List<Conditional<CursorPage<ProjectItemSummary>>> read = new ArrayList<>();
        for (int index = 0; index < c.cursors().size(); index++)
            read.add(
                    page(
                            client,
                            token,
                            c.owner(),
                            c.projectNumber(),
                            c.perPage(),
                            c.fieldIds(),
                            c.cursors().get(index),
                            tags.get(index)));
        return read;
    }

    static List<Integer> statuses(List<Conditional<CursorPage<ProjectItemSummary>>> read) {
        return read.stream().map(page -> page.changed() ? 200 : 304).toList();
    }

    static List<String> tags(List<Conditional<CursorPage<ProjectItemSummary>>> read) {
        return read.stream()
                .map(page -> Objects.requireNonNull(page.etag(), "a page's tag"))
                .toList();
    }

    /** The item GitHub saved in a batch's single part. */
    static String saved(Batch<String> batch, String what) {
        var outcome = batch.outcomes().getFirst();
        if (batch.outcomes().size() != 1 || outcome.value() == null)
            throw new IllegalStateException(what + " was not saved: " + outcome.error());
        return Objects.requireNonNull(outcome.value());
    }
}
