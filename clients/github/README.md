# GitHub client

`org.fuin.porelo:porelo-forge-client-github` covers github.com pull requests, reviews, review comments
and replies, check runs, Actions runs, jobs and logs, git refs, the authenticated account, organization
membership and collaborator permissions, an account's profile, SSH keys and signing keys, repositories, forks, a
repository's deploy keys, commits and labels, closing a pull request, the repositories an App installation reaches
and a commit's combined status; and issues, read, created and updated, with their comments, an organization's issue
fields, and sub-issues and blockers, read, added and removed, issues and board items also read only when changed;
and the attachments of issues on github.com, uploaded and downloaded.
GraphQL supplies paged review threads and their resolution, issue writes in batches (create with labels, close,
reopen, comment), an issue's labels, sub-issues and blockers, and an organization project's board: its fields and
their options, read and added, its items with their issues and values, adding items, setting field values and links,
and status changes. GitHub Enterprise Server is reached only through `forWeb` and `forApi` and is not recorded;
webhooks are outside this module. The library uses the caller's JDK `HttpClient` through
[http](../http/README.md), Jackson and JSpecify, and never
depends on Porelo contracts; its REST records are generated from the committed extract.

## Use

```java
HttpClient jdk = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
Http http = new Http(jdk, HttpObserver.NONE);
GitHubClient github = new GitHubClient(URI.create("https://api.github.com/"), http);
Page<PullRequestSimple> open = github.pulls(token, "owner", "repo", "open", 1, 50);
```

- One `GitHubClient` or `GitHubGraphQl` may serve several threads at once: an instance is immutable, and the JDK's
  `HttpClient` may be shared too.
- The base is required. The caller supplies a token per call; requests use Bearer authentication,
  `Accept: application/vnd.github+json` and API version `2026-03-10`.
- A paged list call takes `page` and `perPage` and returns a `Page` with its `items` and `more`, whether a further
  page follows, read from GitHub's `Link` header or an envelope's `total_count`; a full page without a next link is the
  last one. `status` keeps its envelope, which says a commit's `state` and `sha` beside the page, and its `total_count`
  tells the end. Callers advance pages. GraphQL exposes cursors for threads and comments.
- A thread whose lines a later push changed is outdated, as recorded with a comment on lines 2 to 3 of a new file:
  GraphQL answers it with `isOutdated` true, a null `line`, its sides kept, and names neither lines nor a commit. In
  REST its comment has null `line` and `start_line`, while `original_line`, `original_start_line` and
  `original_commit_id` name the lines and the commit commented on, and `commit_id` that same commit, not the pushed
  one. A reply into the thread is accepted; it names the first comment in `in_reply_to_id` and carries the same
  original lines and commits. A resolved outdated thread stays outdated and names its resolver.
- Each comment of a review thread carries its `state`: `PENDING` for a comment of the reading account's own review
  not yet submitted, which GraphQL lists and the REST list of review comments leaves out, else `SUBMITTED`.
- The transport must use `Redirect.NEVER`. Log redirects are followed manually, at most five times;
  authentication stays removed after leaving the base's scheme, host and port. HTTPS never downgrades to HTTP.
- Reading defaults to `Strictness.LENIENT`; `Strictness.STRICT` rejects unknown fields. Both reject missing
  required fields and null collection elements. Nullable enum properties read an unknown value as null in
  either mode; unknown values of non-null enum properties are refused.
- Five calls take no token and send none: `meta`, `profile`, an account's public profile, `userKeys` and
  `signingKeys`, an account's public SSH authentication and signing keys, and `plainKeys`, the lines of the page
  `<login>.keys` beside the API, read from the web base (`https://github.com/` unless the four-argument constructor
  names another), as `text/plain` and up to 256 KiB.
  A missing login is a `GitHubException` with status 404; no failure reads as an empty list.
- `meta` answers what an instance publishes about itself, among it `sshKeys`, the lines of its ssh host keys, and
  `sshKeyFingerprints`, each a SHA-256 digest in base64 without a `SHA256:` before it. GitHub's description requires
  neither, so each is null where the instance names none; a failed read is a `GitHubException`.
- The signed-in account's own keys of both kinds are listed, added and deleted with `ownKeys`, `addKey`,
  `deleteKey`, `ownSigningKeys`, `addSigningKey` and `deleteSigningKey`; GitHub refuses a key it already has, which
  the caller then finds in the list. `orgMembership` reads an account's membership in an organization: an owner
  has role `admin` and state `active`; an invited owner who has not accepted is `pending`. `deployKeys`,
  `addDeployKey` and `deleteDeployKey` list, add (able to write, with an administrator's rights, unless the request
  sets `read_only`) and delete a
  repository's deploy keys. `commits` lists a repository's commits on its default branch; one per page proves a token
  reaches the code. `forks` lists a repository's forks a page at a time, its direct ones as GitHub documents, newest
  first, each with its owner and name and no parent, as recorded with two forks owned by an organization: the asked
  repository is their parent. `fork` forks a repository into the authenticated account or the organization the
  request names, within the repository's own organization under a new name; GitHub answers 202 with the fork and copies its
  content afterwards. Recorded with an organization as the fork's target: asked again under another name, GitHub
  made a second fork under that name and answered it with 202, not the first; asked again under the first fork's
  name, it refused with 403 and `Name already exists on this account`, which reads as `REFUSED`. The first fork's
  commits, read right after its 202, already answered its default branch's commit in each of six runs, of which the
  recording keeps the last; GitHub documents that a fork still being copied may answer 404, 409 or an empty list, and
  none of the six saw one. `pulls` without a sort listed two open pull requests opened in turn, a page of two
  among the open ones, the newest created first; neither was updated after it was opened. `closePull` closes a pull
  request without merging it. `installationRepositories` lists the repositories a GitHub App installation token
  reaches, with their total, as recorded with the App's installation token, a page of one. `userRepositories` lists
  the repositories an account's token reaches a page at a time, its own, those it collaborates on and its
  organizations', each with its addresses, whether it is private and whether the token may push; `permissions` is
  null, never a refusal, when GitHub sends none. As recorded, GitHub names a default branch for an empty repository
  too, so an empty one is told by its git advertisement, not by this call. `repository` and
  `createRepository` read a repository and create one in an organization, and `status` reads a commit's combined
  status with a page of its statuses.
