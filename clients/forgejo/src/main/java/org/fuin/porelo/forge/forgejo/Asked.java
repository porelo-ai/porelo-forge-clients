package org.fuin.porelo.forge.forgejo;

import org.fuin.porelo.forge.http.Route;
import org.jspecify.annotations.Nullable;

/**
 * One request's route and address: the route is what an observer is told, the path is for Forgejo
 * alone.
 *
 * @param route what is asked, without its arguments
 * @param path the encoded path below the API's base, without a leading slash, with its query
 * @param repository the repository as {@code owner/repo}, as the caller named it, or null when the
 *     route names none
 */
record Asked(Route route, String path, @Nullable String repository) {
    /** Adds the query, already encoded and without its question mark. */
    Asked query(String encoded) {
        return new Asked(route, path + "?" + encoded, repository);
    }
}
