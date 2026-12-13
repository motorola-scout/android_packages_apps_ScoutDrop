package local.scout.drop;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The daemon is process-wide, even when Android replaces a DropService instance. */
final class RadioQueue {
    private static final ExecutorService QUEUE = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "scoutdrop-radio");
        thread.setDaemon(true);
        return thread;
    });

    private RadioQueue() {}
    static void enqueue(Runnable command) { QUEUE.execute(command); }
}
