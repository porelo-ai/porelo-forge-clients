package org.fuin.porelo.forge.github;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.github.GitHubGraphQl.CreatedIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldOptions;
import org.fuin.porelo.forge.github.GitHubGraphQl.FieldValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueBoard;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueClose;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueNumber;
import org.fuin.porelo.forge.github.GitHubGraphQl.IssueRef;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemChange;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemLimits;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemStamps;
import org.fuin.porelo.forge.github.GitHubGraphQl.ItemValue;
import org.fuin.porelo.forge.github.GitHubGraphQl.ListPage;
import org.fuin.porelo.forge.github.GitHubGraphQl.Look;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewComment;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewIssue;
import org.fuin.porelo.forge.github.GitHubGraphQl.NewOption;
import org.fuin.porelo.forge.github.GitHubGraphQl.OpenIssueIds;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectFields;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItemValues;
import org.fuin.porelo.forge.github.GitHubGraphQl.ProjectItems;
import org.fuin.porelo.forge.github.GitHubGraphQl.StatusChanges;
import org.jspecify.annotations.Nullable;

/**
 * The GitHub GraphQL calls a caller makes for an organization project's board and its issues, as
 * {@link GitHubGraphQl} makes them. A caller depends on this interface and mocks it in its tests,
 * so it never sees GitHub's wire format; every call fails with a {@link GitHubException} whose
 * {@link GitHubException#kind()} says what the failure means.
 */
public interface GitHubProjects {

    /**
     * Returns the same calls, each ending by the deadline: a request's timeout is cut to the time
     * left, and none is sent once it passed, so one budget covers several calls.
     */
    GitHubProjects within(Instant deadline);

    /**
     * Returns a copy with this bound on successful JSON answers, keeping every other setting,
     * including the deadline.
     *
     * @param mostAnswerBytes the most bytes a successful JSON answer may have
     * @throws IllegalArgumentException if the bound is not positive or exceeds {@link
     *     GitHubClient#DEFAULT_MOST_ANSWER_BYTES}
     */
    GitHubProjects withMostAnswerBytes(int mostAnswerBytes);

    /**
     * Reads an organization project's id, title, last change and a page of its fields, each
     * single-select field with its options.
     *
     * @param after the cursor of the page of fields to read, null for the first
     */
    ProjectFields projectFields(
            String token, String org, int projectNumber, @Nullable String after);

    /**
     * Reads a page of {@value GitHubGraphQl#MAX_ITEMS} of an organization project's items, each
     * with its issue and its field values; an item that is a draft or a pull request has no issue.
     *
     * @param after the cursor of the page to read, null for the first
     */
    ProjectItems projectItems(String token, String org, int projectNumber, @Nullable String after);

    /**
     * Reads a page of an organization project's items, as {@link #projectItems(String, String, int,
     * String)} does, of the size given. A page GitHub ends for the resources it used fails with
     * {@link GitHubException#resourceLimited()}, and a smaller one may pass.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     */
    ProjectItems projectItems(
            String token, String org, int projectNumber, @Nullable String after, int first);

    /**
     * Reads a page of an organization project's items, as {@link #projectItems(String, String, int,
     * String, int)} does, with each issue's and item's nested lists at the sizes given; a smaller
     * size costs GitHub less, and every list says whether more follow.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     * @param limits how many of each nested list the page takes
     */
    ProjectItems projectItems(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            ItemLimits limits);

    /**
     * Reads a page of those of an organization project's items that GitHub's filter selects, as
     * {@link #projectItems(String, String, int, String, int)} does; the total counts only the
     * selected items, and each filter has its own cursors.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     * @param query GitHub's item filter, passed unchanged, such as {@code repo:<owner>/<name>} or
     *     {@code updated:>=<YYYY-MM-DD>}; null for every item. GitHub refuses no filter: one it
     *     does not understand, or one naming an unknown repository, answers no items and no error
     */
    ProjectItems projectItems(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            @Nullable String query);

