# Porelo Forge Clients

> **Just hatched.** Interfaces, formats and even the purpose may change any day. Use it only to try ideas, never to
> build on.

Small Java libraries that talk to a forge, the website a project's code is kept and reviewed on, such as GitHub or
Forgejo. A program uses one to read a pull request (a proposed change), write a review with its comments, answer a
comment, report the result of a check, or read who an account is and which keys it has, without writing the web
requests itself. Porelo's adapters use them; any other Java program may too.

There is one library per forge:

- **GitHub**, `porelo-forge-client-github`, for github.com.
- **Forgejo**, `porelo-forge-client-forgejo`, for the open-source forge Forgejo, release 17, on a server of one's own.

Each covers only what a code review and a build need, never the forge's whole interface. For example, listing the
open pull requests of a repository on GitHub:

```java
HttpClient http = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build();
GitHubClient github = new GitHubClient(URI.create("https://api.github.com/"), http);
Page<PullRequestSimple> open = github.pulls(token, "owner", "repo", "open", 1, 50);
```

`token` is the person's or program's access token for the forge; the library passes it with each call and never keeps
it.

## How to install it

A library is a Maven dependency. No release is published yet: each change on the main branch publishes
`0.1.0-SNAPSHOT` to Maven Central's snapshot repository, which the project's `pom.xml` names:

```xml
<repositories>
    <repository>
        <id>central.sonatype.snapshots</id>
        <url>https://central.sonatype.com/repository/maven-snapshots/</url>
        <releases><enabled>false</enabled></releases>
        <snapshots><enabled>true</enabled></snapshots>
    </repository>
</repositories>

<dependencies>
    <dependency>
        <groupId>org.fuin.porelo</groupId>
        <artifactId>porelo-forge-client-github</artifactId>
        <version>0.1.0-SNAPSHOT</version>
    </dependency>
</dependencies>
```

For Forgejo, the artifact is `porelo-forge-client-forgejo`. It needs Java 25 and brings only Jackson and JSpecify
with it. To see that it works, read an account's public SSH keys on GitHub, a call that needs no token:

```java
GitHubClient github = new GitHubClient(URI.create("https://api.github.com/"),
        HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build());
github.keys("octocat", 1, 10).items().forEach(key -> System.out.println(key.key()));
```

It prints one key per line. A call that fails, at the forge or on the way there, throws a `GitHubException` (a
`ForgejoException` from the Forgejo library), carrying the forge's status and its own words when it answered.

## A short technical overview

- **Each library speaks its forge's own terms and knows nothing of Porelo**: an adapter of Porelo translates what it
  returns. It uses the JDK's own `HttpClient`, which the caller makes and owns, and Jackson to read JSON.
- **The data types are generated, the calls are written by hand**: each library keeps a filtered copy of its forge's
  published interface description (OpenAPI), and the build makes one Java record per type from it, as
  [How a client's records are made](records.md) shows.
- **Every library is tested against its forge's recorded answers**, with no network.
- What each library covers, call by call, is in its own description: [GitHub](../clients/github/README.md) and
  [Forgejo](../clients/forgejo/README.md). What holds and why is in the [decisions](decisions.md).
