package org.fuin.porelo.forge.github;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.catchThrowable;
import static org.assertj.core.api.Assertions.catchThrowableOfType;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Flow;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient.Answer;
import org.fuin.porelo.forge.http.Http;
import org.fuin.porelo.forge.http.HttpObserver;
import org.fuin.porelo.forge.http.Retry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Replays what GitHub answered to an upload and to the downloads, and what it might answer. */
class GitHubAttachmentsTest {
    private static final String TOKEN = "synthetic-access-token";
    private static final String UUID = "00000000-0000-4000-8000-000000000001";
    private static final URI ASSET =
            URI.create("https://github.com/user-attachments/assets/" + UUID);
    private static final URI ON_PAGE =
            URI.create("https://github.com/user-attachments/files/1/test.zip");
    private static final String SIGNED =
            "https://private-user-images.githubusercontent.com/1/2-" + UUID + ".png";
    private static final String JWT = "planted-jwt";
    private static final byte[] FILE = {(byte) 0x89, 'P', 'N', 'G', (byte) 0xff, 0};
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ReplayHttpClient http = new ReplayHttpClient();
    private final List<Exchange> told = new ArrayList<>();
    private final GitHubClient client = client("https://api.github.com/");
    private final ByteArrayOutputStream into = new ByteArrayOutputStream();

    private GitHubClient client(String base) {
        return new GitHubClient(
                        URI.create(base), new Http(http, HttpObserver.NONE), Strictness.STRICT)
                .withRetry(Retry.NONE)
                .withListener(told::add);
    }

    // Upload

    @Test
    void anUploadSendsTheBytesToTheUploadHostAloneAndAnswersTheAddress() throws Exception {
        http.recording("uploadAttachment");

        Attachment made = upload("pixel.png", AttachmentType.PNG, GitHubAttachmentRecorder.PNG);

        assertThat(made.url()).as("the address GitHub answered").isEqualTo(ASSET);
        assertThat(made.markdown()).isEqualTo("![pixel.png](" + ASSET + ")");
        HttpRequest sent = http.requests().getFirst();
        assertThat(sent.uri())
                .isEqualTo(
                        URI.create(
                                "https://uploads.github.com/user-attachments/assets?content_type="
                                        + "image%2Fpng&name=pixel%2Epng&repository_id=7"));
        assertThat(sent.method()).isEqualTo("POST");
        assertThat(sent.headers().firstValue("Authorization")).contains("Bearer " + TOKEN);
        assertThat(sent.headers().firstValue("Content-Type")).contains("application/octet-stream");
        assertThat(sent.timeout()).contains(Duration.ofMinutes(5));
        assertThat(http.bodies().getFirst())
                .as("the file, byte for byte")
                .isEqualTo(GitHubAttachmentRecorder.PNG);
    }

