# GitHub client test support

`org.fuin.porelo:porelo-forge-client-github-test` is a local fake GitHub on the HTTP level. It answers REST and
GraphQL as `porelo-forge-client-github` asks them, from a board of the size a test asks for. Other repositories' tests
start their delivered programs against it in place of `api.github.com`. Nothing of it runs in production.

## Use

```java
try (var github = FakeGitHub.start(board, CostModel.measured())) {
    var client = new GitHubClient(
            github.base(), new Http(HttpClient.newHttpClient(), HttpObserver.NONE), Strictness.STRICT);
    // ... run the program under test against github.base() ...
    List<Served> requests = github.served();
}
```

- `base()` is `http://127.0.0.1:<port>/`, a free port on the loopback address. The client accepts an `http` base.
- **The record:** `served()` holds every answered request in order: its method, path, kind (such as
  `GraphQL ProjectItems` or `GET /repos/{owner}/{repo}/issues`), status, body bytes, the time charged and the fault
  applied. `clearServed()` empties it between cases, and `charged()` sums the time; a request still in flight
  across a clear enters neither the new record nor its time.
- **Time:** `CostModel` charges each answer a latency by its kind, plus its bytes at a bandwidth. `measured()` holds
  the times measured against github.com. The fake does not wait unless `waiting(factor)` asks it to, so a run over a
  board of real size takes seconds while its charged time says what GitHub would have taken.
- **Writes:** a mutation is charged its 400 ms plus each part's time by its mutation field, as GitHub applies the
  parts one after the other. `measured()` takes them from the client's measured figures: an item added, a close or a
  reopen 0.9 s (5 items added 4.9 s, 10 9.4 s), a value or a set of labels or assignees 0.55 s (8 values 4.8 s), a
  comment or a new issue 0.7 s, a text 0.6 s, a link 0.5 s, and 0.6 s for a type, a place, an item taken off or a
  field changed, which are not measured. **The cut:** once a mutation's parts reach 10 s, `measured()` answers GitHub's 502
  `Server Error`, charged 10 s, with the parts that ended before it applied and the rest not, so 25 closes apply 10
  and 20 values 17; a planned `BAD_GATEWAY` fault is charged the cut too. A part that ends exactly at the cut is
  not applied. A request refused whole is refused before any part, as before. A model built with
  `new CostModel(latencies, otherLatency, bytesPerSecond, waitFactor)` charges no part and cuts nothing; one built
  with `partLatencies` and a `cut` sets its own.
- **Fields:** `BoardGenerator.generate(org, number, shape, seed, clock, fields)` makes the project's fields from a list
  of `FieldSpec` (`singleSelect(name, options...)`, `text(name)`, `number(name)`), answered in that order, in place
  of the shape's generated ones. One must be a single-select field named `Status`, which places the items; every other
  field holds a value on about half the items, a single-select one of its own options.
- **Planning:** `BoardGenerator.generate(org, number, shape, seed, clock, fields, planning)` makes the same board and
  adds `new Planning(storyType, stories, storyStatuses)`'s stories: open issues of that type in the first repository,
  numbered after its last, each an item whose `Status` takes the statuses named in turn. Every other open issue of
  that repository on the board becomes a sub-issue of one story in turn, leaving a parent it had, so a story has
  sub-issues only while that repository holds enough of them, and a planning is refused when it holds none. The organization's issue types are `Task`, `Bug`,
  `Feature` and `Story`; a planning refuses any other type, and a status that is no option of `Status`.
- **Shape bounds:** a `BoardShape` holds at most 1,000 repositories, 200,000 items, 1,000,000 issues off the board,
  1,200,000 stories, 200 labels of a repository, 100 status options, 100 extra fields, means of at most 100, a mean
  title of 1,024 bytes and bodies of 262,144 at the percentiles 50, 90 and 99 alone; the issues' estimated text, mean
  body, title and comments, is at most 2,000,000,000 bytes; NaN and infinite shares and means are refused.
  `Shapes.read` refuses a file above 1 MB.
