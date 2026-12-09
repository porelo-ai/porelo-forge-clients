package org.fuin.porelo.forge.github.fake;

import java.util.ArrayList;
import java.util.List;

/** The routes that change the board: GraphQL mutations and REST writes. */
final class WriteRoutes {
    private WriteRoutes() {}

    static List<Route> all() {
        List<Route> all = new ArrayList<>();
        all.add(new WriteGraphQl());
        all.addAll(WriteRest.all());
        return List.copyOf(all);
    }
}