    /**
     * Reads a page of those of an organization project's items that GitHub's filter selects, with
     * each issue's and item's nested lists at the sizes given, as {@link #projectItems(String,
     * String, int, String, int, ItemLimits)} and {@link #projectItems(String, String, int, String,
     * int, String)} do.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     * @param limits how many of each nested list the page takes
     * @param query GitHub's item filter, passed unchanged, such as {@code repo:<owner>/<name>} or
     *     {@code updated:>=<YYYY-MM-DD>}; null for every item. GitHub refuses no filter: one it
     *     does not understand, or one naming an unknown repository, answers no items and no error
     */
    ProjectItems projectItems(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            ItemLimits limits,
            @Nullable String query);

    /**
     * Reads a page of an organization project's items with only what tells whether one changed:
     * each item's id, whether GitHub archived it and when it changed, and for an issue its id, when
     * it changed and, when asked, its first 100 sub-issues and blockers, whose counts say whether a
     * list was cut. A page GitHub ends for the resources it used fails with {@link
     * GitHubException#resourceLimited()}, and a smaller one may pass.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     * @param query GitHub's item filter, passed unchanged, as {@link #projectItems(String, String,
     *     int, String, int, String)} takes it; null for every item
     * @param relations whether to read each issue's sub-issues and blockers; without them both are
     *     null on every stamp
     */
    ItemStamps projectItemStamps(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            @Nullable String query,
            boolean relations);

    /**
     * Reads a page of an organization project's items with their field values alone: each item's
     * id, whether GitHub archived it and when it changed, and for an issue its id and repository,
     * none of the issue's own content. A page GitHub ends for the resources it used fails with
     * {@link GitHubException#resourceLimited()}, and a smaller one may pass.
     *
     * @param after the cursor of the page to read, null for the first
     * @param first how many items the page holds, 1 to {@value GitHubGraphQl#MAX_ITEMS}
     * @param fieldValues how many field values each item takes, 1 to 100
     * @param query GitHub's item filter, passed unchanged, as {@link #projectItems(String, String,
     *     int, String, int, String)} takes it; null for every item
     */
    ProjectItemValues projectItemValues(
            String token,
            String org,
            int projectNumber,
            @Nullable String after,
            int first,
            int fieldValues,
            @Nullable String query);

    /**
     * Reads a page of a repository's open issue node ids alone, in GitHub's order of the issues'
     * creation, with how many issues are open. A repository GitHub does not know or the token
     * cannot see fails the read.
     *
     * @param repository the repository, {@code owner/name}
     * @param after the cursor of the page to read, null for the first
     * @param first how many ids the page holds, 1 to {@value GitHubGraphQl#MAX_OPEN_ISSUE_IDS}
     */
    OpenIssueIds openIssueIds(String token, String repository, @Nullable String after, int first);

    /**
     * Reads issues by their node ids, each with its item and field values in the given project. An
     * id GitHub does not know, or one of no issue, reads as null in its place.
     *
     * @param issueIds one to {@value GitHubGraphQl#MAX_ISSUES} distinct issue node ids
     */
    IssueBoard issueBoard(String token, List<String> issueIds, String projectId);

    /**
     * Reads issues by repository and number in one query, each with its item and field values in
     * the given project, as {@link #issueBoard} reads them by id. A repository or number GitHub
     * does not know or the token cannot see, or the number of a pull request, reads as null in its
     * place.
     *
     * @param issues one to {@value GitHubGraphQl#MAX_ISSUES} distinct issues
     */
    IssueBoard issueBoardByNumber(String token, List<IssueNumber> issues, String projectId);

    /**
     * Reads in one query whether anything a poll watches has changed: the project's last change,
     * item count and first page of fields with their options, each repository's count of open
     * issues and when its newest issue of any state changed, and each issue's last change and
     * state. A repository GitHub does not know or the token cannot see is absent from the answer,
     * and so is an id of no issue or one GitHub does not know.
     *
     * @param projectId the project's node id
     * @param repositories 0 to {@value GitHubGraphQl#MAX_LOOK_REPOSITORIES} distinct repositories,
     *     each {@code owner/name}
     * @param issueIds 0 to {@value GitHubGraphQl#MAX_ISSUES} distinct issue node ids
     */
    Look look(String token, String projectId, List<String> repositories, List<String> issueIds);

