package local.scout.drop;

/**
 * One receive attempt at a time. A second on-request joins the attempt already
 * in flight instead of invalidating its Wi-Fi check, so receive mode ends
 * either running or off.
 */
final class ReceiveGate {
    enum Phase { IDLE, CHECKING, STARTING, RUNNING }

    private int generation;
    private Phase phase = Phase.IDLE;

    synchronized Phase phase() { return phase; }
    synchronized int generation() { return generation; }
    synchronized boolean current(int generation) { return generation == this.generation; }

    /** @return a generation when a new Wi-Fi check starts; 0 when one is already underway */
    synchronized int onRequest() {
        if (phase != Phase.IDLE) return 0;
        phase = Phase.CHECKING;
        return ++generation;
    }

    synchronized boolean acceptCheck(int generation) {
        if (phase != Phase.CHECKING || generation != this.generation) return false;
        phase = Phase.STARTING;
        return true;
    }

    synchronized boolean acceptStart(int generation) {
        if (phase != Phase.STARTING || generation != this.generation) return false;
        phase = Phase.RUNNING;
        return true;
    }

    /** The session should still be up, but its receiver is gone. */
    synchronized boolean restart(int generation) {
        if (phase != Phase.RUNNING || generation != this.generation) return false;
        phase = Phase.STARTING;
        return true;
    }

    synchronized int stop() {
        phase = Phase.IDLE;
        return ++generation;
    }
}