- **Elapsed time:** `charged()` sums every request; `elapsed()` is what a program would have waited, the longest
  chain. Each request starts, as charged, where the latest answer already sent when it arrived ended, and ends its
  charge later; `Served.start()` and `end()` hold both. Requests sent at once share a start and overlap, a request sent
  after an answer follows it. Requests sent at once are seen as such only while none of them has been answered when
  the next arrives: with `waiting(factor)` above zero (0.05 is enough) they are; at zero the fake answers so fast that
  a later one of them may count as following, so `elapsed()` errs on the long side, never the short.
- **Faults:** `faults().next(count, kindPrefix, fault)` answers the next requests of a kind with a primary or
  secondary rate limit, GraphQL's `RATE_LIMITED`, GraphQL's end of a query for its resources (`RESOURCE_LIMITS`), a
  502 that has applied a write's first part, or a cut connection; none of them spends the budget. The JDK's client sends a cut GET once more on its
  own, so its caller gets the answer to the second. `SECONDARY_WRITE_LIMIT` refuses writes alone, REST's with 403 and
  mutations with `RATE_LIMITED`, and names no wait while the budget has requests left; a read is answered and does not
  use it up, so `next(Integer.MAX_VALUE, "", SECONDARY_WRITE_LIMIT)` blocks writes until `faults().clear()`. How GitHub
  answers a mutation under that limit is not recorded; the fake answers as for GraphQL's `RATE_LIMITED`.
- **The look:** the one-request look of a quiet poll is answered as `GraphQL Look`, charged its measured 550 ms. Its `answeredAt`, GitHub's `Date` header, is the board's
  clock, as on every answer: the fake answers through an HTTP/1.1 server of its own, since the JDK's writes that
  header from the real clock over any the fake sets.
- **Documents:** a GraphQL document is read by its structure: its operation's name past comments and white space,
  its variables' defaults where a variable is not sent, the look's fields and `rateLimit` under their aliases. A
  read whose selection, list or object value or list type is nested deeper than 64 levels, or that gives one name to
  two different fields, is refused with an error and no data.
- **A read is sent again:** the client repeats a query or a GET after a cut, a 502 or a 501, so a test that plans one
  such fault for a read sees two requests; `withRetry(Retry.NONE)` sends each once.
- **Gaps:** a request no route answers gets 501 naming it, and is recorded as `unknown`. A mutation's selection
  asking for a field the fake does not model is refused with a GraphQL error naming the field.
- **Malformed requests:** a body above 10 MB gets 413 and one that is no JSON 400 `Problems parsing JSON`, both
  recorded as `malformed`. A mutation whose variable is missing or malformed is refused whole, with errors and no
  data, before any part is applied, as GitHub checks a request first. A failure of the fake itself, an error such as a
  stack overflow included, answers 500 and is recorded.
- **Changes:** the board is changed under its lock through `board().change(...)`, as the fake's own writes change it.
  `board().retime((index, at) -> ...)` gives every item, archived ones too, a new `updatedAt` from its index in the
  project's order and its old time, refusing a null time before any item changes, and moves the project's time on to
  at least the newest, so a board lumps its items on a few days.
- **Rate limits:** one budget per resource, `core` for REST and `graphql` for GraphQL, GitHub's 5,000 an hour
  unless `rateLimit(perHour)` sets another. A REST request spends 1, a 304 nothing; a GraphQL query spends its cost
  as GitHub documents it, which its `rateLimit { cost remaining resetAt }` answers: the requests each connection
  needs at its `first` or `last`, as if every page were full, nested connections multiplied and a `nodes(ids:)` list
  by its ids, divided by 100, rounded, at least 1, matching every recorded cost; a mutation spends 1. Every answer
  carries the `x-ratelimit-*` headers of its budget as its own spending left it. A spent budget answers GitHub's
  primary rate limit, REST 403 `API rate limit exceeded.` with `x-ratelimit-remaining` 0 and its reset, and GraphQL
  200 with `RATE_LIMITED`, a request the fake cannot read included, until the board's clock passes its reset, one
  hour after the first request that spent from it.
- **Issue fields:** every board's organization holds GitHub's default issue fields, as recorded: Priority (Urgent,
  High, Medium, Low), Start date, Target date and Effort (High, Medium, Low), and no issue holds a value at first.
  Their ids are the fake's own, not GitHub's, so a caller takes them from `GET /orgs/{org}/issue-fields`, which
  answers them; an issue's REST create or update with `issue_field_values` replaces
  all of its values with those sent, a select value by its option's name, a date as a day, and every REST issue
  lists them in `issue_field_values` and GraphQL's `issueFieldValues` them all, a select value with its name. A value
  sent again unchanged keeps its node id. An unknown field or option,
  or a value of the wrong kind, is refused 422 and changes nothing. A value set or removed moves the issue's
  `updatedAt`, its item's 1 s later and the project's to the item's; a later change within that second leaves the
  project's time where it is, never moving it back.