    /**
     * Adds issues to a project in one mutation; each saved part is the new item's id.
     *
     * @param contentIds one to {@value GitHubGraphQl#MAX_BATCH} distinct issue node ids
     */
    Batch<String> addProjectItems(String token, String projectId, List<String> contentIds);

    /**
     * Takes items off a project in one mutation; each item's issue stays in its repository. Each
     * saved part is the deleted item's id, which must be the one sent in that place.
     *
     * @param itemIds one to {@value GitHubGraphQl#MAX_BATCH} distinct project item node ids
     */
    Batch<String> deleteProjectItems(String token, String projectId, List<String> itemIds);

    /**
     * Sets or clears several field values of a project's items in one mutation; each saved part is
     * the item's id.
     *
     * @param values one to {@value GitHubGraphQl#MAX_FIELD_WRITES}, no two for the same item and
     *     field
     */
    Batch<String> setFieldValues(String token, String projectId, List<FieldValue> values);

    /**
     * Writes changes of any kind in one mutation; each saved part is the item's id for a {@link
     * ItemChange.Value} and a {@link ItemChange.Position}, the new item's id for a {@link
     * ItemChange.AddToBoard}, the new comment's id for a {@link ItemChange.Comment}, the parent's
     * for a {@link ItemChange.SubOrder}, and the {@code issueId} for every other. GitHub runs the
     * changes in the list's order, and one it refuses stops none after it. A link already in place
     * is refused by GitHub like any other bad one, and removing one that is not there is saved.
     * After a failed call some parts may stand, so a caller reads each one back before sending it
     * again.
     *
     * @param changes one to {@value GitHubGraphQl#MAX_ITEM_CHANGES}, weighing at most {@value
     *     GitHubGraphQl#MAX_REQUEST_WEIGHT}, no two of one target: an item's field, its place or
     *     the content added; an issue's text, assignees, labels, type or state (closed or
     *     reopened); a blocked and blocking issue; a parent and sub-issue, linked or placed
     */
    Batch<String> changeItems(String token, String projectId, List<ItemChange> changes);

    /**
     * Writes any number of changes of any kind, in the order given, as requests of {@link
     * #changeItems} sent one after the other, each holding as many changes as {@value
     * GitHubGraphQl#MAX_ITEM_CHANGES} and {@value GitHubGraphQl#MAX_REQUEST_WEIGHT} allow, and
     * answers one outcome per change in that order. GitHub goes on past a refused part, so a change
     * that needs an earlier one to stand goes into a later call. Every change is checked before the
     * first request; once one was sent, the call does not throw. A request GitHub refuses whole
     * makes its parts {@link Batch.Kind#REFUSED} and the next request is sent, unless GitHub
     * refused the token. An answer with no data is a refusal only when an error names a type, a
     * path, a place in the document or a code in {@code extensions}; any other may have been
     * applied in part and reads {@link Batch.Kind#UNKNOWN}. A request refused while it is written
     * reads {@link Batch.Kind#NOT_SENT}. One that meets the rate limit, fails after it was sent, an
     * interrupt included, or is not sent stops the call, its parts reading {@link
     * Batch.Kind#RATE_LIMITED}, {@link Batch.Kind#UNKNOWN} or {@link Batch.Kind#NOT_SENT} and every
     * later part {@link Batch.Kind#NOT_SENT}, as does a request the client's deadline leaves less
     * than 10 s for. A part reading unknown is read back before it is sent again; a comment sent
     * again is a second comment.
     *
     * @param changes one or more, no two of one target, as {@link #changeItems} names them
     */
    Batch<String> changeIssues(String token, String projectId, List<ItemChange> changes);

