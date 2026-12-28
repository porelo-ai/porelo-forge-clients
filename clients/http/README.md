# Forge HTTP

`org.fuin.porelo:porelo-forge-http` sends a request through the JDK's `HttpClient` and tells an observer of it: the
route's template, host, status, bytes both ways, the number of the try, waits and the rate limit left. It knows no
forge, no tracing library and no metric; the observer makes those of what it is told. Its second task is `Retry`, which
tries a call again after a growing wait, for any caller, also one that sends by other means.

- **It depends on the JDK alone** (beside JSpecify's annotations), and never on a client.
- **The observer never gets** an address, a query, a path argument, a body, a token or a failure's message.
- **`Http.send`** sends the trace context the observer gives, in place of one the request has. **`Http.observe`** reports
  a request the caller sends by itself. **`Http.carried`** takes the trace and `Http.BEFORE` to another thread.
- **A request's timeout** holds until its answer's body is read, where the JDK's own ends with the headers. A body handed
  out as a stream (`BodyHandlers.ofInputStream`) is not cut, and a request without a timeout has no limit.
- **`HttpObserver.NONE`** leaves every request as it is.
- **`Retry` repeats only what its caller judges repeatable**, since it cannot tell a read from a write. `Retry.STANDARD`
  tries at most 4 times, with waits from 1 second up to 60; `Retry.NONE` tries once. It ends with the last failure,
  without a wait, when a service asks for a longer one or the wait does not end before the time left. The work limits
  each of its tries to that time by itself.
- **It writes no log line**: `Retry.telling` hands each failed try that is followed by another to the caller.

```java
Http http = new Http(client, observer);
Route route = new Route("github", "GET", "/repos/{owner}/{repo}");
URI address = URI.create("https://api.github.com" + route.path("octocat", "hello"));
try (Sent<String> sent = http.send(route, HttpRequest.newBuilder(address), BodyHandlers.ofString())) {
    String body = sent.response().body();
}
```

A read that is tried again after a lost connection:

```java
String body = Retry.STANDARD.telling(failed -> log(failed)).call(
        Duration.ofSeconds(30),
        failure -> failure instanceof ConnectException ? Retry.Again.YES : Retry.Again.NO,
        () -> read(http, route, address));
```
