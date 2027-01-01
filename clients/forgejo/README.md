# Forgejo client

`org.fuin.porelo:porelo-forge-client-forgejo` covers Forgejo 17 pull requests, reviews and their comments, a pull
request's general comments, the server's version,
review dismissal and undismissal, commit statuses, Actions runs, jobs and logs, branches, repository webhooks,
the authenticated account, organizations and collaborator permissions, an account's public SSH keys, the
authenticated account's own SSH keys, an account's profile, an account's permissions in an organization, an
organization and its repositories, repositories, forks, a repository's deploy keys, commits and labels, and closing a
pull request; issues and project boards, apart from a pull request's general comments, are not covered. Only Forgejo
17 is served; another major release is not promised to work. It uses the caller's JDK `HttpClient` through
`porelo-forge-http`, Jackson and JSpecify, and knows nothing of Porelo contracts; its models are generated from the
committed extract.

## Use

```java
HttpClient client = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
Http http = new Http(client, HttpObserver.NONE);
ForgejoClient forgejo = new ForgejoClient(URI.create("https://forgejo.example.org/api/v1/"), http);
Page<PullRequest> open = forgejo.pulls(token, "owner", "repo", "open", "newest", 1, 50);
```

- `Http` comes from `porelo-forge-http`: an `HttpObserver` given to it in place of `HttpObserver.NONE` is told of every
  request by its route, and of the repository only once Forgejo answered for it, never of a token, query, argument or
  body.
- One `ForgejoClient` or `ForgejoWebhook` may serve several threads at once: an instance is immutable, and the JDK's
  `HttpClient` may be shared too; `ForgejoWebhook.read` copies neither the stream nor the secret it is given, so they
  stay unchanged while it runs.
- The base is the API's, such as `https://forgejo.example.org/api/v1/`; `webRoot()`, the sign-in endpoints and
  `plainKeys` refuse one that does not end in `/api/v1/`, since the web root is found from there. The caller owns the
  `HttpClient` and its certificate trust; one that follows redirects itself is refused, since the client sends the
  token only to the base's own scheme, host and port. A job log's redirect is followed by hand, at most five times,
  without the token to another origin.
- Every API call takes a token, passed with the call and never stored; Forgejo 17 asks for one even for an
  account's public keys. `plainKeys(login)` is the one call without a token: it reads the page `<login>.keys`
  at the web root beside the API, one key per line, and a missing login is a `ForgejoException` with status 404.
  `userKeys` lists an account's public SSH keys and `profile` reads its public profile; `ownKeys`, `addKey` and `deleteKey` list, add
  and delete the authenticated account's own, and a key Forgejo already has is refused with its status.
  `organizationPermissions` reads an account's permissions in an organization; Forgejo 17 leaves out `is_owner`
  for anyone but an owner, so it reads as null then. `repository` reads a repository, and `createRepository`
  creates one in an organization; `organization` reads an organization and `orgRepositories` lists its
  repositories, each with its `original_url`. `userRepositories` lists the repositories the token's account reaches a
  page at a time: as recorded against Forgejo 17, its own, those it collaborates on, to write or only to read, and
  those a team gives it, though Forgejo's description speaks only of owned ones. `private`, `empty` and `permissions`
  with its `push` are null, never false, when Forgejo sends none; an empty repository reads `empty` true and still
  names a default branch. `forks` lists a repository's forks a page at a time, its direct ones
  as Forgejo documents, each with its owner, name and `parent`, as recorded against Forgejo 17 with one fork owned by
  an account. `fork` forks a repository into the authenticated account or the
  organization its option names, and Forgejo answers the fork at once. `deployKeys`, `addDeployKey` and
  `deleteDeployKey` list, add (read-only when the option says so) and delete a repository's deploy keys. `commits`
  lists a repository's commits on its default branch without their files and verdicts; a limit of one proves a
  token reaches the code. `closePull` closes a pull request without merging it, sending its state alone.
  A paged list call takes a page and a limit and returns a `Page` with its `items`
  and `more`, whether a further page follows, read from Forgejo's `X-HasMore`, `Link` and `X-Total-Count` headers or a run list's
  `total_count`. A full page without any of them is taken to have more, which costs one request for an empty page
  when the list ends there; a short page without them is the last one. A limit above Forgejo's maximum comes back
  short, which without those headers cannot show that more follows, so a caller asks for at most Forgejo's maximum
  (50 by default). The caller advances the page. `Page.total` is what
  `X-Total-Count` says, when Forgejo sends it.
