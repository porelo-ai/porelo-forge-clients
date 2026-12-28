package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.fuin.porelo.forge.github.model.IssuesCreateRequest;
import org.fuin.porelo.forge.github.model.PrivateUser;
import org.fuin.porelo.forge.github.model.PublicUser;
import org.fuin.porelo.forge.github.model.UsersGetAuthenticated200Response;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;

/**
 * Manual-only recorder of the attachment calls, with the organization member's token: a picture and
 * a video go up to the private test repository and come back, linked by an issue it closes again.
 * Of a public repository it reads one file attached on GitHub's page, by its address alone, without
 * a token and without its issue.
 */
public final class GitHubAttachmentRecorder {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String UUID = "00000000-0000-4000-8000-000000000001";

    /** One black pixel, whose bytes are no UTF-8. */
    static final byte[] PNG =
            Base64.getDecoder()
                    .decode(
                            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwAD"
                                    + "hgGAWjR9awAAAABJRU5ErkJggg==");

    /** The head of a video without a frame, all GitHub looks at. */
    private static final byte[] MP4 =
            HexFormat.of().parseHex("00000018667479706d703432000000006d70343269736f6d");

    private GitHubAttachmentRecorder() {}

    /** Records into the directory given, with the address of a file attached on GitHub's page. */
    public static void main(String[] args) throws Exception {
        if (args.length != 2)
            throw new IllegalArgumentException(
                    "Expected a recordings directory and the address of a file attached on"
                            + " GitHub's page of a public repository");
        Path directory =
                GitHubRecorder.checkedDirectory(Path.of(args[0]).toAbsolutePath().normalize());
        AttachmentLink onPage =
                AttachmentLink.of(URI.create(args[1])).filter(AttachmentLink::onPage).orElseThrow();
        String token = GitHubFixture.required(System.getenv(), "LIVE_GITHUB_REVIEWER_TOKEN");
        try (var http =
                HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()) {
            var transport = new RecordingHttpClient(http);
            var client =
                    new GitHubClient(
                                    GitHubFixture.BASE,
                                    GitHubFixture.WEB,
                                    new Http(transport, HttpObserver.NONE),
                                    Strictness.STRICT)
                            .withRetry(Retry.NONE);
            String login = login(client.user(token));
            var repository = client.repository(token, GitHubFixture.OWNER, GitHubFixture.REPO);
            assertThat(repository._private()).as("the test repository is private").isTrue();
            transport.take();

            var captures = new ArrayList<GitHubScenario.Capture>();
            Attachment picture = upload(client, token, repository.id(), "pixel.png", PNG);
            captures.add(capture("uploadAttachment", transport));
            Attachment video = upload(client, token, repository.id(), "head_1.mp4", MP4);
            var issue =
                    client.createIssue(
                            token,
                            GitHubFixture.OWNER,
                            GitHubFixture.REPO,
                            request(picture.markdown()));
            try {
                transport.take();
                assertThat(download(client, transport, token, issue.number(), picture))
                        .as("the picture's bytes")
                        .isEqualTo(PNG);
                captures.add(capture("downloadAttachment", transport));
                assertThat(plain(http, picture))
                        .as("the plain address, without a token")
                        .isEqualTo(404);
            } finally {
                close(client, token, issue.number());
            }
            var second =
                    client.createIssue(
                            token,
                            GitHubFixture.OWNER,
                            GitHubFixture.REPO,
                            request("- video\n\n  " + video.markdown()));
            try {
                assertThat(download(client, transport, token, second.number(), video))
                        .as("the video's bytes")
                        .isEqualTo(MP4);
            } finally {
                close(client, token, second.number());
            }

            transport.take();
            var file = new ByteArrayOutputStream();
            client.downloadFromPage(onPage, file);
            captures.add(capture("downloadPageAttachment", transport));

            GitHubRecorder.writeAll(
                    directory,
                    captures,
                    new RecordingScrubber(List.of(token), GitHubIssueScenario.identities(login))
                            .keepingAttachmentHosts());
            System.out.println("recorded " + captures.size() + " attachment calls");
        }
    }

