package org.fuin.porelo.forge.http;

/**
 * Is told of every request. It may be called from several threads at once. What it throws changes
 * no request: it goes to the uncaught exception handler of the thread it was called on.
 */
@FunctionalInterface
public interface HttpObserver {
    /** Observes nothing: no request is counted, wrapped or given a header. */
    HttpObserver NONE = (route, host, port) -> Unobserved.INSTANCE;

    /**
     * Called on the caller's thread before a request is sent.
     *
     * @param route what is asked, without the request's arguments
     * @param host the host asked
     * @param port the port asked, or -1 when the caller names none
     * @return what is told of this one request
     */
    Observed begin(Route route, String host, int port);

    /**
     * Called on the thread that hands work to another one; gives the work back so that it runs with
     * the handing thread's current trace.
     */
    default Runnable carried(Runnable work) {
        return work;
    }
}