- `issueComments` lists a pull request's general comments, those GitHub keeps on its issue, only those changed since a
  time when one is given; `createIssueComment` writes a plain one. A comment whose answer was lost after sending is
  `WRITE_OUTCOME_UNKNOWN`: it may stand, so a caller looks for it before writing it again.
- `user` is refused with 403 for a GitHub App's installation token.
- `pullCommits` reads a pull request's commits, each with its revision, the author's and committer's accounts as GitHub
  links them, none when it links no account (`null` or an empty object), and GitHub's verdict on its signature in
  `commit.verification`. GitHub's description says the list stops at 250 commits, so a caller that needs more reads the
  branch's commits instead.
- `GitHubGraphQl.mergeCommit` reads the commit a pull request's merge made on its base branch, as GitHub documents it:
  the merge commit, the squashed commit, or the commit a rebase moved the base to; null while the pull request is not
  merged. API version `2026-03-10` no longer sends REST's `merge_commit_sha`, so this is read through GraphQL's
  `mergeCommit`. A missing repository or pull request fails as GitHub answers it. The recorder merges a pull request
  between two branches of its own run, deleted with it, to record this; the merged pull request stays, closed.
- `GitHubException.status()` is the HTTP status GitHub answered with, also for an answer that cannot be decoded, or
  zero when no answer came.
  `delivery()` says whether the request may have reached GitHub: `NOT_SENT`, `SENT_UNANSWERED`, or `ANSWERED`, the
  answer perhaps undecodable or over its bound. The JDK does not say whether bytes left before a failure, so a failure
  after the connection opened counts as sent.
- `answer()` is what GitHub answered to a failed call, as [common](../common/README.md)'s `ForgeAnswer`: status, error
  code, message and the wait it asked for; null when no answer came. `getMessage()` is the client's own sentence and
  that answer in the same format, such as `GitHub request failed: HTTP 404 (Not Found)`. A transport's failure is kept
  as the cause, a copy of the whole chain with class names and stack traces. Every text has the call's credentials
  replaced by `***`. The client logs nothing: a caller logs the exception once, with its causes.
- `rateLimited()` is true on a 429, on a 403 with `x-ratelimit-remaining: 0`, a `Retry-After` or a message naming a
  rate limit, and on a GraphQL answer with an error of type `RATE_LIMITED`, or of type `UNPROCESSABLE` saying "was
  submitted too quickly", past GitHub's limit on new content a minute; any other 403 is a refusal. `rateLimit()` holds
  what the answer said, and `delay()` is its `Retry-After`, else the time until its reset when no request remains,
  else the client's `rateLimitDelay`: with requests left the limit was a secondary one, which the reset does not end.
  `namedDelay()` is the wait GitHub named alone, null where `delay()` falls back to the client's own, so a caller can
  lengthen its pause itself.
- A read, that is a GET and a GraphQL query, is sent again when its connection was lost or never made or GitHub answered
  5xx: at most 4 tries in all, after 1, 2 and 4 s or a longer `Retry-After` up to 60 s, never past `within`'s deadline.
  Within a try the JDK's client may itself send a GET once more whose connection closed without an answer.
  Each page and each step of a job log has its own tries. A write, a timeout, a rate limit, a query too costly for
  GitHub, a download of an attachment and any other failure reach the caller at once. `withRetry` on `GitHubClient` and
  `GitHubGraphQl` takes another `Retry` of [http](../http/README.md), such as `Retry.NONE`, or one that tells the caller
  of each failed try.
- Each request carries the client's `requestTimeout` as its timeout, which holds until the answer's body is read; each
  request of a job log has five times as long. `within` cuts either to its deadline, and
  `GitHubException.deadlineExpired()` says that the deadline ended the call, before the request was sent or while it
  ran, where `kind()` reads as for an outage. Timeout and delay are constructor arguments of `GitHubClient` and
  `GitHubGraphQl`, by default `DEFAULT_REQUEST_TIMEOUT` (60 s) and `DEFAULT_RATE_LIMIT_DELAY` (1 min); the caller
  scales them to its network.
- By default a successful answer is read whole, up to what one Java array holds (about 2 GiB): GitHub names no
  maximum for a commit message, a diff hunk or a project's text value, which many answers carry. A caller of
  `GitHubClient` or `GitHubGraphQl` may set a smaller bound with `withMostAnswerBytes`, which returns a copy keeping
  every other setting, including the deadline; the bound must be positive and at most
  `GitHubClient.DEFAULT_MOST_ANSWER_BYTES`. An error answer is read up to 64 KiB; past a bound the reading stops and the
  failure says `GitHub answer exceeds <n> bytes`, with no part of the answer. The key page stops at 256 KiB. The
  caller's bound does not affect a log: `jobLogs` returns a `JobLog`, read to its end however long and keeping its
  last 1 MiB, with `cut` saying whether it was longer.
- The `HttpObserver` of the `Http` given is told of every request, one without an answer included: its route as GitHub's
  description names it, `/graphql`, `/{username}.keys`, for a job log's store `/{log}` or an attachment's route. The client adds
  `porelo.repository` (`owner/name`) and `porelo.board` (`owner/number`), each `unknown` when GitHub's answer does
  not confirm it, and a GraphQL document's name and cost as `porelo.graphql.operation` and `porelo.graphql.cost`. A
  request whose answer did not arrive carries none of them; one that names its object by node id, or several
  repositories, carries no repository.
- `withListener(Consumer<Exchange>)` of `GitHubClient` or `GitHubGraphQl` returns a copy that tells the listener of
  every answer it reads, REST, GraphQL and the key page alike, a 304, a refusal and an answer past its bound included:
  an `Exchange` with the method, the path without its host or query, the status, the body's bytes as read and the time from
  sending to the end of reading. The client asks for no compression, so the bytes are the body's own; a request that
  got no answer, or was interrupted, is not told. The listener runs on the calling thread before the call returns or
  fails, so from several threads at once when the client serves several. An exception it throws changes no call: it goes
  to the calling thread's uncaught exception handler, so a read still returns its value, a saved write is not reported
  as failed and a refusal keeps its own failure. `within` and
  `withMostAnswerBytes` keep the listener. The interfaces leave it out: the caller sets it where it builds the client.

