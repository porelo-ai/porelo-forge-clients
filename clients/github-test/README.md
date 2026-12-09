# GitHub client test support

`org.fuin.porelo:porelo-forge-client-github-test` is a local fake GitHub on the HTTP level. It answers REST and
GraphQL as `porelo-forge-client-github` asks them, from a board of the size a test asks for. Other repositories' tests
start their delivered programs against it in place of `api.github.com`. Nothing of it runs in production.

## Use

```java
try (var github = FakeGitHub.start(board, CostModel.measured())) {
    var client = new GitHubClient(github.base(), HttpClient.newHttpClient(), Strictness.STRICT);
    // ... run the program under test against github.base() ...
    List<Served> requests = github.served();
}
```

- `base()` is `http://127.0.0.1:<port>/`, a free port on the loopback address. The client accepts an `http` base.
- **The record:** `served()` holds every answered request in order: its method, path, kind (such as
  `GraphQL ProjectItems` or `GET /repos/{owner}/{repo}/issues`), status, body bytes, the time charged and the fault
  applied. `clearServed()` empties it between cases, and `charged()` sums the time.
- **Time:** `CostModel` charges each answer a latency by its kind, plus its bytes at a bandwidth. `measured()` holds
  the times measured against github.com. The fake does not wait unless `waiting(factor)` asks it to, so a run over a
  board of real size takes seconds while its charged time says what GitHub would have taken.
- **Faults:** `faults().next(count, kindPrefix, fault)` answers the next requests of a kind with a primary or
  secondary rate limit, GraphQL's `RATE_LIMITED`, a 502 that has applied a write's first part, or a cut connection.
- **Gaps:** a request no route answers gets 501 naming it, and is recorded as `unknown`.
- **Changes:** the board is changed under its lock through `board().change(...)`, as the fake's own writes change it.
- **Rate limits:** every answer carries the rate limit headers; a 304 does not count against the limit.

## Running it as a process

`org.fuin.porelo.forge.github.fake.FakeGitHubMain` runs the fake as its own process, for a caller in another
process or language. It generates a board with `BoardGenerator` and the system's clock, and starts the fake on it.

- **Arguments:** `--size small|real|large` or `--shape <shape.json>`, a `BoardShape` as JSON, one of the two;
  `--seed <n>`, default 1; `--org <login>`, default `fake-org`; `--project <number>`, default 1; `--port <n>`,
  default 0 for a free port; `--wait <factor>`, default 0, the share of each charged time the fake waits
  (`CostModel.measured().waiting(factor)`). A wrong or missing argument stops it with status 2 and its usage.
- **The line:** once it listens, it prints exactly one line to standard output, `fake GitHub at <base>`, such as
  `fake GitHub at http://127.0.0.1:41234/`, so a caller waits for that line and reads the base from it.
- **Its end:** it runs until its standard input closes or the process is stopped.

### The control endpoint

Under `/_fake/`, which is never a GitHub path, the fake answers its caller. These requests are not recorded,
charged or faulted. A malformed one answers 400 with a `message`, an unknown one 404.

| Request | Does |
|---|---|
| `GET /_fake/served` | the record: a list of `{method, path, kind, status, bytes, chargedMillis, fault}` |
| `POST /_fake/served/clear` | empties the record |
| `GET /_fake/charged` | `{chargedMillis}`, the time charged for the record |
| `POST /_fake/faults` with `{count, kindPrefix, fault}` | plans a fault, a `Fault` by name, as `faults().next(...)` does |
| `POST /_fake/faults/clear` | drops every planned fault |
| `POST /_fake/edits` with a list of edits | applies them in order, answering `{applied, opened}` with the new issues |
| `POST /_fake/clock` with `{advanceSeconds}` | moves the board's clock on, answering `{now}` |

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
- `{"edit":"link","parent":"<owner/repo#n>","sub":"<owner/repo#n>"}` makes the second a sub-issue of the first.

Each moves `updatedAt`: a value, a close or a new issue on the board moves the item's, the issue's and
the project's; a close or a new issue off the board moves only the issue's; a title moves the issue's alone; a link
moves none.
