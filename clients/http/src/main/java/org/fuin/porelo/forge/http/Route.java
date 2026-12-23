package org.fuin.porelo.forge.http;

import java.util.Arrays;
import java.util.Objects;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * What a request asks for, without anything of the one request: safe to write down, since it holds
 * no argument, query or host.
 *
 * @param target the kind of service asked, such as {@code github}
 * @param method the request's method, such as {@code GET}
 * @param template the path with its parameters named, such as {@code /repos/{owner}/{repo}}
 */
public record Route(String target, String method, String template) {
    private static final Pattern PARAMETER = Pattern.compile("\\{[^{}/]+}");
    private static final Pattern METHOD = Pattern.compile("[A-Za-z]+");
    private static final Pattern BAD_ESCAPE = Pattern.compile("%(?![0-9A-Fa-f]{2})");

    /** Requires a target, a method and a template that is a path without a query. */
    public Route {
        Objects.requireNonNull(target, "target");
        if (target.isBlank()) throw new IllegalArgumentException("A route needs a target");
        if (!METHOD.matcher(method).matches()) {
            throw new IllegalArgumentException("A route needs a method");
        }
        String fixed = PARAMETER.matcher(template).replaceAll("");
        if (!template.startsWith("/")
                || fixed.chars().anyMatch(c -> c <= ' ' || "?#{}".indexOf(c) >= 0)) {
            throw new IllegalArgumentException(
                    "A route's template is a path with named parameters and no query");
        }
    }

    /**
     * Returns the template with its parameters replaced, in their order, by arguments the caller
     * has already encoded; they are put in as they are, so a slash in one stays a slash and an
     * encoded one is no separator. The path starts with the template's slash: a caller whose base
     * has a path of its own resolves it without that slash.
     *
     * @throws IllegalArgumentException if the count differs, or an argument has a blank part or a
     *     dot segment, encoded or not, a raw {@code ?}, {@code #}, space or control character, or a
     *     {@code %} without its two digits; the message never holds the argument
     */
    public String path(String... encoded) {
        Matcher parameters = PARAMETER.matcher(template);
        StringBuilder path = new StringBuilder();
        int used = 0;
        while (parameters.find()) {
            if (used == encoded.length) throw wrongCount();
            parameters.appendReplacement(
                    path, Matcher.quoteReplacement(requireEncoded(encoded[used++])));
        }
        if (used != encoded.length) throw wrongCount();
        return parameters.appendTail(path).toString();
    }

    private IllegalArgumentException wrongCount() {
        return new IllegalArgumentException("Wrong number of arguments for " + template);
    }

    private String requireEncoded(String argument) {
        boolean segments =
                Arrays.stream(argument.split("/", -1))
                        .map(part -> part.replaceAll("(?i)%2e", "."))
                        .noneMatch(part -> part.isBlank() || part.equals(".") || part.equals(".."));
        if (!segments
                || argument.chars().anyMatch(c -> c <= ' ' || c == 127 || c == '?' || c == '#')
                || BAD_ESCAPE.matcher(argument).find()) {
            throw new IllegalArgumentException(
                    "An argument of " + template + " is blank, a dot segment or not encoded");
        }
        return argument;
    }
}