- `acceptedPermissions()` of a refusal is GitHub's `X-Accepted-GitHub-Permissions` header, such as `issues=write`,
  when it is a plain list of permissions, else null.
- `requestId()` is the answer's `X-GitHub-Request-Id` when it is a plain token, `forgeMessage()` GitHub's own message
  and `forgeDetails()` each REST `errors[]` entry or GraphQL error, all scrubbed of the request's credentials; null and
  empty where GitHub said nothing.
- `forgeErrorTypes()` names each GraphQL error's `type` in GitHub's order, such as `FORBIDDEN` or `NOT_FOUND`, kept
  only when it is a plain word of capitals and underscores; empty for a REST failure and the client's own. As recorded,
  resolving a review thread with a token that holds no right on its repository answers 200 with `resolveReviewThread`
  null and one `NOT_FOUND` error, since the thread is not visible to it: `kind()` is `NOT_FOUND` and
  `forgeErrorTypes()` is `[NOT_FOUND]`.
- The conditional reads `issuesIfChanged`, a repository's issues newest change first, and `projectItemsIfChanged`, an
  organization project's items, send the entity tag the caller last got as `If-None-Match`, none when it gives none; a
  tag that is blank or holds anything but visible ASCII and inner spaces is refused before sending. Each returns a
  `Conditional`: after a 304, `changed` false, no value, and GitHub's tag or else the one sent; after a 200, the value
  and the answer's `ETag` exactly as sent, weak prefix `W/` kept. Both carry the answer's rate limit and `date`,
  GitHub's time from its `Date` header, which a caller takes as the start of its next look, since its own clock may run
  ahead; null when missing or unreadable, and then the next look is not narrowed. Any other status fails as every call
  does.
- The project's items come as a `CursorPage` of `ProjectItemSummary`, whose `after` is the `after` parameter of the
  `Link` header's next link, null on the last page. An item carries its node id, time and whether it is archived; its
  issue's node id, repository, number, time, state and how many sub-issues and blockers (closed ones included) it has;
  and the values of the fields named by their numeric ids (`ProjectField.databaseId`, at most 50; GitHub refuses its
  built-in `Created`, `Updated` and `Closed` there). An item missing a part GitHub always sends fails the page, an
  `Issue` item without its issue included. Only single-select, text and number values are read; a value of another kind
  carries none, so its change is not seen in the values. GraphQL has no ETag, so the board itself is never read
  conditionally. As measured, GitHub sends strong tags, a 304 leaves `x-ratelimit-remaining` as it was, and the items'
  tag changes on any change of an item, its issue, its links or its values; with the fields named, an unchanged board
  mostly answers 304 but at times 200 with a new tag, as it sometimes does without them. A link added moves neither the item's time nor its
  issue's, only the issue's counts.
- `issues` lists a repository's issues newest change first, with `state`, `labels` (left out when none; a blank name
  or one holding a comma is refused, since GitHub splits at commas) and `since`; it lists pull requests too, told by
  `pullRequest`. `issue`, `createIssue` and `updateIssue` read, create and change one; GitHub drops labels in silence
  for an account without push access. Closing is `state` `closed` with `stateReason` `completed` or `not_planned`.
- `labels`, `createLabel`, `updateLabel` and `deleteLabel` list, create, change and delete a repository's labels, each
  with its name, color (six hexadecimal digits without `#`) and description. `updateLabel` and `deleteLabel` take the
  label's name and send it as one path segment, a slash or dot in it encoded, so a name never addresses another path;
  a name with a slash, a space and a dot is recorded. `updateLabel` sends only what the caller gave, a part left
  null not at all; as measured, an issue carrying the label carries it under its new name.
- `issueFields` lists an organization's issue fields, each with its id, name, data type and, for a select field, its
  options, all at once since GitHub pages them not; the token needs the organization's issue-fields permission. An
  issue carries its values in `issueFieldValues`, a select value as its option's id beside `singleSelectOption`'s
  name. `createIssue` and `updateIssue` set them by field id, a select value by its option's name; as measured,
  `updateIssue` with field values replaces every value of the issue, so a caller sends all it keeps, and an update
  without them leaves them as they were.
- `parentIssue`, `subIssues`, `addSubIssue`, `removeSubIssue`, `reprioritizeSubIssue`, `blockedBy`, `addBlockedBy`,
  `removeBlockedBy` and `blocking` name the other issue by its `id`, not its number. `parentIssue` is a 404 for an
  issue without a parent, as for a missing one; `parentIssueUrl` shows it beforehand. A sub-issue and a blocking
  issue may be in another repository of the same owner, as recorded; GraphQL's `subIssues` and `blockedBy` list such
  an issue too, as measured. GitHub's issue list shows a new issue some seconds after it is made.

## Attachments of an issue

```java
Attachment made =
        github.uploadAttachment(token, repositoryId, "shot.png", AttachmentType.PNG, bytes, length);
// Write made.markdown() into the issue's text, then:
DownloadedAttachment got =
        github.downloadAttachment(token, "owner", "repo", 5, made.url(), into);
```

- Both calls work on github.com alone. A client whose API is not exactly `https://api.github.com/` refuses them before
  anything is sent, so another host's token never reaches github.com's upload host.
- **GitHub documents neither the upload nor the signed addresses.** The upload is a `POST` of the bytes to
  `https://uploads.github.com/user-attachments/assets` with the content type, the name and the repository's numeric
  id. It takes the types of `AttachmentType`: PNG, JPEG, GIF, SVG and MP4. No call deletes an uploaded file.
- An uploaded file in a private repository is reached only where GitHub shows it as a picture or a player. The
  download reads the issue's text as HTML and takes the address GitHub signed there, valid for 300 seconds as measured,
  without the token. Otherwise it fails as `ATTACHMENT_NOT_SHOWN`; that read may lag up to a minute behind a change.
- GitHub shows an image written `![name](address)`, also in a list line. It shows a video written `[name](address)`
  only in a paragraph of its own, which may be indented below a list line; `Attachment.markdown` holds the right form.
