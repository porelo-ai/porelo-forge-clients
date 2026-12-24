# Forge HTTP

`org.fuin.porelo:porelo-forge-http` sends a request through the JDK's `HttpClient` and tells an observer of it: the
route's template, host, status, bytes both ways, the number of the try, waits and the rate limit left. It knows no
forge, no tracing library and no metric; the observer makes those of what it is told.

- **It depends on the JDK alone** (beside JSpecify's annotations), and never on a client.
- **The observer never gets** an address, a query, a path argument, a body, a token or a failure's message.
- **`Http.send`** sends the trace context the observer gives, in place of one the request has. **`Http.observe`** reports
  a request the caller sends by itself. **`Http.carried`** takes the trace and `Http.BEFORE` to another thread.
- **A request's timeout** holds until its answer's body is read, where the JDK's own ends with the headers. A body handed
  out as a stream (`BodyHandlers.ofInputStream`) is not cut, and a request without a timeout has no limit.
- **`HttpObserver.NONE`** leaves every request as it is.

```java
Http http = new Http(client, observer);
Route route = new Route("github", "GET", "/repos/{owner}/{repo}");
URI address = URI.create("https://api.github.com" + route.path("octocat", "hello"));
try (Sent<String> sent = http.send(route, HttpRequest.newBuilder(address), BodyHandlers.ofString())) {
    String body = sent.response().body();
}
```
