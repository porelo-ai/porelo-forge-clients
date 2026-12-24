package org.fuin.porelo.forge.github;

import java.net.URI;

/**
 * A file uploaded to GitHub, which belongs to no issue until a text links it.
 *
 * @param url the address to write into a text
 * @param markdown the link as Markdown, in the form GitHub shows as a picture or a player. Only
 *     where GitHub shows one can the file be downloaded from a private repository, so the link of a
 *     video has to be a paragraph of its own; that of an image may stand anywhere.
 */
public record Attachment(URI url, String markdown) {
    /** What Markdown or GitHub gives a meaning inside a link's text. */
    private static final String MARKED = "\\`*_[]()<>&~$!#@:|{}^";

    static Attachment of(URI url, String name, AttachmentType type) {
        StringBuilder text = new StringBuilder();
        name.codePoints()
                .forEach(
                        c -> {
                            if (MARKED.indexOf(c) >= 0) text.append('\\');
                            text.appendCodePoint(c);
                        });
        String image = type == AttachmentType.MP4 ? "" : "!";
        return new Attachment(url, image + "[" + text + "](" + url + ")");
    }
}