- A file attached on GitHub's page that is neither an image nor a video has an address under
  `user-attachments/files`, and GitHub gives it to no token. From a public repository it is downloaded without one;
  for a private repository the call is refused, saying so. `AttachmentLink` tells the two forms apart.
- The caller's streams stay the caller's to close. What they throw stops the call and comes back as the cause of an
  `UncheckedIOException`, an `Error` as it is; neither stream is touched after the call returns. A download sets no limit on the bytes: a caller
  that has one throws from its stream. Each transfer has five times the request timeout.
- An `Exchange` names the path `/{attachment}` for the store's signed address, never the address itself.

## Through its interfaces

A caller that must not know GitHub's wire format depends on the interfaces `GitHub` (REST, issues, labels and the
polled project items among them), `GitHubThreads` (GraphQL review threads and merges) and `GitHubProjects` (GraphQL
project boards, their issues and the batched writes), which `GitHubClient` and `GitHubGraphQl` implement, and mocks
them in its tests.

- `GitHubClient.forWeb` takes an instance's web address (`https://github.com/` or an Enterprise Server's root) and
  `forApi` its API address (`https://api.github.com/` or `<root>api/v3/`); each refuses credentials, a query or a
  fragment. A default port, a dot at the host's end and capitals make no other address, and `github.com` and
  `api.github.com` are refused on another port or without https. `webRoot()`, `deviceCodeEndpoint()` and
  `accessTokenEndpoint()` follow from it.
