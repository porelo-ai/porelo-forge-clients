package org.fuin.porelo.forge.forgejo;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import java.net.URI;
import java.net.http.HttpHeaders;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.fuin.porelo.forge.forgejo.model.CreateIssueCommentOption;
import org.fuin.porelo.forge.http.Before;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Observed;
import org.fuin.porelo.forge.http.Retry;
import org.fuin.porelo.forge.http.Route;
import org.junit.jupiter.api.Test;

/**
 * What an observer is told of this client's requests. Harm: a request nobody can trace, or a
 * secret, an argument or a made-up name written into a trace.
 */
class ForgejoObservedTest {
    private static final URI BASE = URI.create("https://example.org/api/v1/");
    private static final String TOKEN = "planted-token";
    private static final String TRACE = "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01";
    private static final String LOGS = "/repos/{owner}/{repo}/actions/jobs/{job_id}/logs";

    private final ReplayHttpClient transport = new ReplayHttpClient();
    private final Recorder observer = new Recorder();
    private final ForgejoClient client =
            new ForgejoClient(BASE, new Http(transport, observer)).withRetry(Retry.NONE);

    // Harm: a key the collector does not know is dropped without a word.
    @Test
    void theRepositorysKeyIsInTheOneListOfKeys() throws Exception {
        try (var in = getClass().getResourceAsStream("/attribute-keys.txt")) {
            assertThat(new String(in.readAllBytes()).lines())
                    .as("the list")
                    .contains(ForgejoClient.REPOSITORY);
        }
    }

    @Test
    void aCallIsToldOnceWithItsRouteHostStatusAndBytes() {
        transport.answer(200, Map.of(), "{\"id\":7}");

        client.user(TOKEN);

        assertThat(observer.calls)
                .as("everything told of one call without a repository")
                .containsExactly(
                        "begin forgejo GET /user example.org 443",
                        "answered 200 {}",
                        "sent 0",
                        "ended 8",
                        "close");
    }

    @Test
    void theKeyPageIsToldByItsRouteWithoutTheLogin() {
        transport.answer(200, Map.of("Content-Type", List.of("text/plain")), "ssh-ed25519 A");

        client.plainKeys("planted-login");

        assertThat(observer.calls)
                .as("everything told of the key page")
                .containsExactly(
                        "begin forgejo GET /{username}.keys example.org 443",
                        "answered 200 {}",
                        "sent 0",
                        "ended 13",
                        "close");
    }

    @Test
    void nothingACallerPassesReachesTheObserverWhenTheRepositoryIsUnknown() {
        List<Runnable> calls =
                List.of(
                        () -> client.pull(TOKEN, "planted-owner", "planted-repo", 987654),
                        () -> client.branch(TOKEN, "planted-owner", "planted-repo", "planted/ref"),
                        () -> client.runs(TOKEN, "planted-owner", "planted-repo", "planted", 1, 5),
                        () -> client.permission(TOKEN, "planted-owner", "planted-repo", "planted"),
                        () ->
                                client.createIssueComment(
                                        TOKEN,
                                        "planted-owner",
                                        "planted-repo",
                                        987654,
                                        new CreateIssueCommentOption("planted-body", null)),
                        () -> client.jobLogs(TOKEN, "planted-owner", "planted-repo", 987654));
        for (Runnable call : calls) {
            transport.answer(
                    404,
                    Map.of("X-Planted", List.of("planted-header")),
                    "{\"message\":\"planted-answer\"}");
            var failure = catchThrowableOfType(ForgejoException.class, call::run);
            assertThat(failure.status()).as("Forgejo does not know it").isEqualTo(404);
        }

        assertThat(transport.requests).as("every call was sent").hasSize(calls.size());
        assertNothingPlanted();
        assertThat(observer.details())
                .as("a name Forgejo does not know is never told")
                .hasSize(calls.size())
                .containsOnly("detail porelo.repository unknown");
    }

    @Test
    void onlyTheRepositoryIsToldByNameOnceForgejoAnswered() {
        transport.answer(200, Map.of(), "{}").answer(200, Map.of(), "{}").answer(204, Map.of(), "");

        client.branch(TOKEN, "an.owner", "repo", "planted/ref");
        client.createIssueComment(
                TOKEN, "an.owner", "repo", 987654, new CreateIssueCommentOption("planted", null));
        client.deleteLabel(TOKEN, "an.owner", "repo", 987654);

        assertThat(observer.details())
                .as("the repository as the caller named it")
                .hasSize(3)
                .containsOnly("detail porelo.repository an.owner/repo");
        assertNothingPlanted();
    }

