package org.fuin.porelo.forge.common;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.Comparator;
import java.util.Locale;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Cleans a text from outside so that it can stand in a message, a log line or on a screen. */
public final class ForgeWords {
    /** The most code points a cleaned text holds. */
    public static final int MOST_CODE_POINTS = 1000;

    private static final String HIDDEN = "***";
    private static final String USER_INFORMATION = "(?<=://)[^/?#\\s]*(?=@)";
    private static final Pattern ESCAPE = Pattern.compile("%[0-9A-F]{2}");
    private static final Pattern INVISIBLE = Pattern.compile("[\\p{Cc}\\p{Cf}\\p{Zl}\\p{Zp}]");

    private ForgeWords() {}

    /**
     * Returns the text without the values lent to the call, as they are or encoded for a URL, and
     * without a URL's user information; with a space for each control, format and line separator
     * character; and cut to {@link #MOST_CODE_POINTS}.
     *
     * @param lent every credential and signed address the call was given; an empty one is ignored
     */
    public static String clean(String text, Collection<String> lent) {
        String shown = INVISIBLE.matcher(hidden(text, lent)).replaceAll(" ");
        return shown.codePointCount(0, shown.length()) <= MOST_CODE_POINTS
                ? shown
                : shown.substring(0, shown.offsetByCodePoints(0, MOST_CODE_POINTS));
    }

    /** Hides the lent values and a URL's user information, and leaves the rest as it is. */
    static String hidden(String text, Collection<String> lent) {
        // In one pass, the longest first: a value never matches inside another's replacement.
        String values =
                lent.stream()
                        .flatMap(ForgeWords::written)
                        .filter(value -> !value.isEmpty())
                        .distinct()
                        .sorted(Comparator.comparingInt(String::length).reversed())
                        .map(value -> "|" + Pattern.quote(value))
                        .collect(Collectors.joining());
        return Pattern.compile(USER_INFORMATION + values).matcher(text).replaceAll(HIDDEN);
    }

    /** The value itself, and as a URL's query and its path write it, in either case. */
    private static Stream<String> written(String value) {
        String query = URLEncoder.encode(value, StandardCharsets.UTF_8);
        return Stream.of(value, query, query.replace("+", "%20"))
                .flatMap(form -> Stream.of(form, lowerEscapes(form)));
    }

    private static String lowerEscapes(String form) {
        return ESCAPE.matcher(form).replaceAll(escape -> escape.group().toLowerCase(Locale.ROOT));
    }
}