- `GitHubException.kind()` says what a failure means: `CREDENTIAL_REFUSED`, `NOT_FOUND`, `RATE_LIMITED`,
  `WRITE_OUTCOME_UNKNOWN` (a write, a GraphQL mutation among them, sent without a usable answer, or a mutation
  answered with data beside its errors, which may have been applied in part: never repeated),
  `REFUSED`, `MALFORMED` or `UNAVAILABLE`. A malformed token is refused before anything is sent.
  `GitHubException.of(kind, message, delay)` makes the failure a fake throws for a chosen kind, a rate limit with
  that `delay` as GitHub's `Retry-After` or, for null, without a named wait, and
  `GitHubException.refused(status, message)` the one GitHub's answer with that status and message would give.
  `singleSignOnRequired()` tells a 403 for an organization's SAML single sign-on, which a token not yet authorized for
  it gets, apart from a missing permission; both are `CREDENTIAL_REFUSED`. It also follows GitHub's `X-GitHub-SSO:
  required; url=<url>` header, and `singleSignOnUrl()` gives that page, which authorizes the token, only when it is an
  https organization's or enterprise's `/sso` page on `github.com`, in visible ASCII, without user info, port or the
  request's credential; a GraphQL answer of 2xx and an answer too long to read give none. It is a one-time request,
  which the client puts in no message, for the caller to show the person and never log;
  `GitHubException.refusedForSingleSignOn(message, url)` makes such a refusal for a caller's test. The header's form
  is GitHub's documented one, not recorded: the test organization enforces no single sign-on.
- `scopes` reads the scopes a classic token holds from `X-OAuth-Scopes` on `GET /user`: empty when GitHub names
  none, as for a fine-grained token or an App's, and an empty list for a classic token holding none.
- `within(Instant)` gives the same calls ending by that instant, so one budget covers several calls, and
  `withMostAnswerBytes(int)` the same calls with a smaller bound on a successful answer.
- `runsUpTo` and `jobsUpTo` read up to a most and say whether the list was read whole; `jobLogs(..., tailBytes)`
  keeps a log's last bytes from a whole character.
- The tests replay the build and review cases recorded for Porelo's adapters, under
  `src/test/resources/org/fuin/porelo/forge/github/recordings/`, through these calls.

## An organization project's board over GraphQL

`GitHubGraphQl` reads and writes an organization project's board. Every caller value travels in the request's
variables; the document holds only fixed text and, in a batch, each part's index.

- `projectFields` reads the project's id, title, last change and its fields, a single-select field with its options;
  `projectItems` reads 100 items a page, or as many as its caller gives up to 100, with their archived flag, false on
  every item GitHub lists since it leaves an archived item out, each item's own time, `updatedAt`, apart
  from its issue's, their issues and their single-select, text and number values, an item that is a draft or a pull request without an
  issue, and on every page the project's whole item count, `totalCount`. A page GitHub ends for the resources it used
  fails with `resourceLimited()` set on its `GitHubException`, so a caller can read the board on in smaller pages. Given
  a filter, `projectItems` reads only the items GitHub's `items(query:)` selects, such as `repo:<owner>/<name>` or
  `updated:>=<YYYY-MM-DD>`, each filter with its own cursors and `totalCount` counting only what it selects. The
  repository filter ignores case, and the time filter works by day. GitHub refuses no filter: one it does not understand,
  or one naming an unknown repository, answers no items and no error, so a caller that cannot tell an empty part from a
  mistyped one checks its filter itself. `projectItemStamps` reads the same pages, filter included, with only what tells
  whether an item changed: its id, whether GitHub archived it and when it changed, and for an issue its id, when it
  changed and, when its caller asks for them, its first 100 sub-issues and blockers with their counts, for a third of
  the points and a quarter of the bytes of a full page; without them, its times alone, both lists null on every stamp,
  through the same query, whose lists stand under `@include(if: $withRelations)`. `projectItemValues` reads the same pages, filter included,
  with each item's id, archived flag, time and first field values, as many as its caller asks up to 100, and for an
  issue its id and repository alone, none of its content, for a caller that reads the issues elsewhere. GitHub's item list leaves an archived item out, filtered or not and `is:archived` included: a
  walk finds it only as missing, as a removed one, and `issueBoard` tells the two apart. Each
  value `projectItems`, `issueBoard` and `itemValues` read carries when it was last set, `updatedAt`, or null where
  GitHub gives none; as recorded, GitHub gives it on every value. Each
  issue `projectItems` and `issueBoard` read carries its issue type's name, `issueType`, or null when it has none; as
  measured, a token that may not list the organization's issue types still reads an issue's type. Each also carries
  `closedAt`, when the issue was last closed, or null while it never was, its `assignees`' logins, all of them, its
  `author`'s login, null for a deleted account, and `authorAssociation`, GitHub's word for the author's standing in
  the repository. Each carries `fieldOptions`, its
  single-select issue-field values as field and option name, other kinds left out; an issue with more values than one
  read holds fails the read. Every change of an issue-field value moves the issue's `updatedAt`, as measured, and the
  values add one to the measured cost of reading 100 issues (55). An issue's `subIssues`
  and `blockedBy` carry GitHub's `totalCount` of the whole list beside the nodes, so a caller sees when GitHub leaves an
  issue out of them. An issue carries `labelCount` and an item, or an issue read by id, `valueCount`: GitHub's count of
  all its labels or values, so adding or removing one changes what is read even past the first page. Values the board
  leaves out are counted too; as recorded, an item's repository value is among them. An issue's labels, sub-issues and
  blockers and an item's values come at the sizes of `ItemLimits`
  (`DEFAULT` 100, 100, 100 and 50; each 1 to 100), and each of these lists carries its `PageInfo` (`labelsPage`,
  `valuesPage`), so what lies past a list is read by its cursor, never dropped: `issueLabels`, `issueSubIssues` and
  `issueBlockedBy` read an issue's rest by its node id and `itemValues` an item's, 100 a page from the cursor given,
  each a `ListPage` with its `PageInfo` and cost; a node of another kind fails the read. `issueBoard` reads up to 100
  issues by node id at the default sizes, each with its item, whether that item is `archived`, and its values in the
  given project, null in the place of an id
  GitHub does not know or of no issue; as measured, 3 ids cost 2 points and 100 issues 54, as GitHub's published way of
  counting gives for the default sizes. `issueBoardByNumber` reads the same for up to 100 issues named by owner,
  repository and number (`IssueNumber`), in the order asked, in one query whose owners, names and numbers travel only as
  variables; an unknown repository or one the token cannot see, an unknown number or a pull request's number reads null
  in its place, as GitHub answers each with a `NOT_FOUND` error for that place alone, and any other error fails the
  read. As measured, 76 issues in two repositories cost 43 points, as many as reading them by node id. An issue on more
  than 50 projects whose item in the given one is not among its first 50 fails the read rather than reading as off the
  board. `statusChanges` reads an issue's moves on a project's
  own `Status` field; a change of any other single-select field appears in no timeline. A variant of a union the board
  does not model, such as an iteration field or a date value, is left out. Each query's answer carries its
  `GraphQlCost`.
- `look` reads in one query what a poll watches for change: the project's `updatedAt`, item count (`items {
  totalCount }`) and first 100 fields with their options, selected as `projectFields` selects them, with whether more
  follow, never paged (all read by the project's node id), for each of up to 50 repositories (`owner/name`) its count
  of open issues and when its newest issue of any state changed, a closed one included, null while it has none, and
  for up to 100 issue node ids each one's
  `updatedAt` and whether it is open. Each repository is two aliased connections in the document, which is why their
  number is bounded. As measured, a look of two repositories and one id, with the project's 16 fields, costs 1 point and took 1.3 s once; an unknown
  repository answers null with a `NOT_FOUND` at its alias and an unknown id a null entry with a `NOT_FOUND` at its
  place, and each is left out of the answer, while any other error fails the read. An id of another kind is left out
  too. The look carries GitHub's time of the answer (`answeredAt`, from its `Date` header, to the second; null when
  missing or unreadable), which a poll compares a mark with, since its own clock may run ahead of GitHub's. An empty list of
  repositories or ids leaves its part out of the document.
- `openIssueIds` reads only the node ids of a repository's (`owner/name`) open issues, up to 100 a page, in GitHub's
  order of their creation, with their count and the next page's cursor; an unknown repository fails the read.
- `setFieldOptions` replaces a single-select field's options; GitHub gives every option a new id, one whose name stays
  included, so a caller takes the ids from the answer. As measured, an item's value in that field is gone afterwards,
  even for an option whose name stayed, so the options are set before any value.
- `deleteProjectItems` takes items off a project by their item ids; each item's issue stays in its repository, and
  each saved part answers the deleted item's id, which must be the one sent. As recorded, an unknown item id is a part
  GitHub refuses beside the deleted ones.
- `addProjectItems`, `deleteProjectItems`, `createIssues`, `closeIssues`, `reopenIssues` and `addComments` send up to
  5 parts in one
  mutation, `setFieldValues` up to 10, each aliased `a<i>` with its input in `$v<i>`, and return a `Batch`: one
  outcome per part, in order, of its `kind()`, the value GitHub saved or its message, scrubbed of credentials, for a part it refused;
  `complete()` says whether every part was saved. A part refused with `RATE_LIMITED`, or with `UNPROCESSABLE` and "was
  submitted too quickly", is marked `rateLimited`, beside the parts GitHub saved, so a caller keeps their values and
  tries only the refused parts again; `Batch.rateLimited()` says whether any part was, and `delay()` and
  `namedDelay()` how long to wait, as for a `GitHubException`; of several requests the longest wait named counts. A part with several errors keeps its first, unless a later one is `RATE_LIMITED`, which
  then stands. A `RATE_LIMITED` error naming no part, any other error naming no part sent, or a part with neither
  value nor error fails the whole call; once any part was saved, that failure is `WRITE_OUTCOME_UNKNOWN`, a rate
  limit still saying when to try, and the caller reads what stands before trying again. An empty list, a blank or repeated id, more parts than the bound, or two
  values for one item and field are refused before sending. A mutation cannot ask its cost, so a `Batch` carries the
  rate limit of the answer's headers. As measured, GitHub saves the parts before and after a refused one; and it
  answers about one request in ten, of any size, with an internal error naming no part, which fails the call, as
  above, while it may have applied some parts. As measured, one `setFieldValues` of 50 values answered 502 three times
  in a row and applied part of its values each time, while 10 passed; so a caller reads the values back after a failed
  call before sending them again.
- As measured, GitHub applies a mutation's parts one after the other and ends a request at about 10 s with a 502,
  having applied part of it: a close or reopen takes about a second, a comment 0.6 to 0.8 s, so 5 closes took about 5
  s, 10 up to 10 s, and 25 or 50 closes or comments always answered 502; 5 new issues took 3 to 4 s, 10 up to 8 s and
  50 answered 502; 5 items added to a project took 4.6 to 5.3 s, 10 up to 9.4 s and 25 or 50 answered 502. Requests
  sent at once run side by side: 25 closes as 5 requests of 5 took 6 s. GitHub asks clients to send requests one after
  another, so requests side by side (`withRequestsSideBySide`) may meet its secondary rate limit, which reads
  `RATE_LIMITED` and stops the call. GitHub counts every part against its limit of
  80 new comments a minute: 20 requests of 5 made 80 comments, it refused each further part as submitted too quickly,
  beside the saved ones, and took one again about a minute after the first. After a 502 no part lands later: what a
  read 11 s after the request began saw stayed the same up to 120 s.
- `changeItems` writes up to 8 changes of different kinds in one mutation, in the order given: a field value (`Value`),
  an issue's title or body (`Text`), links (`AddBlocker`, `RemoveBlocker`, `AddSub`, `RemoveSub`), an issue's whole set
  of assignees by login (`Assignees`, through `replaceActorsForAssignable`) and of labels by label id (`Labels`, since
  GitHub takes labels by id alone), its type or none (`IssueType`), its closing with a reason or reopening (`Close`,
  `Reopen`), a sub-issue's place after or before another (`SubOrder`), an item's place after another or first
  (`Position`), an issue put on the board (`AddToBoard`) and a comment (`Comment`). Each saved part is the item's id
  for a value or a place, the new item's or comment's id for one added, the parent's for a sub-issue's place and the
  `issueId` for every other; two changes of one target are refused before sending, a comment having none. Logins ignore case, so one
  login in two spellings is refused. A set of labels or assignees replaces the issue's whole set, so a caller reads all of them first. A request's changes weigh
  at most 50: a close, a reopen, an item added or a text of more than 10000 characters 10, a comment 8 and every other
  change 6, from the times measured,
  so a request holds 8 values or 5 closes. As measured, an issue already on the board added again answers its
  existing item's id; an empty label list and a null type clear them; an unknown login, label or item is refused
  `NOT_FOUND` and a neighbour that is no sub-issue of the parent `VALIDATION`, the parts beside them saved. Six parts of
  the issue kinds took 3.2 to 4.8 s, 5 closes or reopens 2.8 to 3.5 s, 6 sets of assignees or of labels 3.3 to 4.1 s
  and 5 comments about 2 s. As measured, a refused part stops none after it; a blocker or sub-issue already in place is refused with
  `VALIDATION`, with `replaceParent` too, and a sub-issue under another parent unless `replaceParent` moves it; removing
  a link that is not there is saved; a text with a blank title is refused whole, its body included. A value or a text
  takes about 0.6 s, a text of 60000 characters about 1 s, and a new link up to 0.5 s: 8 values took 4.6 s, 12 took
  7.6 s, and 20 values or 16 texts answered 502 after about 10 s with the first 17 values, or at least 15 texts,
  applied, so a caller reads each part back before sending it again. The recorded answers name their parts `a<i>`, as
  this client does, where the recorded requests chose other aliases.
- `changeIssues` writes any number of changes of the kinds `changeItems` takes, in the order given, as requests of
  `changeItems` sent one after the other, each as full as its 8 changes and its weight of 50 allow, and answers one
  `Batch` with one outcome per change in that order. Every change is checked before the first request; once one was
  sent, the call does not throw. Each outcome has its `kind()`: `SAVED`, `REFUSED`, `RATE_LIMITED`, `UNKNOWN` (sent,
  and its answer failed or could not be read, so GitHub may have saved it) or `NOT_SENT`; each part not saved keeps its
  message, scrubbed of the token. A request GitHub refuses whole makes its parts `REFUSED` and the next request is
  sent, unless GitHub refused the token. An answer with no data reads as refused only when every error names a type,
  a path, a place in the document (`locations`) or a code GraphQL's validation gives a document (`extensions.code`,
  such as `argumentNotAccepted`), as a variable of invalid value and a document that does not parse do; any other,
  its "Something went wrong", a code such as a timeout, or details in `extensions` alone, may have been applied in
  part, so its parts read `UNKNOWN`, even beside an error that names its place. A request refused while it is written, before it went on the wire,
  reads `NOT_SENT`. A request that meets the rate limit, in whole or in a part, fails after it was sent (an interrupt
  included, since its bytes may have left) or is not sent stops the call, and every later part reads `NOT_SENT`, since GitHub may still apply a request it cut at 10 s and refuses everything past its rate limit;
  so does a request the client's deadline leaves less than 10 s for. GitHub goes on past a refused part, so a change
  that needs an earlier one to stand goes into a later call. `Batch.unknown()` says whether any part must be read back
  before it is sent again; a comment sent again is a second comment.
- `changeIssuesReadBack` writes as `changeIssues` does, and each part reads back the item it changed, so a caller lays
  every result on its copy of the board without a read of its own. It answers `Written`: the `Batch` of `ProjectItem`s,
  each read as `projectItems` reads an item, and `projectUpdatedAt`, the latest `updatedAt` of the project any saved
  part answered, or null. A value reads back its item (`projectV2Item`), an item added the new item (`item`), and a
  change of an issue that issue's item on the project, found among the issue's first 20 projects (`issue`, or
  `assignable` for assignees): the sub-issue's (`subIssue`) for a sub-issue added or removed, the blocked issue's for a
  blocker, the parent's for a sub-issue's place. A comment and an item's place read nothing back, and an issue on no
  item of the project reads none: each is saved with a null value. A part GitHub answered without its payload, or with
  its payload and an error inside it, is `UNKNOWN`; so is a part whose payload cannot be read, its error naming the
  field, while the other parts keep their items and the next request is sent. Each part that reads back weighs 0.4 s
  more, as measured (4 parts took 3.2 to 4.4 s with their read-backs), so a request holds 5 values.
- `closeIssues` closes each issue with its `StateReason`, `COMPLETED` or `NOT_PLANNED`, and `reopenIssues` reopens
  them; each saved part is the issue's node id. As measured, closing a closed issue saves and takes the new reason,
  and reopening an open one saves, so either is safe to send again. `addComments` adds each `NewComment`'s body to
  the issue or pull request its `subjectId` names; each saved part is the new comment's node id, and a comment sent
  again is a second one, so a caller reads the comments before sending one again.
- `issueComments` reads up to 100 issues' comments by node id, each issue's newest 100 in one query, as measured
  2 s and 1 point for 100 issues, and then its older ones, 100 a request, until none is left; it answers each issue's
  whole comments, oldest first, with each comment's node id, body, time and author's login, null for a deleted
  account, in the order of the ids, and leaves out an id GitHub does not know. A cursor GitHub answers again fails
  the read rather than looping.
- `createIssues` takes a `parentIssueId`, as recorded. As measured, `statusChanges` lists an item's first status, set
  either by `setFieldValues` or by the project's own automation, whichever came first, which the actor's `__typename`
  `Bot` tells; a later move by `setFieldValues` is missing when read at once and listed within 5 seconds.

The extract's `--set` corrections for these: an issue's labels read as label objects and are sent as names, its title
is sent as text, every identifier is `int64`, a project item's `id` is an integer, and the value GitHub suggests in an
issue update's answer is left open; an issue's label carries `archived_at` and `archived_by`, as a pull request's
does. Its `--add-property` additions: an issue carries `assignee`, a nullable account, which GitHub sends beside
`assignees`, and `status`, an object of `id`, `name` and `category`, which GitHub sent on every issue recorded; it is
nullable as a precaution, never seen null, and only `Backlog` has been seen, so its name and category are plain strings.

## Replay in other repositories

The `tests` jar of this module holds GitHub's recorded answers and
`org.fuin.porelo.forge.github.replay.ReplayHttpClient`, an `HttpClient` that replays them without opening a socket,
and nothing else. A test in another repository depends on it beside the main jar:

```xml
<dependency>
    <groupId>org.fuin.porelo</groupId>
    <artifactId>porelo-forge-client-github</artifactId>
    <version>${forge-clients.version}</version>
    <classifier>tests</classifier>
    <scope>test</scope>