    @Test
    void theStatusDecidesWhetherTheRepositoryIsNamed() {
        for (int status : List.of(304, 301, 302, 401, 403, 500)) {
            transport.answer(status, Map.of(), "");
            catchThrowableOfType(
                    ForgejoException.class, () -> client.repository(TOKEN, "owner", "repo"));
        }

        assertThat(observer.details())
                .as("of these only a 304 says that Forgejo knows the repository")
                .containsExactly(
                        "detail porelo.repository owner/repo",
                        "detail porelo.repository unknown",
                        "detail porelo.repository unknown",
                        "detail porelo.repository unknown",
                        "detail porelo.repository unknown",
                        "detail porelo.repository unknown");
    }

    @Test
    void aJobLogsRedirectIsToldAsTheLogAndItsStoreInOneTrace() {
        transport
                .answer(
                        302,
                        Map.of(
                                "Location",
                                List.of("https://store.example.net/planted-log?planted=1")),
                        "")
                .answer(200, Map.of(), "done");

        assertThat(client.jobLogs(TOKEN, "owner", "repo", 987654).text())
                .as("the log is read")
                .isEqualTo("done");

        assertThat(observer.calls)
                .as("both steps, the store by its host alone")
                .containsExactly(
                        "begin forgejo GET " + LOGS + " example.org 443",
                        "answered 302 {}",
                        "sent 0",
                        "ended 0",
                        "detail porelo.repository owner/repo",
                        "close",
                        "begin forgejo GET /{log} store.example.net 443",
                        "answered 200 {}",
                        "sent 0",
                        "ended 4",
                        "close");
        assertThat(transport.requests)
                .as("both steps carry the observer's trace")
                .hasSize(2)
                .allSatisfy(
                        request ->
                                assertThat(request.headers().allValues("traceparent"))
                                        .as("the trace sent to %s", request.uri().getHost())
                                        .containsExactly(TRACE));
    }

    // Prevents a file store beside the API from being recorded as the API itself.
    @Test
    void aStepIsToldAsTheApisOnlyWhenItsAddressIs() {
        transport
                .answer(302, Map.of("Location", List.of("/api/v1/repos/owner/new/log")), "")
                .answer(302, Map.of("Location", List.of("/storage/planted-log")), "")
                .answer(
                        302,
                        Map.of(
                                "Location",
                                List.of("https://example.org/api/v1/../../storage/planted-log")),
                        "")
                .answer(200, Map.of(), "done");

        client.jobLogs(TOKEN, "owner", "repo", 1);

        assertThat(observer.calls)
                .filteredOn(call -> call.startsWith("begin"))
                .as("the route of each step on the API's own origin")
                .containsExactly(
                        "begin forgejo GET " + LOGS + " example.org 443",
                        "begin forgejo GET " + LOGS + " example.org 443",
                        "begin forgejo GET /{log} example.org 443",
                        "begin forgejo GET /{log} example.org 443");
    }

    private void assertNothingPlanted() {
        assertThat(observer.calls)
                .as("nothing the observer got holds a planted value")
                .isNotEmpty()
                .noneMatch(call -> call.contains("planted") || call.contains("987654"));
    }

    /** Writes down everything it is told, one line a call, and gives every request one trace. */
    private static final class Recorder implements HttpObserver {
        final List<String> calls = new ArrayList<>();

        List<String> details() {
            return calls.stream().filter(call -> call.startsWith("detail")).toList();
        }

        @Override
        public Observed begin(Route route, String host, int port) {
            calls.add(
                    String.join(
                            " ",
                            "begin",
                            route.target(),
                            route.method(),
                            route.template(),
                            host,
                            Integer.toString(port)));
            return new Observed() {
                @Override
                public Map<String, String> headers() {
                    return Map.of("traceparent", TRACE);
                }

                @Override
                public void before(Before before) {
                    calls.add("before " + before);
                }

                @Override
                public void sent(long bytes) {
                    calls.add("sent " + bytes);
                }

                @Override
                public void answered(int status, HttpHeaders headers) {
                    calls.add("answered " + status + " " + headers.map());
                }

                @Override
                public void ended(long bytes) {
                    calls.add("ended " + bytes);
                }

                @Override
                public void failed(String errorType) {
                    calls.add("failed " + errorType);
                }

                @Override
                public void detail(String key, String value) {
                    calls.add("detail " + key + " " + value);
                }

                @Override
                public void detail(String key, long value) {
                    calls.add("detail " + key + " " + value);
                }

                @Override
                public void close() {
                    calls.add("close");
                }
            };
        }
    }
}
