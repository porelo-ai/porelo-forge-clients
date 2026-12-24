package org.fuin.porelo.forge.github;

import java.net.URI;
import java.util.List;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jspecify.annotations.Nullable;

/** The address of an attachment as a text on github.com holds it, in one of its two forms. */
public final class AttachmentLink {
    private static final String ASSETS = "https://github.com/user-attachments/assets/";
    private static final String FILES = "https://github.com/user-attachments/files/";

    /** How the address of every attachment on github.com begins. */
    public static final List<String> BEGINNINGS = List.of(ASSETS, FILES);

    private static final String UUID = "[0-9a-f]{8}-(?:[0-9a-f]{4}-){3}[0-9a-f]{12}";
    private static final Pattern ASSET = Pattern.compile(Pattern.quote(ASSETS) + "(" + UUID + ")");
    private static final Pattern FILE = Pattern.compile(Pattern.quote(FILES) + "[0-9]+/[^/?#]+");

    /**
     * An image or a video, and its attributes. GitHub shows an attachment as one of them; a link
     * alone may be a stranger's own, pointing anywhere.
     */
    private static final Pattern SHOWN =
            Pattern.compile("<(?:img|video)((?:\\s+[\\w:-]+(?:=\"[^\"]*\")?)*)\\s*/?>");

    private static final Pattern SOURCE = Pattern.compile("\\ssrc=\"([^\"]*)\"");

    private final URI address;
    private final @Nullable String uuid;
    private final @Nullable String name;

    private AttachmentLink(URI address, @Nullable String uuid, @Nullable String name) {
        this.address = address;
        this.uuid = uuid;
        this.name = name;
    }

    /** Returns the link of an address, or nothing when it is not exactly one of the two forms. */
    public static Optional<AttachmentLink> of(URI address) {
        Matcher asset = ASSET.matcher(address.toString());
        if (asset.matches()) {
            return Optional.of(new AttachmentLink(address, asset.group(1), null));
        }
        if (!FILE.matcher(address.toString()).matches()) return Optional.empty();
        String path = address.getPath();
        String name =
                path.substring(
                        path.indexOf('/', FILES.length() - "https://github.com".length()) + 1);
        // A name that is no single file's would mislead a caller who saves under it.
        boolean plain =
                !name.equals(".")
                        && !name.equals("..")
                        && name.chars()
                                .noneMatch(c -> c == '/' || c == '\\' || Character.isISOControl(c));
        return plain ? Optional.of(new AttachmentLink(address, null, name)) : Optional.empty();
    }

    /**
     * Returns whether the file was attached on GitHub's own page and is neither an image nor a
     * video. GitHub gives such a file to no token: it can be downloaded from a public repository
     * alone.
     */
    public boolean onPage() {
        return name != null;
    }

    /** Returns the file's name, which only the address of a file attached on the page holds. */
    public Optional<String> name() {
        return Optional.ofNullable(name);
    }

    URI address() {
        return address;
    }

    /**
     * Finds the signed address GitHub shows this attachment under in a text it rendered as HTML,
     * and nothing when it does not show it.
     */
    Optional<URI> signedIn(String html) {
        if (uuid == null) return Optional.empty();
        Matcher shown = SHOWN.matcher(html);
        while (shown.find()) {
            Matcher source = SOURCE.matcher(shown.group(1));
            if (!source.find()) continue;
            Optional<URI> address = signed(source.group(1).replace("&amp;", "&"));
            if (address.isPresent()) return address;
        }
        return Optional.empty();
    }

    private Optional<URI> signed(String source) {
        // Matched as text, so no other host, user, port or fragment fits.
        boolean fits =
                source.matches(
                        "https://private-user-images\\.githubusercontent\\.com/[0-9]+/[0-9]+-"
                                + uuid
                                + "\\.[A-Za-z0-9]+(?:\\?[^#\\s]*)?");
        try {
            return fits ? Optional.of(new URI(source)) : Optional.empty();
        } catch (java.net.URISyntaxException unreadable) {
            return Optional.empty();
        }
    }

    /** Returns nothing of a file's name or number, which are the caller's to tell. */
    @Override
    public String toString() {
        return onPage() ? "a file attached on the page" : "an uploaded attachment";
    }
}