</dependency>
```

```java
var http = new ReplayHttpClient().recording("reviewComments");
var comments = new GitHubClient(URI.create("https://api.github.com"), new Http(http, HttpObserver.NONE), Strictness.STRICT)
        .reviewComments(token, "fixture-org", "fixture-repo", 6, 1, 50);
```

`recording(name)` queues a recording's answers in order, `recorded(name)` returns them for a test to change one first,
`answer` and `otherwise` add answers of the test's own, and `requests()` returns what was sent. The recordings are at
`/org/fuin/porelo/forge/github/recordings/<name>.json`, one per call of `GitHubClient` and `GitHubGraphQl`, named
after it, such as `pull` or `reviewThreads`. Each holds the `request_uri` it answered, the `request_body` of a write
or a GraphQL query, the `status`, the kept `headers` and the `body` as text, and under `exchanges` every answer of the
call, two for a job log, whose first answer GitHub redirects; `context` names the fixture's owner, repository, pull
request and ids the requests used. Accounts, addresses and credentials are scrubbed, as below. The recordings change
only when this repository records again. Those under `cases/` hold a whole case of several calls, such as
`recorded("cases/many-jobs")`.

## Native image

The jar ships `META-INF/native-image/org.fuin.porelo/porelo-forge-client-github/reachability-metadata.json`, the
reflection its models and its JSON mapping need: every generated model, a record or a class with setters, the GraphQL
review thread answers, and each variant the account, owner and commit-author readers choose by content. A native user
registers nothing for the client's types and needs no access to its mapper. The client reads no resource and uses no
proxy, `ServiceLoader` or foreign call.

`GitHubModelRoundTripTest` makes a sample of every model by reflection with every component set, an untyped value of
each JSON kind and each union's variants, writes them with the client's run-time mapper and reads them back. The
metadata is recorded by GraalVM's tracing agent while that test runs, only accesses of the client's own classes kept
(`src/test/native-image/`), and written sorted, reflection alone, by `GitHubNativeMetadata`, which refuses a recording
that lacks a sampled class. After a change to the models or the mapping it is recorded again from the root:

```shell
./mvnw -B -s settings.xml -pl clients/github -am -Pnative -Dagent=true -DskipNativeTests=true \
    -Dtest=GitHubModelRoundTripTest -Dsurefire.failIfNoSpecifiedTests=false prepare-package
