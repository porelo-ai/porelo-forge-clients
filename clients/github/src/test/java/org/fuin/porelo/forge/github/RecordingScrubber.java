package org.fuin.porelo.forge.github;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import org.fuin.porelo.forge.github.replay.ReplayHttpClient;

/** Scrubs only in memory; no raw live payload reaches a file. */
final class RecordingScrubber {
    static final String TEST_SECRET = "public-fixture-key";
    private static final Set<String> CREDENTIAL_KEYS =
            Set.of(
                    "token",
                    "sha1",
                    "access_token",
                    "temp_clone_token",
                    "password",
                    "secret",
                    "authorization",
                    "authorization_header",
                    "registration_token");
    // A URI template such as {/other_user} ends the address and stays in the text unchanged.
    private static final Pattern URL =
            Pattern.compile(
                    "(https?)://([^/?#\\s\"'<>\\\\{]*)([^?#\\s\"'<>\\\\{]*)"
                            + "(?:\\?([^#\\s\"'<>\\\\{]*))?(?:#[^\\s\"'<>\\\\{]*)?",
                    Pattern.CASE_INSENSITIVE);
    private static final String API_HOST = "api.github.com";

    /** GitHub's own hosts of attachments: they name nobody, and the client takes no other. */
    private static final Set<String> ATTACHMENT_HOSTS =
            Set.of(
                    "github.com",
                    "uploads.github.com",
                    "private-user-images.githubusercontent.com",
                    "objects.githubusercontent.com");

    private static final Set<String> GIT_IDENTITIES = Set.of("author", "committer", "tagger");
    private static final String GITHUB_COMMITTER = "noreply@github.com";
    private static final Set<String> COMMIT_ACCOUNTS = Set.of("author", "committer");

    // GitHub's own accounts, which may appear anywhere and name no person: its project automation
    // makes the item of an issue that becomes a sub-issue of one on the board.
    private static final Set<String> GITHUB_ACCOUNTS = Set.of("github-project-automation[bot]");
    // Without a space, so a name replaced inside an address keeps it one address.
    private static final String GIT_NAME = "Fixture-User";
    // A signed commit's raw text names its author as git does, so neither it nor the signature
    // over it is kept.
    private static final Set<String> SIGNED = Set.of("payload", "signature");
    // What an account's profile says of the person behind it.
    private static final Set<String> PROFILE =
            Set.of("location", "bio", "company", "blog", "twitter_username", "email", "hireable");
    private final ObjectMapper json =
            new ObjectMapper()
                    .enable(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .FAIL_ON_TRAILING_TOKENS);
    private final List<String> secrets;
    // The accounts the recording was told about, which may appear anywhere.
    private final Set<String> told;
    // The accounts the recording was told about, then the commit accounts it learns.
    private final java.util.Map<String, String> identities;
    private int commitAccounts;
    private boolean attachments;
    private final List<String> gitNames = new java.util.ArrayList<>();
    private final java.util.Map<String, String> hosts = new java.util.HashMap<>();
    // A real account's or App's id, node id, slug and name, and the fixture text that replaces it.
    private final java.util.Map<String, String> aliases = new java.util.HashMap<>();
    private final java.util.Map<String, Integer> fixtureNumbers = new java.util.HashMap<>();

    RecordingScrubber(List<String> secrets, java.util.Map<String, String> identities) {
        this.told = Set.copyOf(identities.keySet());
        this.identities = new java.util.HashMap<>(identities);
        if (secrets.stream().anyMatch(String::isBlank)) {
            throw new IllegalArgumentException("Cannot scrub an empty credential");
        }
        this.secrets =
                secrets.stream()
                        .sorted(java.util.Comparator.comparingInt(String::length).reversed())
                        .toList();
    }

    /** Keeps the names of the hosts attachments lie on, for a recording of attachments. */
    RecordingScrubber keepingAttachmentHosts() {
        attachments = true;
        return this;
    }

    JsonNode scrub(JsonNode input) {
        return scrubAll(List.of(input)).getFirst();
    }

    /** Learns the identities of every input before scrubbing any, so all lose all of them. */
    List<JsonNode> scrubAll(List<JsonNode> inputs) {
        inputs.forEach(input -> collect(input, "", false));
        // Only once every account is known: a name that is also a login keeps its fixture name.
        for (String name : gitNames)
            if (!identities.containsKey(name)) aliasText(TextNode.valueOf(name), GIT_NAME);
        return inputs.stream().map(input -> scrub(input, "")).toList();
    }

