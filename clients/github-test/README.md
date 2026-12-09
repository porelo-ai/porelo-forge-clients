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