    /**
     * Makes the changes as {@link #changeIssues} does, and answers each saved part with the project
     * item it changed, as a page of items reads it, and the project's last change. A part saved
     * reads null when it reads nothing back: a comment, an item's place, or an issue with no item
     * on the project among its first {@value ProjectBoard#READ_BACK_PROJECTS} projects. A part
     * GitHub answered without its payload reads {@link Batch.Kind#UNKNOWN}.
     *
     * @param changes one or more, no two of one target
     */
    GitHubGraphQl.Written changeIssuesReadBack(
            String token, String projectId, List<ItemChange> changes);

    /**
     * Replaces a single-select field's options with the given ones, in their order. GitHub gives
     * every option a new id, one whose name stays included, so a caller takes the ids from the
     * answer.
     *
     * @param options one to {@value GitHubGraphQl#MAX_OPTIONS}, no name twice
     */
    FieldOptions setFieldOptions(String token, String fieldId, List<NewOption> options);

    /**
     * Reads a page of 100 of an issue's moves on a project's own {@code Status} field, oldest
     * first. A change of any other single-select field appears in no timeline.
     *
     * @param after the cursor of the page to read, null for the first
     */
    StatusChanges statusChanges(String token, String issueId, @Nullable String after);

    /**
     * Reads the rest of an issue's labels, 100 a page, from the cursor its last page gave.
     *
     * @param issueId the issue's node id
     * @param after the cursor, as a {@code labelsPage} or the last page names it
     */
    ListPage<String> issueLabels(String token, String issueId, @Nullable String after);

    /**
     * Reads the rest of an issue's sub-issues, 100 a page, from the cursor its last page gave.
     *
     * @param issueId the issue's node id
     * @param after the cursor, as the issue's {@code subIssues} or the last page names it
     */
    ListPage<IssueRef> issueSubIssues(String token, String issueId, @Nullable String after);

    /**
     * Reads the rest of the issues an issue is blocked by, 100 a page, from the cursor its last
     * page gave.
     *
     * @param issueId the issue's node id
     * @param after the cursor, as the issue's {@code blockedBy} or the last page names it
     */
    ListPage<IssueRef> issueBlockedBy(String token, String issueId, @Nullable String after);

    /**
     * Reads the rest of a project item's single-select, text and number values, 100 a page, from
     * the cursor its last page gave.
     *
     * @param itemId the item's node id
     * @param after the cursor, as a {@code valuesPage} or the last page names it
     */
    ListPage<ItemValue> itemValues(String token, String itemId, @Nullable String after);

    /**
     * Creates several issues, in repositories of one owner, in one mutation.
     *
     * @param issues one to {@value GitHubGraphQl#MAX_BATCH}
     */
    Batch<CreatedIssue> createIssues(String token, List<NewIssue> issues);

    /**
     * Closes several issues in one mutation, each with its reason; each saved part is the issue's
     * node id.
     *
     * @param closes one to {@value GitHubGraphQl#MAX_CLOSES}, no issue twice
     */
    Batch<String> closeIssues(String token, List<IssueClose> closes);

    /**
     * Reopens several issues in one mutation; each saved part is the issue's node id.
     *
     * @param issueIds one to {@value GitHubGraphQl#MAX_CLOSES} distinct issue node ids
     */
    Batch<String> reopenIssues(String token, List<String> issueIds);

    /**
     * Adds several comments in one mutation, on issues or pull requests; each saved part is the new
     * comment's node id. A comment sent again is a second comment, so a caller retrying after a
     * failed call reads the comments first.
     *
     * @param comments one to {@value GitHubGraphQl#MAX_COMMENTS}
     */
    Batch<String> addComments(String token, List<NewComment> comments);

    /**
     * Reads issues' comments by their node ids: the newest 100 of each in one query, then each
     * issue's older ones, 100 a request, until none is left. An id GitHub does not know, or one of
     * no issue, is left out.
     *
     * @param issueIds one to {@value GitHubGraphQl#MAX_COMMENT_READS} distinct issue node ids
     * @return each issue's whole comments, oldest first, in the order of the ids
     */
    Map<String, List<IssueComment>> issueComments(String token, List<String> issueIds);
}