- `pulls` lists a repository's pull requests in a state, in the order its `sort` names, such as `newest` for the
  newest created first, or in Forgejo's own order when it is null. Recorded against Forgejo 17 with three open pull
  requests created in turn and the oldest updated last: both orders listed the newest created first, not the most
  recently updated.
- `pullCommits` reads a pull request's commits with `verification=true` and `files=false`, each with its revision, the
  author's and committer's accounts as Forgejo links them, none when it links no account, and Forgejo's verdict on its
  signature in `commit.verification`. Forgejo 17 answers at most 50 per page by default, whatever `limit` asks, and
  `X-HasMore` says more follows; an unsigned commit reads `verified` false, reason `gpg.error.not_signed_commit`. Forgejo's description requires no
  field, so in `Strictness.LENIENT` a verdict Forgejo stops sending reads as `null`: only `true` means verified.
- `pullOfBranches(base, head)` reads the open pull request from one branch into another, or fails with status 404.
  `issueComments` reads a pull request's general comments, only those updated since a time when one is given;
  Forgejo pages none, so all come in one answer, and review comments are not among them. `createIssueComment`,
  `editIssueComment` and `deleteIssueComment` write, edit and delete one; one whose answer was lost after sending is
  `WRITE_OUTCOME_UNKNOWN`: it may stand, so a caller looks for it before writing it again. `createReviewComment` and
  `deleteReviewComment` add a comment to a review and delete one; a review that is already submitted, even another
  account's, takes a new comment. `version` reads the server's version, such as `17.0.1+gitea-1.22.0`.
- `dismissReview` and `undismissReview` withdraw and restore a review's verdict and need the repository's
  administration right.
- `labels`, `createLabel`, `updateLabel` and `deleteLabel` list, create, change and delete a repository's labels,
  each with its id, name, color and description. `createLabel` and `updateLabel` send the color with its leading `#`,
  which Forgejo 17 answers without, as recorded; `updateLabel` and `deleteLabel` take the label's id, as Forgejo
  addresses a label. `updateLabel` sends a part left null as null; a description so left stayed as it was,
  and a pull request carrying the label carried it under its new name, as recorded against Forgejo 17.
- What Forgejo 17 does not offer, measured against it: a review comment has no edit of its own, but
  `editIssueComment` with its id edits it; `DELETE .../issues/comments/{id}` answers 204 for a review comment and
  leaves it in place, so only `deleteReviewComment` deletes one; and there is no thread state to read or change, and
  no reply to a review comment.
- Reading is lenient by default, ignoring fields Forgejo adds within its API version; `Strictness.STRICT` refuses
  them, as the tests do. In both, a required field may not be missing or null.
- A failure is a `ForgejoException` with the HTTP status, or 0 when none applies.
  `delivery()` says whether the request may have reached Forgejo: `NOT_SENT`, `SENT_UNANSWERED`, or
  `ANSWERED`, the answer perhaps undecodable or over its bound. The JDK does not say whether bytes left before a
  failure, so a failure after the connection opened counts as sent.
- `answer()` is what Forgejo answered to a failed call, as [common](../common/README.md)'s `ForgeAnswer`: status, error
  code, message and the wait it asked for; null when no answer came. `getMessage()` is the client's own sentence and
  that answer in the same format, such as `Forgejo request failed: HTTP 404 (Not Found)`. A transport's failure is kept
  as the cause, a copy of the whole chain with class names and stack traces. Every text has the call's credentials
  replaced by `***`. The client logs nothing: a caller logs the exception once, with its causes.