```

The Build runs the same test in a native image built with no metadata but the module's own, after the JVM run wrote
the samples to `target/github-model-samples.json`; a missing entry fails it by its class:

```shell
./mvnw -B -s settings.xml -pl clients/github -am -Pnative -Dtest=GitHubModelRoundTripTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
```

The test's image also registers the fields of the JDK's collections, as another library in a program may. Jackson then
looks into the class of each list, and a list it can write only with an unregistered array fails the test.

On the JVM the test also fails when the shipped file names a class that is neither the client's nor Jackson's, so a
recording that caught a test class does not ship.

## Build

Unit tests replay the GitHub answers in `src/test/resources/org/fuin/porelo/forge/github/recordings/`, with no
network or credential. The recordings are made by the recorder below, which scrubs accounts, addresses and
credentials before it writes them.
An account it was not told about stops it, unless the account wrote or committed a commit, as GitHub's own committer
does; such an account is named `fixture-committer-<n>`. A signed commit's raw text and signature are dropped, since
the raw text names the author as git does.
They were recorded from GitHub; the job log is the two-step workflow's, ending in its `fixture-complete` marker. A
test that needs what the recorded answers lack, such as a label or a private account, takes GitHub's own example from
the extract.
The GraphQL queries are recorded and replayed as the REST calls are; they are checked against GitHub itself by the
recorder and the live check, not against GitHub's schema file.

Build and replay from the repository root with `./mvnw -B -s settings.xml verify`.
The manual recorder runs from that root with
`./mvnw -B -s settings.xml -pl clients/github test-compile exec:java@record-github`. It reads
`LIVE_GITHUB_USER_TOKEN`, `LIVE_GITHUB_REVIEWER_TOKEN`, `LIVE_GITHUB_REVIEWER_KEYS_TOKEN`, `LIVE_GITHUB_APP_ID`
and `LIVE_GITHUB_APP_KEY` from the environment, targeting `porelo-ai-test/forge-clients-live`. The App key is PEM
RSA, PKCS#1 or PKCS#8. The user token belongs to the organization's owner, a test account, and may administer its
repositories and write commit statuses; the keys token belongs to the reviewer, also a test account, and may write
its SSH keys and signing keys, since a token owned by the organization holds no account permissions. Check runs are
read and written with a token of the App's installation, since a fine-grained token cannot hold Checks. The recorder
refuses a keys token of any other account. It refuses matching leftovers and closes or removes its own resources,
including on interrupt: its branch, a repository named after the run, and keys titled after it, each made for that
run only.
The two-step workflow must already be installed in that repository as `two-step.yml`.

The issue and project calls are recorded by
`./mvnw -B -s settings.xml -pl clients/github test-compile exec:java@record-github-issues`, which reads only
`LIVE_GITHUB_REVIEWER_TOKEN`, the token of a test organization member that holds Issues and organization Projects
read and write and may create projects. It makes two issues in `porelo-ai-test/forge-clients-live` and one in
`porelo-ai-test/forge-clients-live-2`, a second repository kept for links across repositories, and a project of its
own, records each call, and deletes the project at the end and on interrupt. Deleting an issue takes the repository's
administrator, so the run closes its five issues as `not_planned`, and they stay. A setup step is tried up to four
times while GitHub answers it unavailable or rate-limited, a write whose repeat changes nothing, or that reads first,
also after a lost answer; a lost answer to a write that makes an issue or the project fails the run. The batch's issues
are waited for until GitHub resolves them; a recorded request is never tried again, so each recording stays one
exchange. The run also puts its first issue on the kept project, records that project filtered to the run's day, whose
two kept items are older, and takes the issue off again; `kept-github-issues` must have run once before, on an earlier
day. `exec:java@kept-github-issues` makes
the kept issue, its sub-issue, which also blocks it, and the kept project with their values, unless they are there,
and `exec:java@live-github-issues` reads them strictly, both with the same token.

`meta` is recorded by `exec:java@record-github-meta` and read strictly by `exec:java@live-github-meta`, each one
request without a token and nothing else. The recording keeps the host keys whole and the first entry alone of every
other list, since GitHub's address ranges are long and change often.

`exec:java@record-github-attachments` records the attachment calls the same way and checks them live, a picture and a
video up and down; `-Dattachment.on.page=<address>` names a file attached on GitHub's page of a public repository,
which it downloads without a token.

The `github-live` profile runs the strict reading scenario against the kept review fixture and a newly
dispatched Actions run. Workflow proposals are delivered separately for installation by the repository owner.
The live fixture requires an open pull request labeled `forge-client-live`, an approving review, inline
comments and a resolved thread, and a check run and a commit status on its head commit, which
`./mvnw -B -s settings.xml -pl clients/github test-compile exec:java@kept-github` makes from the recorder's environment
unless it is there; the approving reviewer
keeps one SSH key and one signing key made for the test, read without a token, and with
`LIVE_GITHUB_REVIEWER_KEYS_TOKEN` as its own. The live check reads `LIVE_GITHUB_USER_TOKEN`,
`LIVE_GITHUB_REVIEWER_KEYS_TOKEN`, `LIVE_GITHUB_APP_ID` and `LIVE_GITHUB_APP_KEY`.

The extract is fetched with `org.fuin.porelo.forge.openapi.OpenApiExtract` (see
[openapi-extract](../../openapi-extract/README.md)), the source and digest below, and one `--operation` for each
operation in the `check-extract` execution in `pom.xml`. Its `--set` corrections are named in
`info.x-extracted-from.set`: both pull request label schemas use a nullable `simple-user` union for `archived_by` and
a nullable date-time string for `archived_at`; the simple pull request label's `description` is nullable too; every
integer identifier of a record that the description gives no format (`id`, a name ending in `_id`, and a new review
comment's `in_reply_to`) is `int64`, since GitHub's identifiers have passed the 32-bit range; and a check run's
`conclusion` also takes `stale` and `startup_failure`, which only GitHub sets and its check run request bodies list;
a commit's `author` and `committer` are a `oneOf` that starts with `null`, since a commit whose author is no GitHub
account comes as `null`, and the client reads an empty object as none too. In both of a pull request's schemas `head.repo` and `head.user` are
an `anyOf` of `null` and their schema and `head.label` is `["string", "null"]`: a pull request from a deleted fork has no
`repo`, and when the fork's account is gone too it has no `user` and no `label`, while `ref` and `sha` stay. A review's
`body` is `["string", "null"]`, so a review with no text reads the same. All of them read as `null`, so a caller checks
them.
Its `--add-property` additions are named in `info.x-extracted-from.added`: reviews and review comments (both of
GitHub's review comment schemas) carry `is_copilot_code_review`, a review `copilot_code_review_effort` and a review
comment `copilot_code_review_sources`, and a repository's `security_and_analysis` carries
`secret_scanning_validity_checks` with the `status` its siblings have,
which GitHub sends and no version of its description has; only `null` and an empty array have been seen of the
copilot fields' effort and sources, so their types are left open. Each setting takes the JSON value at that pointer in the extract. The corrections
apply during extraction; generated Java records are never edited.

## OpenAPI description license

The extract is from `api.github.com.2026-03-10.json` in the
[GitHub description](https://github.com/github/rest-api-description/tree/751731faa5b0b8fb78caeca37404dbbd77c5567f).
Its `info.x-extracted-from.source` records the exact file URL.
Its source SHA-256 is `b5bed44865babdcef9c66ac6e3ffd61beb5926816e50f9470a9001055f235fb5`.
The description retains its MIT license; the Java library is LGPL-3.0-or-later.

Copyright GitHub, Inc.

> Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated
> documentation files (the "Software"), to deal in the Software without restriction, including without limitation
> the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and
> to permit persons to whom the Software is furnished to do so, subject to the following conditions:
>
> The above copyright notice and this permission notice shall be included in all copies or substantial portions
> of the Software.
>
> THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO
> THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE
> AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF
> CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS
> IN THE SOFTWARE.