    /** Learns every account's and App's identity first, so text before it is scrubbed too. */
    private void collect(JsonNode input, String parentKey, boolean inCommit) {
        if (input.isObject()) {
            if (input.path("login").isTextual()) {
                String login = input.path("login").asText();
                // A commit may be written or committed by any account, GitHub's own among them;
                // anywhere else only an account the recording was told about may appear.
                // GitHub's own account keeps its name; its ids are aliased as any account's.
                if (GITHUB_ACCOUNTS.contains(login)) identities.putIfAbsent(login, login);
                else if (!told.contains(login)) {
                    if (!inCommit || !COMMIT_ACCOUNTS.contains(parentKey))
                        throw new IllegalStateException(
                                "A recording names an account it was not told about, under "
                                        + parentKey);
                    identities.computeIfAbsent(
                            login, key -> "fixture-committer-" + ++commitAccounts);
                }
                String fixture = identities.get(login);
                alias(input, fixture, "FIXTURE_NODE_");
            }
            // A git identity's name and address may recur in text, such as a sign-off line;
            // GitHub's own committer is no person, and its name is in much other text.
            if (GIT_IDENTITIES.contains(parentKey)
                    && !input.has("login")
                    && !input.path("email").asText().equals(GITHUB_COMMITTER)) {
                if (input.path("name").isTextual()) gitNames.add(input.path("name").asText());
                aliasText(input.path("email"), "fixture@example.org");
            }
            if (isApp(input)) {
                alias(input, "fixture-app", "FIXTURE_APP_NODE_");
                aliasText(input.path("slug"), "fixture-app");
                aliasText(input.path("client_id"), "fixture-client");
                // Without a space, so a name replaced inside an address keeps it one address.
                aliasText(input.path("name"), "fixture-app");
            }
            // A REST commit names its sha and its git commit beside the accounts linked to it.
            boolean commit = input.has("sha") && input.path("commit").isObject();
            input.properties().forEach(field -> collect(field.getValue(), field.getKey(), commit));
        } else if (input.isArray()) {
            input.forEach(value -> collect(value, parentKey, false));
        } else if (input.isTextual()) {
            String value = input.textValue().stripLeading();
            if (value.startsWith("{") || value.startsWith("[")) {
                try {
                    collect(json.readTree(input.textValue()), "", false);
                } catch (java.io.IOException ex) {
                    // Plain log output may start with JSON punctuation.
                }
            }
        }
    }

    private static boolean isApp(JsonNode input) {
        return input.path("slug").isTextual() && input.has("client_id");
    }

    private int fixtureNumber(String fixture) {
        return fixtureNumbers.computeIfAbsent(fixture, key -> fixtureNumbers.size() + 1);
    }

    private void alias(JsonNode input, String fixture, String nodePrefix) {
        int number = fixtureNumber(fixture);
        // REST names an account by its number and node_id; GraphQL by databaseId and id.
        for (String key : List.of("id", "databaseId"))
            if (input.path(key).isIntegralNumber())
                aliases.put(input.path(key).asText(), String.valueOf(number));
        aliasText(input.path("node_id"), nodePrefix + number);
        aliasText(input.path("id"), nodePrefix + number);
    }

    private void aliasText(JsonNode value, String fixture) {
        // An App's name is often its slug; the slug's alias, set first, keeps URLs valid.
        if (value.isTextual() && !value.asText().isBlank())
            aliases.putIfAbsent(value.asText(), fixture);
    }

    private JsonNode scrub(JsonNode input, String parentKey) {
        if (input.isObject()) {
            boolean gitIdentity = GIT_IDENTITIES.contains(parentKey) && !input.has("login");
            boolean account = input.path("login").isTextual();
            boolean app = isApp(input);
            boolean verification = parentKey.equals("verification");
            ObjectNode result = json.createObjectNode();
            input.properties()
                    .forEach(
                            field -> {
                                if (verification
                                        && SIGNED.contains(field.getKey())
                                        && !field.getValue().isNull()) {
                                    result.putNull(field.getKey());
                                } else if (field.getKey().equals(ReplayHttpClient.BODY_BASE64)) {
                                    // No text, so nothing in it is an address or a name.
                                    result.set(field.getKey(), field.getValue());
                                } else if (CREDENTIAL_KEYS.contains(
                                        field.getKey().toLowerCase(Locale.ROOT))) {
                                    result.put(
                                            field.getKey(),
                                            field.getKey().equalsIgnoreCase("secret")
                                                    ? TEST_SECRET
                                                    : "[redacted]");
                                } else if (field.getKey().equals("login")
                                        && field.getValue().isTextual()) {
                                    result.put(
                                            field.getKey(),
                                            identities.get(field.getValue().asText()));
                                } else if ((account || app)
                                        && (field.getKey().equals("id")
                                                || field.getKey().equals("databaseId"))
                                        && field.getValue().isIntegralNumber()) {
                                    result.put(
                                            field.getKey(),
                                            Long.parseLong(aliases.get(field.getValue().asText())));
                                } else if (account
                                        && PROFILE.contains(field.getKey())
                                        && !field.getValue().isNull()) {
                                    result.putNull(field.getKey());
                                } else if (field.getKey().equals("name")
                                        && (input.has("login") || gitIdentity)) {
                                    result.put(field.getKey(), "Fixture User");
                                } else if (field.getKey().equals("email") && gitIdentity) {
                                    result.put(field.getKey(), "fixture@example.org");
                                } else {
                                    result.set(
                                            scrubText(field.getKey()),
                                            scrub(field.getValue(), field.getKey()));
                                }
                            });
            return result;
        }
        if (input.isArray()) {
            var result = json.createArrayNode();
            input.forEach(value -> result.add(scrub(value, parentKey)));
            return result;
        }
        if (input.isTextual()) {
            String value = input.textValue();
            // Bodies and Actions event payloads embed JSON as text; scrub their keys too.
            if (value.stripLeading().startsWith("{") || value.stripLeading().startsWith("[")) {
                try {
                    return TextNode.valueOf(json.writeValueAsString(scrub(json.readTree(value))));
                } catch (java.io.IOException ex) {
                    // Plain log output may start with JSON punctuation.
                }
            }
            // A redirect may be relative, which the URL pattern does not see; its query may be
            // signed.
            if (parentKey.equals("location")) value = value.replaceFirst("[?#].*", "");
            return TextNode.valueOf(scrubText(value));
        }
        return input.deepCopy();
    }