- `forgeMessage()` is Forgejo's own message and `forgeDetails()` each text entry of its `errors` list, or an entry's
  `message`, scrubbed of the request's credentials, which Forgejo 17 echoes in a refusal; null and empty where Forgejo
  said nothing. `requestId()` is always null:
  Forgejo 17 sends no request id header, measured on its 401, 404 and 422 answers.
- Forgejo 17 has no limiter for its API, measured with 6000 requests in 4 s, none refused and no rate-limit header; a
  429 can only come from what stands before it. `rateLimited()` is true on a 429, `rateLimit()` holds what the answer
  said, and `delay()` is its `Retry-After`, else the time until its reset, else the client's `rateLimitDelay`.
- A read, that is a GET, is sent again when its connection was lost or never made or Forgejo answered 5xx: at most 4
  tries in all, after 1, 2 and 4 s or a longer `Retry-After` up to 60 s, never past `within`'s deadline. Within a try
  the JDK's client may itself send a GET once more whose connection closed without an answer. Each page and
  each step of a job log has its own tries. A write, a timeout, a rate limit and any other failure reach the caller at
  once. `withRetry` takes another `Retry` of [http](../http/README.md), such as `Retry.NONE`, or one that tells the
  caller of each failed try.
- Each request carries the client's `requestTimeout` as its timeout, which holds until the answer's body is read; each
  request of a job log has five times as long. `within` cuts either to its deadline, and
  `ForgejoException.deadlineExpired()` says that the deadline ended the call, before the request was sent or while it
  ran, where `kind()` reads as for an outage. Timeout and delay are constructor arguments of `ForgejoClient`, by
  default `DEFAULT_REQUEST_TIMEOUT` (60 s) and `DEFAULT_RATE_LIMIT_DELAY` (1 min); the caller scales them to its
  network.
- By default a successful answer is read whole, up to what one Java array holds (about 2 GiB): Forgejo names no
  maximum for a body, and some lists, such as `issueComments`, come unpaged. A caller may set a smaller bound with
  `withMostAnswerBytes`, which returns a copy keeping every other setting, including the deadline; the bound must be
  positive and at most `DEFAULT_MOST_ANSWER_BYTES`. Past a bound the reading stops and the failure says `Forgejo
  answer exceeds <n> bytes`, with no part of the answer. An error answer is read up to 64 KiB; the key page stops at
  256 KiB. The caller's bound does not affect a log: `jobLogs` returns a `JobLog`, read to its end however long and
  keeping its last 1 MiB, with `cut` saying whether it was longer.
- `ForgejoWebhook.read(body, signature, event, secret)` reads at most its bound, checks `X-Forgejo-Signature`
  before parsing, and gives a `PullRequestEvent` for `pull_request`, a `ReviewEvent` for `pull_request_approved`,
  `_rejected` and `_comment`, and an `ActionsRunEvent` for `action_run_success` and `_failure`.

## Through its interface

A caller that must not know Forgejo's wire format depends on the interface `Forgejo`, which `ForgejoClient`
implements, and mocks it in its tests.

- `ForgejoClient.forWeb` takes an instance's web address and `forApi` its API address (`<root>api/v1/`); each
  refuses credentials, a query or a fragment. A default port, a dot at the host's end and capitals make no other
  address. `webRoot()`, `authorizeEndpoint()` and `accessTokenEndpoint()`
  follow from it.
- `ForgejoException.kind()` says what a failure means: `CREDENTIAL_REFUSED`, `NOT_FOUND`, `RATE_LIMITED`,
  `WRITE_OUTCOME_UNKNOWN` (a write sent without a refusal of 4xx: never repeated), `REFUSED`, `MALFORMED` or
  `UNAVAILABLE`. A malformed token is refused before anything is sent. `ForgejoException.of(kind, message, delay)`
  makes the failure a fake throws for a chosen kind, and `ForgejoException.refused(status, message)` the one
  Forgejo's answer with that status and message would give.