- **REST shapes:** an issue, user, label, type and comment are rendered once, for reads and writes alike, with every API
  URL under the base the request was sent to, `Location` included.
- **Callers:** every request, to a GitHub route or the control endpoint, whose `Host` is not the loopback address or
  `localhost` with the fake's port, or that carries an `Origin`, as a page in a browser does, is refused 403 and not
  recorded.
- **Entity tags:** a REST read's 200 carries a strong `ETag`, as GitHub's do, the same under either `Host`; an
  `If-None-Match` holding it, its weak form, a list naming it or `*` gets 304.
- **Item cursors:** a page's cursor names the item it follows. Once that item is off the board, the cursor goes on
  after the item that held its place, so the page after it is the same, as GitHub's is.
- **Other cursors:** the cursor of every other list, a repository's open issue ids among them, is a place in the list
  as it stands at each read; an issue closed before the cursor between two pages moves the next page by one, where
  GitHub's cursor names the issue's creation time.
- **Times:** every time the fake writes, in reads, writes and the control endpoint, is to the second, as GitHub
  writes it.

## Running it as a process

`org.fuin.porelo.forge.github.fake.FakeGitHubMain` runs the fake as its own process, for a caller in another
process or language. It generates a board with `BoardGenerator` and the system's clock, and starts the fake on it.

- **Arguments:** `--size small|real|large` or `--shape <shape.json>`, a `BoardShape` as JSON of at most 1 MB, one of
  the two;
  `--seed <n>`, default 1; `--org <login>`, default `fake-org`; `--project <number>`, default 1; `--port <n>`,
  default 0 for a free port; `--wait <factor>`, default 0, the share of each charged time the fake waits
  (`CostModel.measured().waiting(factor)`). A wrong or missing argument stops it with status 2 and its usage.
- **The line:** once it listens, it prints exactly one line to standard output, `fake GitHub at <base>`, such as
  `fake GitHub at http://127.0.0.1:41234/`, so a caller waits for that line and reads the base from it.
- **Its end:** it runs until its standard input closes or the process is stopped.

### The control endpoint

Under `/_fake/`, which is never a GitHub path, the fake answers its caller. These requests are not recorded,
charged or faulted. A malformed one answers 400 with a `message`, an unknown one 404, one whose body is above 64 KB
413. One whose `Host` is not the loopback address or `localhost` with the fake's port, or that carries an `Origin`,
as a page in a browser does, is refused 403.

| Request | Does |
|---|---|
| `GET /_fake/served` | the record: a list of `{method, path, kind, status, bytes, chargedMillis, fault, startMillis, endMillis}` |
| `POST /_fake/served/clear` | empties the record |
| `GET /_fake/charged` | `{chargedMillis, elapsedMillis}`: the time charged for the record, and its longest chain |
| `POST /_fake/faults` with `{count, kindPrefix, fault}` | plans a fault, a `Fault` by name, as `faults().next(...)` does |
| `POST /_fake/faults/clear` | drops every planned fault |
| `POST /_fake/edits` with a list of edits | applies them in order, answering `{applied, opened}` with the new and moved issues |
| `POST /_fake/clock` with `{advanceSeconds}` | moves the board's clock on, answering `{now}`; a move past the last instant is refused 400 |

### Edits

Edits stand for a person changing the board on GitHub outside the programs under test. A script applies under the
board's lock, as one change; an edit that fails stops it with 400 naming the edit, and the ones before it stay
applied. Issues are named `owner/repo#number`, items by their index in the board's order or their node id. In process,
`Edits` makes the same changes on a `Board`.

- `{"edit":"move","item":<index or id>,"status":"<option name>"}` sets the item's `Status` value;
- `{"edit":"close","issue":"<owner/repo#n>"}` closes the issue as completed;
- `{"edit":"newIssue","repo":"<owner/name>","title":"...","onBoard":true}` opens an issue with the repository's next
  number, its item at the board's end when `onBoard` is true;
