package org.fuin.porelo.forge.forgejo;

/**
 * A job's log.
 *
 * @param text the whole log, or its last mebibyte when it was cut
 * @param cut whether the log was longer than what {@code text} holds
 */
public record JobLog(String text, boolean cut) {
    /**
     * Returns the log's last bytes in UTF-8, at most as many as asked, beginning at a whole
     * character; a log already that short is returned as it is.
     */
    public JobLog last(int bytes) {
        if (bytes < 0) {
            throw new IllegalArgumentException("The tail must not be negative");
        }
        byte[] all = text.getBytes(java.nio.charset.StandardCharsets.UTF_8);
        if (all.length <= bytes) {
            return this;
        }
        int from = all.length - bytes;
        while (from < all.length && (all[from] & 0xC0) == 0x80) {
            from++;
        }
        return new JobLog(
                new String(all, from, all.length - from, java.nio.charset.StandardCharsets.UTF_8),
                true);
    }
}
