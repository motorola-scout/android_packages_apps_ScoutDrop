package local.scout.drop;

/** Orders the final transport dispatch against a cancellation without blocking the UI. */
final class SendGate {
    interface Operation { void run() throws Exception; }

    private volatile boolean cancelled;
    private boolean dispatched;
    private boolean finished;

    void requestCancel() { cancelled = true; }
    boolean isCancelled() { return cancelled; }

    synchronized boolean dispatch(Operation send) throws Exception {
        if (cancelled || dispatched) return false;
        dispatched = true;
        send.run();
        return true;
    }

    // True means no transport dispatch occurred; the caller can complete cancellation locally.
    synchronized boolean cancel(Operation cancelActive) throws Exception {
        if (!dispatched) return true;
        if (!finished) cancelActive.run();
        return false;
    }

    synchronized void finish() { finished = true; }
}
