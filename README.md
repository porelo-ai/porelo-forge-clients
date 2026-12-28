# porelo-forge-clients

<img src="doc/images/crazy-chicken.svg" width="350" alt="Crazy chicken - just hatched">

> **Crazy chicken - just hatched.** Interfaces, formats and even the purpose may change any day. Use it only to try ideas, never to build on.

Small Java libraries that let a program talk to a forge, the website a project's code is kept and reviewed on,
without writing the web requests itself.

- **One library per forge**: GitHub and Forgejo.
- **Pull requests, reviews and checks**: read a pull request, write a review with its comments, report a check's
  result, read who an account is.
- **Issues and boards on GitHub**: issues with their comments, labels, fields, sub-issues and blockers, and an
  organization's project board.
- **Only what Porelo's code review, build and planning need**, never a forge's whole interface.
- **For any Java program**: Porelo's adapters use them; any other program may too.

Listing a repository's open pull requests on GitHub:

```java
HttpClient jdk = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
Http http = new Http(jdk, HttpObserver.NONE);
GitHubClient github = new GitHubClient(URI.create("https://api.github.com/"), http);
Page<PullRequestSimple> open = github.pulls(token, "owner", "repo", "open", 1, 50);
```

## How to install it

Add `org.fuin.porelo:porelo-forge-client-github` (or `porelo-forge-client-forgejo`) as a Maven dependency, version
`0.1.0-SNAPSHOT` from Maven Central's snapshot repository; it needs Java 25. The [documentation](doc/index.md) shows
the full snippet and a first call to see that it works.

## A short technical overview

- [clients](clients/README.md) - the published forge clients, one module per forge.
- [openapi-extract](openapi-extract/README.md) - the command that keeps a client's extract of a forge's pinned
  OpenAPI description, built here and never published.
- [openapi-templates](openapi-templates/README.md) - the overridden openapi-generator templates the records are
  generated with, published under Apache-2.0 for other projects to generate the same records.
- [openapi-records](openapi-records/README.md) - the check that the records every client generates compile under
  NullAway and read JSON as the clients need, built here and never published.

A client knows nothing of Porelo and needs at run time only the JDK's `java.net.http.HttpClient`, Jackson and this
repository's [http](clients/http/README.md), which can tell an observer of each request, and
[common](clients/common/README.md), which says what a forge answered to a failed call; a dependency on any other
Porelo artifact fails the build. Its records are generated from its forge's OpenAPI description, as
[doc/records.md](doc/records.md) describes, and its tests run against the forge's recorded answers, with no network.
The decisions are in [doc/decisions.md](doc/decisions.md). It builds with `./mvnw -B -s settings.xml verify` on JDK 25;
how to contribute is in [CONTRIBUTING.md](CONTRIBUTING.md), how to report a vulnerability in [SECURITY.md](SECURITY.md).
Licensed LGPL-3.0-or-later ([LICENSE](LICENSE)); `openapi-templates` alone is Apache-2.0, as the generator's templates
it copies are.