- `{"edit":"title","issue":"<owner/repo#n>","title":"..."}` retitles the issue;
- `{"edit":"comment","issue":"<owner/repo#n>","body":"..."}` comments on the issue as someone else;
- `{"edit":"link","parent":"<owner/repo#n>","sub":"<owner/repo#n>"}` makes the second a sub-issue of the first;
- `{"edit":"archive","item":"<id>"}` and `{"edit":"unarchive","item":"<id>"}` archive the item and bring it back;
- `{"edit":"transfer","issue":"<owner/repo#n>","repo":"<owner/name>"}` moves the issue to another repository, where it
  gets a new node id and that repository's next number, its new reference among `opened`; its labels stay behind;
- `{"edit":"delete","issue":"<owner/repo#n>"}` deletes the issue.

Each moves `updatedAt`: a value moves the item's and the project's, never the issue's; a close or a new issue on the
board moves the item's, the issue's and the project's; a close, a title or a new issue off the board moves only the
issue's; a title of an issue on the board moves the issue's, the item's and the project's; a comment moves only the
issue's, with its comment count; a link moves none; a reorder moves the item's and the project's. An archive or
unarchive moves the item's and the project's and leaves the issue's, and the item list and its count leave an archived
item out. A transfer moves the issue's, the item's and the project's; the item stays, holding the issue's new id, and
the old id is known no more; GitHub moves the item about 2 s after the issue, the fake at once. A delete takes the
issue and its item away; an issue on the board lowers the item count and moves the project's time;
no issue names a deleted one as parent, sub-issue or blocker after it. As measured on
GitHub, a comment changes the tag of its repository's open-issue list, the newest time a look reads, and the tag of
the item-list page holding the issue, if any, but no other page. The item filter `updated:` selects by the item's
own `updatedAt`, as GitHub's does, so a comment leaves its item out of it. As measured on GitHub, `repo:a,b` selects
the items of either repository, `-repo:a` every item not of it, and the terms of a filter all hold for an item it
selects, in the project's order. The fake takes any number of names in either form, so `-repo:a,b` selects every item
of none of them, a draft included; an empty name, as in `repo:a,`, is not understood and selects nothing. Setting a single-select field's options
anew gives every option a new id, empties every item's value of that field and moves no time, as no change of a
field's definition does on GitHub.

## Recording the real board's shape

`org.fuin.porelo.forge.github.fake.Recorder` reads a real organization project once, so that generated boards and
the cost model can match it. It uses only read calls of `porelo-forge-client-github` against
`https://api.github.com/`:

- the project's fields, every page of its items (a page GitHub ends for its resources is asked again at half its
  size) and every page of its item stamps;
- the first REST page of its items twice, the second with the first's entity tag, to time a 304;
- for each repository the board's issues lie in, the first page of its issues twice in the same way, and its labels;
- up to 100 of the board's issues by number, and the comments of up to 20.

It writes two files into the output directory:

- `shape.json`: a `BoardShape`, read back with `Shapes.read(Path)`. It holds counts and distributions only:
  repositories, items, drafts (items without an issue), the closed share, stories and their mean sub-issues, the
  blocked share, the mean labels of a repository and of an issue, the mean comments of the issues sampled, body sizes
  at percentiles 50, 90 and 99, the mean title size, the status field's options, the other fields, and the issues on
  the repositories' first issue pages that are not on the board, a lower bound where a repository has more.
- `times.json`: per request kind, such as `GraphQL ProjectItems` or `GET /repos/{owner}/{repo}/issues` and the same
  with ` 304`, the count, the body bytes and the minimum, median, 90th percentile and maximum milliseconds.

**Neither file holds content**: no title, body, login, label name, repository name or id; paths appear only as
templates. The directory must not lie inside a git checkout and must be new or empty; it is made readable by its
owner alone, and so are its files. The token is read as the first line of standard input, never from an argument,
and is written nowhere.

```shell
java -cp <jars> org.fuin.porelo.forge.github.fake.Recorder --org <login> --project <number> --out <directory> < <token file>
```

`<jars>` are this module's jar, `porelo-forge-client-github`, Jackson and jspecify. The run exits 0 when both files
are written, 2 for unusable arguments, input or output directory, and 1 when a read fails, saying why.
