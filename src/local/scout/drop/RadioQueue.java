package local.scout.drop;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The daemon radio is process-wide. Holders share one start and the last
 * release is the only stop, so one session cannot shut the radio out from
 * under another. Work stays ordered across DropService instances.
 */
final class RadioQueue {
    private static final ExecutorService QUEUE = Executors.newSingleThreadExecutor(r -> {
        Thread thread = new Thread(r, "scoutdrop-radio");
        thread.setDaemon(true);
        return thread;
    });
    /** Touched only on {@link #QUEUE}. */
    private static int holders;

    private RadioQueue() {}

    interface Attempt { String error() throws Exception; }
    interface Listener { void done(String error); }

    static void enqueue(Runnable command) { QUEUE.execute(command); }

    /**
     * Take one hold. {@code start} runs only when the radio is coming up for
     * the first holder; a null error means the caller must {@link #release} once.
     * {@code listener} runs on the radio thread.
     */
    static void acquire(Attempt start, Listener listener) {
        QUEUE.execute(() -> {
            String error = null;
            if (holders == 0) {
                try {
                    error = start.error();
                } catch (Exception e) {
                    error = e.toString();
                }
            }
            if (error == null) holders++;
            if (listener != null) listener.done(error);
        });
    }

    /** Drop one hold. {@code stop} runs only when the last holder leaves. */
    static void release(Runnable stop) {
        QUEUE.execute(() -> {
            if (holders <= 0) return;
            if (--holders == 0 && stop != null) stop.run();
        });
    }
}
