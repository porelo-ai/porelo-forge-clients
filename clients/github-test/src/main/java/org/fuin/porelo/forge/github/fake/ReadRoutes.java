package org.fuin.porelo.forge.github.fake;

import java.util.ArrayList;
import java.util.List;

/** The routes that read the board: GraphQL queries and REST reads, conditional ones included. */
final class ReadRoutes {
    private ReadRoutes() {}

    /** Fresh routes for one fake, whose GraphQL points spent count from its start. */
    static List<Route> all() {
        List<Route> all = new ArrayList<>(new GraphQlReads().routes());
        all.addAll(RestReads.routes());
        return List.copyOf(all);
    }
}