    /** Which of the two GitHub answers depends on what the token may read. */
    private static String login(UsersGetAuthenticated200Response user) {
        return switch (user) {
            case PrivateUser full -> full.login();
            case PublicUser part -> part.login();
            default -> throw new IllegalStateException("The token's account has no login");
        };
    }

    private static IssuesCreateRequest request(String text) throws Exception {
        return JSON.treeToValue(
                JSON.createObjectNode().put("title", "Attachment").put("body", text),
                IssuesCreateRequest.class);
    }

    private static void close(GitHubClient client, String token, long number) throws Exception {
        client.updateIssue(
                token,
                GitHubFixture.OWNER,
                GitHubFixture.REPO,
                number,
                JSON.treeToValue(
                        JSON.createObjectNode()
                                .put("state", "closed")
                                .put("state_reason", "not_planned"),
                        org.fuin.porelo.forge.github.model.IssuesUpdateRequest.class));
    }

    private static Attachment upload(
            GitHubClient client, String token, long repository, String name, byte[] file) {
        AttachmentType type = name.endsWith(".png") ? AttachmentType.PNG : AttachmentType.MP4;
        return client.uploadAttachment(
                token, repository, name, type, new ByteArrayInputStream(file), file.length);
    }

    /** Downloads once GitHub shows the attachment, keeping only the exchanges of that try. */
    private static byte[] download(
            GitHubClient client,
            RecordingHttpClient transport,
            String token,
            long issue,
            Attachment attachment)
            throws Exception {
        for (int tries = 1; ; tries++) {
            transport.take();
            var into = new ByteArrayOutputStream();
            try {
                client.downloadAttachment(
                        token,
                        GitHubFixture.OWNER,
                        GitHubFixture.REPO,
                        issue,
                        attachment.url(),
                        into);
                return into.toByteArray();
            } catch (GitHubException failure) {
                if (failure.kind() != FailureKind.ATTACHMENT_NOT_SHOWN || tries == 6) throw failure;
                Thread.sleep(Duration.ofSeconds(5));
            }
        }
    }

    private static int plain(HttpClient http, Attachment attachment) throws Exception {
        return http.send(
                        HttpRequest.newBuilder(attachment.url())
                                .timeout(Duration.ofSeconds(30))
                                .build(),
                        HttpResponse.BodyHandlers.discarding())
                .statusCode();
    }

    /** One recording, with an invented number and id wherever GitHub's says whose file it is. */
    private static GitHubScenario.Capture capture(String name, RecordingHttpClient transport)
            throws Exception {
        List<ObjectNode> exchanges =
                transport.take().stream().map(GitHubAttachmentRecorder::invented).toList();
        ObjectNode recording = exchanges.getFirst().deepCopy();
        recording.set("exchanges", JSON.valueToTree(exchanges));
        return new GitHubScenario.Capture(name, recording);
    }

    static ObjectNode invented(ObjectNode exchange) {
        String text =
                exchange.toString()
                        .replaceAll("repository_id=[0-9]+", "repository_id=1")
                        .replaceAll(
                                "[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}",
                                UUID)
                        .replaceAll(
                                "(private-user-images\\.githubusercontent\\.com)/[0-9]+/[0-9]+-",
                                "$1/1/2-")
                        .replaceAll("(user-attachments/files)/[0-9]+/", "$1/1/")
                        .replaceAll("(objects\\.githubusercontent\\.com)/[^\"?]*", "$1/attachment");
        try {
            return (ObjectNode) JSON.readTree(text);
        } catch (com.fasterxml.jackson.core.JsonProcessingException broken) {
            throw new IllegalStateException("An invented name broke the recording", broken);
        }
    }
}