- `within(Instant)` gives the same calls ending by that instant, so one budget covers several calls, and
  `withMostAnswerBytes(int)` the same calls with a smaller bound on a successful answer.
- `runsUpTo` reads up to a most, in pages of 50, and says whether the list was read whole; `jobLogs(...,
  tailBytes)` keeps a log's last bytes from a whole character. A branch name's slash-separated parts are each one path
  segment, as Forgejo routes `porelo/t`.
- The tests replay the build and review cases recorded for Porelo's adapters, under
  `src/test/resources/recordings/cases/`, through these calls.

## Native image

The jar ships `META-INF/native-image/org.fuin.porelo/porelo-forge-client-forgejo/reachability-metadata.json`, the
reflection its models and its JSON mapping need: every generated model and the webhook payloads. A native user
registers nothing for the client's types and needs no access to its mapper.

`ForgejoModelRoundTripTest` makes a sample of every model and webhook payload by reflection with every component set,
and an untyped value of each JSON kind, writes them with the client's run-time mapper and reads them back. The
metadata is recorded by GraalVM's tracing agent while that test runs, only accesses of the client's own classes kept
(`src/test/native-image/`), and written sorted, reflection alone, by `ForgejoNativeMetadata`, which refuses a
recording that lacks a sampled class. After a change to the models or the mapping it is recorded again from the root:

```shell
./mvnw -B -s settings.xml -pl clients/forgejo -am -Pnative -Dagent=true -DskipNativeTests=true \
    -Dtest=ForgejoModelRoundTripTest -Dsurefire.failIfNoSpecifiedTests=false prepare-package
```

The Build runs the same test in a native image built with no metadata but the module's own, after the JVM run wrote
the samples to `target/forgejo-model-samples.json`; a missing entry fails it by its class:

```shell
./mvnw -B -s settings.xml -pl clients/forgejo -am -Pnative -Dtest=ForgejoModelRoundTripTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
```

The test's image also registers the fields of the JDK's collections, as another library in a program may. Jackson then
looks into the class of each list, and a list it can write only with an unregistered array fails the test.

On the JVM the test also fails when the shipped file names a class that is neither the client's nor Jackson's.

## Build

- The unit tests replay the answers and deliveries recorded in `src/test/resources/recordings/`, with no network.
- `./mvnw -B -s settings.xml -Dforgejo.live verify` also runs `ForgejoLiveIT`, which needs podman: it starts a
  Forgejo 17 server and a runner, seeds them, runs every call strictly and removes them again. The Build runs it as a
  step of its own after the unit tests. Both images are pinned by digest in `src/test/resources/images/`.
- `./mvnw -B -s settings.xml -pl clients/forgejo test-compile exec:java@record-forgejo` records anew from the same
  containers; the recordings are scrubbed to `example.org` and deliveries signed again with the test secret.
- The extract is fetched again with `org.fuin.porelo.forge.openapi.OpenApiExtract` (see
  [openapi-extract](../../openapi-extract/README.md)), with the source and digest below, one `--operation` for
  each of the `check-extract` execution in `pom.xml`, and:

  ```
  --replace '{{AppVer | JSEscape}}=17.0.1' --replace '{{AppSubUrl | JSEscape}}='
  --add-property 'User.username={"type": "string", "description": "the user'"'"'s username, sent by Forgejo 17 but not in its description"}'
  ```

## OpenAPI description license

The extract's source is
[`v1_json.tmpl` at commit `363f3dc30beef902b187af5a5244ff7af44901e6`](https://codeberg.org/forgejo/forgejo/raw/commit/363f3dc30beef902b187af5a5244ff7af44901e6/templates/swagger/v1_json.tmpl).
Its source SHA-256 is `9e6e453e631793e47c01b2b1391274c3a78296aab8fd192d029484304ddd4bc9`.
The description declares: “This file is distributed under the MIT license for the purpose of interoperability.”
The Java library is licensed under LGPL-3.0-or-later; the description retains its MIT notice:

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
