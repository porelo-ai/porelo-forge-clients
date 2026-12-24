package org.fuin.porelo.forge.github;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.stream.Collectors;

/**
 * A type of file GitHub takes as an attachment from a token; it refuses every other, as measured.
 */
public enum AttachmentType {
    /** A PNG image. */
    PNG("image/png", "png"),
    /** A JPEG image. */
    JPEG("image/jpeg", "jpg", "jpeg"),
    /** A GIF image. */
    GIF("image/gif", "gif"),
    /** An SVG image. */
    SVG("image/svg+xml", "svg"),
    /** An MP4 video. */
    MP4("video/mp4", "mp4");

    private final String contentType;
    private final List<String> endings;

    AttachmentType(String contentType, String... endings) {
        this.contentType = contentType;
        this.endings = List.of(endings);
    }

    /** Returns the media type, such as {@code image/png}. */
    public String contentType() {
        return contentType;
    }

    /** Returns the endings a name of this type may have, in lower case and without their dot. */
    public List<String> endings() {
        return endings;
    }

    /** Returns whether a file's name ends as this type's do, in any case. */
    public boolean fits(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 && endings.contains(name.substring(dot + 1).toLowerCase(Locale.ROOT));
    }

    /** Returns the type of a media type, or nothing for one GitHub does not take. */
    public static Optional<AttachmentType> of(String contentType) {
        return Arrays.stream(values())
                .filter(type -> type.contentType.equalsIgnoreCase(contentType))
                .findFirst();
    }

    /** Names the types taken, for a refusal. */
    static String taken() {
        return Arrays.stream(values()).map(Enum::name).collect(Collectors.joining(", "));
    }
}