    /**
     * The API host becomes {@code example.org}; every other host gets a host of its own below it,
     * the same one throughout a run, so a redirect that left the origin still leaves it on replay.
     */
    private String fictionalHost(String authority) {
        java.net.URI address;
        try {
            address = java.net.URI.create("https://" + authority);
        } catch (IllegalArgumentException ex) {
            throw new IllegalStateException("A recording host could not be scrubbed");
        }
        String host = address.getHost();
        if (host == null) throw new IllegalStateException("A recording host could not be scrubbed");
        host = host.toLowerCase(Locale.ROOT);
        String port = address.getPort() < 0 ? "" : ":" + address.getPort();
        if (host.equals(API_HOST)) {
            return "example.org" + port;
        }
        if (attachments && ATTACHMENT_HOSTS.contains(host)) return host + port;
        String fictional = hosts.get(host);
        if (fictional == null) {
            fictional = "host-" + (hosts.size() + 1) + ".example.org";
            hosts.put(host, fictional);
        }
        return fictional + port;
    }

    private static String cursor(@org.jspecify.annotations.Nullable String query) {
        if (query == null) return "";
        for (String parameter : query.split("&"))
            if (parameter.matches("(?:after|before)=[A-Za-z0-9%_=+/-]+")) return "?" + parameter;
        return "";
    }

    private String scrubText(String input) {
        String value = input;
        for (String secret : secrets) {
            value = value.replace(secret, "[redacted]");
        }
        for (var alias :
                aliases.entrySet().stream()
                        .sorted(
                                java.util.Comparator.comparingInt(
                                                (java.util.Map.Entry<String, String> entry) ->
                                                        entry.getKey().length())
                                        .reversed())
                        .toList()) {
            // A number counts only between non-alphanumerics, never inside a hash. After a dash
            // or an underscore it is still replaced: a leaked identity weighs more than a broken
            // sample.
            String edge = alias.getKey().matches("[0-9]+") ? "A-Za-z0-9" : "A-Za-z0-9_-";
            value =
                    value.replaceAll(
                            "(?<!["
                                    + edge
                                    + "])"
                                    + Pattern.quote(alias.getKey())
                                    + "(?!["
                                    + edge
                                    + "])",
                            java.util.regex.Matcher.quoteReplacement(alias.getValue()));
        }
        for (var identity :
                identities.entrySet().stream()
                        .sorted(
                                java.util.Comparator.comparingInt(
                                                (java.util.Map.Entry<String, String> entry) ->
                                                        entry.getKey().length())
                                        .reversed())
                        .toList()) {
            value =
                    value.replaceAll(
                            "(?<![A-Za-z0-9_-])"
                                    + Pattern.quote(identity.getKey())
                                    + "(?![A-Za-z0-9_-])",
                            java.util.regex.Matcher.quoteReplacement(identity.getValue()));
        }
        var matcher = URL.matcher(value);
        StringBuilder result = new StringBuilder();
        while (matcher.find()) {
            // The query and fragment are dropped, but for a page's cursor: redirect query
            // credentials must never enter the recording, and a cursor is none.
            String replacement =
                    matcher.group(1)
                            + "://"
                            + fictionalHost(matcher.group(2))
                            + matcher.group(3)
                            + cursor(matcher.group(4));
            matcher.appendReplacement(
                    result, java.util.regex.Matcher.quoteReplacement(replacement));
        }
        matcher.appendTail(result);
        return result.toString()
                .replaceAll(
                        "(?:gh[pousr]_[A-Za-z0-9_]+|github_pat_[A-Za-z0-9_]+|"
                                + "eyJ[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+)",
                        "[redacted]")
                .replaceAll("[A-Za-z0-9_.+-]+@[A-Za-z0-9.-]+", "fixture@example.org")
                .replaceAll(
                        "(?<![A-Za-z0-9])(?:[0-9]{1,3}\\.){3}[0-9]{1,3}(?::[0-9]+)?", "example.org")
                .replace("host.containers.internal", "example.org");
    }
}
