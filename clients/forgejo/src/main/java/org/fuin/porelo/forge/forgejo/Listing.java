package org.fuin.porelo.forge.forgejo;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiFunction;

/**
 * A list read page by page up to a most the caller names, saying whether it was read whole: an
 * entry left unread may be the one that matters.
 *
 * @param items the entries read, at most the most asked
 * @param whole whether no entry was left unread
 */
public record Listing<T>(List<T> items, boolean whole) {
    /**
     * The most entries one page asks for: Forgejo's default maximum, so no page is cut short at the
     * forge's own limit.
     */
    public static final int PAGE = 50;

    /** Keeps the entries from changing. */
    public Listing {
        items = List.copyOf(items);
    }

    /**
     * Reads pages, given a page's number from 1 and its size, until the list ends or the most is
     * read.
     */
    public static <T> Listing<T> read(int most, BiFunction<Integer, Integer, Page<T>> pages) {
        if (most < 1) {
            throw new IllegalArgumentException("The most must be at least 1");
        }
        int size = Math.min(PAGE, most);
        List<T> items = new ArrayList<>();
        for (int page = 1; ; page++) {
            Page<T> read = pages.apply(page, size);
            items.addAll(read.items());
            if (items.size() > most) {
                return new Listing<>(items.subList(0, most), false);
            }
            if (!read.more()) {
                return new Listing<>(items, true);
            }
            if (read.items().isEmpty()) {
                // A page that brings nothing yet says more follows would be asked for forever.
                return new Listing<>(items, false);
            }
            if (items.size() == most) {
                return new Listing<>(items, false);
            }
        }
    }
}