    // Prevents the token of an Enterprise Server from being sent to github.com's upload host.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "https://ghe.example.org/api/v3/",
                "http://api.github.com/",
                "https://api.github.com.example.org/",
                "https://api.github.com:8443/",
                "https://api.github.com/x/"
            })
    void aClientOfAnyOtherApiSendsNothing(String base) {
        GitHubClient other = client(base);

        assertNotSent(
                () ->
                        other.uploadAttachment(
                                TOKEN,
                                7,
                                "a.png",
                                AttachmentType.PNG,
                                new ByteArrayInputStream(FILE),
                                FILE.length));
        assertNotSent(() -> other.downloadAttachment(TOKEN, "o", "r", 1, ASSET, into));
        assertNotSent(() -> other.downloadAttachment(TOKEN, "o", "r", 1, ON_PAGE, into));
    }

    @Test
    void aNameThatDoesNotFitOrBreaksTheLineSendsNothing() {
        for (String name : List.of("a.zip", "a.jpg", "png", ".png", "a\n.png", "a\u0085.png")) {
            assertThat(assertNotSent(() -> upload(name, AttachmentType.PNG, FILE)))
                    .as("the refusal of a name")
                    .hasMessageContaining("PNG, JPEG, GIF, SVG, MP4");
        }
        assertNotSent(() -> upload("a.png", AttachmentType.PNG, new byte[0]));
        assertThat(
                        catchThrowableOfType(
                                        GitHubException.class,
                                        () ->
                                                client.uploadAttachment(
                                                        "a\nb",
                                                        7,
                                                        "a.png",
                                                        AttachmentType.PNG,
                                                        InputStream.nullInputStream(),
                                                        1))
                                .kind())
                .as("a token that would break the header")
                .isEqualTo(FailureKind.CREDENTIAL_REFUSED);
        assertThat(http.requests()).isEmpty();
    }

    @Test
    void aNameStaysInsideItsQueryAndItsLink() {
        http.answer(201, Map.of(), "{\"url\":\"" + ASSET + "\"}");

        Attachment made = upload("a&name=b](x)\\!.mp4", AttachmentType.MP4, FILE);

        assertThat(http.requests().getFirst().uri().getRawQuery())
                .contains("&name=a%26name%3Db%5D%28x%29%5C%21%2Emp4&");
        assertThat(made.markdown()).isEqualTo("[a\\&name=b\\]\\(x\\)\\\\\\!.mp4](" + ASSET + ")");
    }

    // Prevents an upload that may stand from being sent again, or from being taken for refused.
    @Test
    void anUploadWithoutAUsableAnswerMayStand() {
        http.answer(0, Map.of(), "")
                .answer(201, Map.of(), "{\"url\":\"https://example.org/x\"}")
                .answer(201, Map.of(), "no json");
        for (int i = 1; i <= 3; i++) {
            var lost =
                    catchThrowableOfType(
                            GitHubException.class, () -> upload("a.png", AttachmentType.PNG, FILE));
            assertThat(lost.kind()).isEqualTo(FailureKind.WRITE_OUTCOME_UNKNOWN);
            assertThat(http.requests()).as("requests sent").hasSize(i);
        }
    }

    @ParameterizedTest
    @CsvSource({"401, CREDENTIAL_REFUSED", "422, REFUSED", "429, RATE_LIMITED"})
    void aRefusedUploadKeepsItsKind(int status, FailureKind kind) {
        http.answer(status, Map.of(), "{\"message\":\"said\"}");
        var refused =
                catchThrowableOfType(
                        GitHubException.class, () -> upload("a.png", AttachmentType.PNG, FILE));
        assertThat(refused.kind()).isEqualTo(kind);
        assertThat(refused).hasMessage("GitHub request failed: HTTP " + status + " (said)");
    }

    @Test
    void aFailureOfTheCallersStreamComesBackAndClosesNothing() {
        var own = new IOException("own");
        var closed = new ArrayList<String>();
        InputStream failing =
                new InputStream() {
                    @Override
                    public int read() throws IOException {
                        throw own;
                    }

                    @Override
                    public void close() {
                        closed.add("closed");
                    }
                };

        assertThat(
                        catchThrowable(
                                () ->
                                        client.uploadAttachment(
                                                TOKEN, 7, "a.png", AttachmentType.PNG, failing, 6)))
                .isInstanceOf(UncheckedIOException.class)
                .hasCause(own);
        assertThat(closed).as("the stream is the caller's").isEmpty();
    }

    // Download

    @Test
    void aDownloadWritesTheBytesAndSendsNoTokenToTheStore() throws Exception {
        http.recording("downloadAttachment");

        var got = client.downloadAttachment(TOKEN, "o", "r", 5, ASSET, into);

        assertThat(into.toByteArray())
                .as("bytes that are no text")
                .isEqualTo(GitHubAttachmentRecorder.PNG);
        assertThat(got)
                .isEqualTo(
                        new DownloadedAttachment("image/png", GitHubAttachmentRecorder.PNG.length));
        HttpRequest issue = http.requests().get(0);
        assertThat(issue.uri().toString()).isEqualTo("https://api.github.com/repos/o/r/issues/5");
        assertThat(issue.headers().firstValue("Accept"))
                .contains("application/vnd.github.html+json");
        HttpRequest store = http.requests().get(1);
        assertThat(store.uri().toString()).isEqualTo(SIGNED);
        assertThat(store.headers().map()).as("no token leaves GitHub's API").isEmpty();
        assertThat(store.timeout()).contains(Duration.ofMinutes(5));
    }

    @Test
    void aFileOfAPublicRepositoryComesFromThePagesStoreWithoutAToken() throws Exception {
        http.answer(repository(false)).recording("downloadPageAttachment");

        var got = client.downloadAttachment(TOKEN, "o", "r", 5, ON_PAGE, into);

        assertThat(got).isEqualTo(new DownloadedAttachment("application/zip", 193));
        assertThat(into.toByteArray()).startsWith('P', 'K').hasSize(193);
        for (HttpRequest request : http.requests().subList(1, 3))
            assertThat(request.headers().map()).as("headers to %s", request.uri()).isEmpty();
    }

    @Test
    void aFileOfAPrivateRepositoryIsRefusedNamingWhy() throws Exception {
        http.answer(repository(true));
        var refused = failed(ON_PAGE);
        assertThat(refused.kind()).isEqualTo(FailureKind.REFUSED);
        assertThat(refused).hasMessageContaining("private repository");
        assertThat(http.requests()).as("the repository is read, nothing else").hasSize(1);
    }

    // Prevents a redirect from leading the client, and with it the caller's file, elsewhere.
    @ParameterizedTest
    @ValueSource(
            strings = {
                "http://objects.githubusercontent.com/x",
                "https://objects.githubusercontent.com.example.org/x",
                "https://user@objects.githubusercontent.com/x",
                "https://objects.githubusercontent.com:444/x",
                "https://objects.githubusercontent.com/x#y",
                "/login"
            })
    void aRedirectToAnywhereElseIsRefused(String location) throws Exception {
        http.answer(repository(false)).answer(302, Map.of("Location", List.of(location)), "");
        assertThat(failed(ON_PAGE).kind()).isEqualTo(FailureKind.REFUSED);
        assertThat(http.requests()).hasSize(2);
    }

    @Test
    void aSecondRedirectOrAPageInsteadOfOneIsRefused() throws Exception {
        String store = "https://objects.githubusercontent.com/x?sig=" + JWT;
        http.answer(repository(false))
                .answer(302, Map.of("Location", List.of(store)), "")
                .answer(302, Map.of("Location", List.of(store)), "")
                .answer(repository(false))
                .answer(200, Map.of(), "<html>".repeat(20_000))
                .answer(html(shown("img", SIGNED + "?jwt=" + JWT)))
                .answer(302, Map.of("Location", List.of(SIGNED)), "");
        for (URI link : List.of(ON_PAGE, ON_PAGE, ASSET))
            assertThat(failed(link).kind()).isEqualTo(FailureKind.REFUSED);
        assertThat(into.size()).isZero();
    }

    // Prevents a stranger's text from choosing what is fetched: only what GitHub itself shows of
    // this very attachment counts.
    @Test
    void onlyThePictureOrPlayerOfThisAttachmentIsFetched() {
        String other = SIGNED.replace(UUID, "11111111-0000-4000-8000-000000000001");
        for (String text :
                List.of(
                        "",
                        "<a href=\"" + SIGNED + "?jwt=x\" rel=\"nofollow\">look</a>",
                        "<a href=\"" + ASSET + "\">m.mp4</a>",
                        shown("img", other),
                        shown("img", SIGNED.replace("https:", "http:")),
                        shown("img", SIGNED.replace(".com/", ".com.example.org/")),
                        shown("img", SIGNED.replace("//", "//u@")),
                        shown("img", SIGNED + "#x"),
                        shown("img", "https://example.org/?x=" + SIGNED),
                        "<img alt=\" src=&quot;" + SIGNED + "&quot;\" src=\"" + other + "\">")) {
            http.answer(html(text));
            assertThat(failed(ASSET).kind())
                    .as("the failure for %s", text)
                    .isEqualTo(FailureKind.ATTACHMENT_NOT_SHOWN);
        }
        assertThat(http.requests()).as("each read of the issue alone").hasSize(10);
    }

    @Test
    void aVideosPlayerIsFoundAndItsAddressUnescaped() {
        http.answer(html(shown("video", SIGNED + "?jwt=a&amp;b=c")))
                .answer(new Answer(200, Map.of("Content-Type", List.of("Video/MP4; x=y")), FILE));
        assertThat(client.downloadAttachment(TOKEN, "o", "r", 5, ASSET, into).contentType())
                .isEqualTo("video/mp4");
        assertThat(http.requests().get(1).uri().getRawQuery()).isEqualTo("jwt=a&b=c");
    }

    // Prevents an address that opens a private file from standing in a log.
    @Test
    void noFailureAndNoListenerIsToldTheSignedAddressOrTheToken() {
        http.answer(html(shown("img", SIGNED + "?jwt=" + JWT)))
                .answer(404, Map.of(), JWT)
                .answer(html(shown("img", SIGNED + "?jwt=" + JWT)))
                .answer(0, Map.of(), "")
                .answer(repository(false))
                .answer(
                        302,
                        Map.of(
                                "Location",
                                List.of("https://objects.githubusercontent.com/x?sig=" + JWT)),
                        "")
                .answer(403, Map.of(), JWT);

        GitHubException gone = failed(ASSET);
        GitHubException lost = failed(ASSET);
        GitHubException refused = failed(ON_PAGE);

        assertThat(gone.kind()).isEqualTo(FailureKind.NOT_FOUND);
        assertThat(gone).hasMessage("GitHub's file store refused the attachment: HTTP 404");
        assertThat(lost.kind()).isEqualTo(FailureKind.UNAVAILABLE);
        for (GitHubException failure : List.of(gone, lost, refused)) {
            var trace = new java.io.StringWriter();
            failure.printStackTrace(new java.io.PrintWriter(trace, true));
            assertThat(trace.toString())
                    .as("the failure with every cause")
                    .doesNotContain(JWT, TOKEN, UUID);
        }
        assertThat(told)
                .extracting(Exchange::path)
                .containsExactly(
                        "/repos/o/r/issues/5",
                        "/{attachment}",
                        "/repos/o/r/issues/5",
                        "/repos/o/r",
                        "/user-attachments/files/1/test.zip",
                        "/{attachment}");
        assertThat(into.size()).as("nothing of an error answer is written").isZero();
    }

    // Prevents a download from failing on a short failure of the issue's read before it.
    @Test
    void theIssueOfADownloadIsReadAgain() throws Exception {
        http.answer(503, Map.of(), "")
                .answer(html(shown("img", SIGNED)))
                .answer(new Answer(200, Map.of("Content-Type", List.of("image/png")), FILE));
        client.withRetry(new Retry(2, Duration.ZERO, Duration.ZERO))
                .downloadAttachment(TOKEN, "o", "r", 5, ASSET, into);
        assertThat(http.requests()).as("the issue twice, the file once").hasSize(3);
        assertThat(into.toByteArray()).as("the file").isEqualTo(FILE);
    }

    @Test
    void anIssueThatIsMissingIsNotTheAttachmentThatIs() {
        http.answer(404, Map.of(), "{\"message\":\"Not Found\"}");
        assertThat(failed(ASSET)).hasMessage("GitHub request failed: HTTP 404 (Not Found)");
    }

    @Test
    void theCallersOwnFailureStopsTheDownloadAndComesBack() {
        var own = new IOException("over the limit");
        var writes = new ArrayList<Integer>();
        OutputStream limited =
                new OutputStream() {
                    @Override
                    public void write(int b) throws IOException {
                        throw own;
                    }

                    @Override
                    public void write(byte[] piece, int offset, int length) throws IOException {
                        writes.add(length);
                        throw own;
                    }
                };
        http.answer(html(shown("img", SIGNED)))
                .answer(new Answer(200, Map.of(), new byte[200_000]));

        assertThat(
                        catchThrowable(
                                () ->
                                        client.downloadAttachment(
                                                TOKEN, "o", "r", 5, ASSET, limited)))
                .isInstanceOf(UncheckedIOException.class)
                .hasCause(own);
        assertThat(writes).as("it stops at the first").hasSize(1);
    }

    // Prevents a late write into a stream its owner has closed or uses for something else.
    @Test
    void nothingIsWrittenOnceTheCallIsOver() {
        var readers = new ArrayList<HttpResponse.BodySubscriber<?>>();
        var lost =
                new ReplayHttpClient() {
                    @Override
                    public <T> HttpResponse<T> send(
                            HttpRequest request, HttpResponse.BodyHandler<T> handler)
                            throws IOException {
                        if (request.uri().getHost().equals("api.github.com"))
                            return super.send(request, handler);
                        var reader = handler.apply(new Found());
                        readers.add(reader);
                        reader.onSubscribe(new Unheard());
                        reader.onNext(List.of(ByteBuffer.wrap(FILE)));
                        throw new IOException("lost");
                    }
                };
        lost.answer(html(shown("img", SIGNED)));
        var over =
                new GitHubClient(
                                URI.create("https://api.github.com/"),
                                new Http(lost, HttpObserver.NONE),
                                Strictness.STRICT)
                        .withRetry(Retry.NONE);

        var failure =
                catchThrowableOfType(
                        GitHubException.class,
                        () -> over.downloadAttachment(TOKEN, "o", "r", 5, ASSET, into));
        readers.getFirst().onNext(List.of(ByteBuffer.wrap(FILE)));

        assertThat(failure.kind()).isEqualTo(FailureKind.UNAVAILABLE);
        assertThat(into.toByteArray()).as("what came before the end alone").isEqualTo(FILE);
    }

    // Prevents a second try from sending an empty file, and a late read of a stream its owner has
    // closed or uses for something else.
    @Test
    void anUploadedStreamIsReadOnceAndNeitherClosedNorReadAfterTheCall() {
        var closed = new ArrayList<String>();
        var file =
                new ByteArrayInputStream(new byte[20]) {
                    @Override
                    public void close() {
                        closed.add("closed");
                    }
                };
        var early =
                new ReplayHttpClient() {
                    @Override
                    public <T> HttpResponse<T> send(
                            HttpRequest request, HttpResponse.BodyHandler<T> handler)
                            throws IOException {
                        HttpResponse<T> answer = super.send(request, handler);
                        assertThat(catchThrowable(() -> super.send(request, handler)))
                                .as("a second try")
                                .isInstanceOf(IOException.class);
                        return answer;
                    }
                };
        String answer = "{\"url\":\"" + ASSET + "\"}";
        early.answer(201, Map.of(), answer).answer(201, Map.of(), answer);
        var github =
                new GitHubClient(
                                URI.create("https://api.github.com/"),
                                new Http(early, HttpObserver.NONE),
                                Strictness.STRICT)
                        .withRetry(Retry.NONE);

        github.uploadAttachment(TOKEN, 7, "a.png", AttachmentType.PNG, file, 20);

        assertThat(closed).as("the stream is the caller's").isEmpty();
        var owned = new OwnedStream(new ByteArrayInputStream(FILE));
        owned.end();
        assertThat(catchThrowable(owned::read)).isInstanceOf(IOException.class);
        assertThat(catchThrowable(owned::readAllBytes)).isInstanceOf(IOException.class);
        assertThat(owned.broken()).as("a refused read is not the caller's failure").isNull();
    }

    @Test
    void anIssueThatCannotBeReadIsMalformed() {
        http.answer(200, Map.of(), "<html>");
        GitHubException unread = failed(ASSET);
        assertThat(unread.kind()).isEqualTo(FailureKind.MALFORMED);
        assertThat(unread.delivery()).isEqualTo(Delivery.ANSWERED);
    }

    private static final class Found implements HttpResponse.ResponseInfo {
        @Override
        public int statusCode() {
            return 200;
        }

        @Override
        public HttpHeaders headers() {
            return HttpHeaders.of(Map.of(), (name, value) -> true);
        }

        @Override
        public HttpClient.Version version() {
            return HttpClient.Version.HTTP_2;
        }
    }

    private static final class Unheard implements Flow.Subscription {
        @Override
        public void request(long items) {}

        @Override
        public void cancel() {}
    }

    @Test
    void anAddressThatIsNoAttachmentSendsNothing() {
        for (String link :
                List.of(
                        ASSET + "?x=y",
                        ASSET + "#x",
                        ASSET + "/x",
                        ASSET.toString().toUpperCase(java.util.Locale.ROOT),
                        ASSET.toString().replace("https", "http"),
                        ASSET.toString().replace("github.com", "github.com:443"),
                        ASSET.toString().replace("github.com", "u@github.com"),
                        ASSET.toString().replace("github.com", "github.com.example.org"),
                        ON_PAGE + "/x",
                        "https://github.com/user-attachments/files/x/a.zip",
                        "https://github.com/user-attachments/files/1/..",
                        "https://github.com/user-attachments/files/1/%2E%2E",
                        "https://github.com/user-attachments/files/1/a%2Fb",
                        "https://github.com/user-attachments/files/1/a%0Ab")) {
            assertThat(AttachmentLink.of(URI.create(link))).as(link).isEmpty();
            assertNotSent(
                    () -> client.downloadAttachment(TOKEN, "o", "r", 1, URI.create(link), into));
        }
    }

    @Test
    void aLinkTellsItsFormAndName() {
        var asset = AttachmentLink.of(ASSET).orElseThrow();
        assertThat(asset.onPage()).isFalse();
        assertThat(asset.name()).isEmpty();
        var file =
                AttachmentLink.of(
                                URI.create(
                                        "https://github.com/user-attachments/files/12/a%20b.pdf"))
                        .orElseThrow();
        assertThat(file.onPage()).isTrue();
        assertThat(file.name()).contains("a b.pdf");
        assertThat(AttachmentLink.BEGINNINGS)
                .allMatch(start -> (ASSET + " " + ON_PAGE).contains(start))
                .hasSize(2);
    }

    @Test
    void aTypeIsKnownByItsMediaTypeAndItsEndings() {
        for (AttachmentType type : AttachmentType.values()) {
            assertThat(AttachmentType.of(type.contentType())).contains(type);
            for (String ending : type.endings()) {
                assertThat(type.fits("a.b." + ending)).as(ending).isTrue();
                assertThat(type.fits("A." + ending.toUpperCase(java.util.Locale.ROOT))).isTrue();
                assertThat(type.fits("a." + ending + ".zip")).isFalse();
            }
        }
        assertThat(AttachmentType.JPEG.endings()).containsExactly("jpg", "jpeg");
        assertThat(AttachmentType.of("application/zip")).isEmpty();
    }

    private Attachment upload(String name, AttachmentType type, byte[] file) {
        return client.uploadAttachment(
                TOKEN, 7, name, type, new ByteArrayInputStream(file), file.length);
    }

    private GitHubException failed(URI link) {
        return catchThrowableOfType(
                GitHubException.class,
                () -> client.downloadAttachment(TOKEN, "o", "r", 5, link, into));
    }

    private GitHubException assertNotSent(
            org.assertj.core.api.ThrowableAssert.ThrowingCallable call) {
        var refused = catchThrowableOfType(GitHubException.class, call);
        assertThat(refused.kind()).isEqualTo(FailureKind.REFUSED);
        assertThat(refused.delivery()).isEqualTo(Delivery.NOT_SENT);
        assertThat(http.requests()).as("nothing is sent").isEmpty();
        return refused;
    }

    private static String shown(String element, String source) {
        return "<p dir=\"auto\"><"
                + element
                + " data-canonical-src=\"https://example.org/\" src=\""
                + source
                + "\" controls=\"controls\" alt=\"a &gt; b\"></p>";
    }

    /** The recorded issue, showing that text. */
    private static Answer html(String text) {
        return changed("downloadAttachment", "body_html", JSON.valueToTree(text));
    }

    /** The recorded repository, private or not. */
    private static Answer repository(boolean isPrivate) {
        return changed("repository", "private", JSON.valueToTree(isPrivate));
    }

    private static Answer changed(
            String recording, String member, com.fasterxml.jackson.databind.JsonNode value) {
        try {
            Answer recorded = ReplayHttpClient.recorded(recording).getFirst();
            var body =
                    (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(recorded.body());
            body.set(member, value);
            return new Answer(recorded.status(), recorded.headers(), body.toString());
        } catch (IOException unreadable) {
            throw new UncheckedIOException(unreadable);
        }
    }
}
