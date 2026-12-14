package local.scout.drop;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** Host regression checks for the dispatch boundary and shared radio queue. */
public final class SendLifecycleTest {
    public static void main(String[] args) throws Exception {
        cancelWhileProviderIsBlocked();
        cancelAfterDispatchBegins();
        staleShutdownBeforeRetry();
        discoverySurvivesLateServiceRelease();
        failedStartIsNotAHold();
        duplicateReceiveKeepsTheInFlightCheck();
        stoppedReceiveRejectsThePendingCheck();
        System.out.println("ScoutDrop lifecycle: 7 host checks passed");
    }

    private static void cancelWhileProviderIsBlocked() throws Exception {
        SendGate gate = new SendGate();
        AtomicInteger offers = new AtomicInteger();
        CountDownLatch opening = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        Thread provider = background(failure, () -> {
            opening.countDown();
            await(release);
            gate.dispatch(offers::incrementAndGet);
        });
        await(opening);
        gate.requestCancel();
        check(gate.cancel(() -> { throw new AssertionError("not yet active"); }), "cancel locally");
        release.countDown();
        join(provider, failure);
        check(offers.get() == 0, "no offer from the cancelled file");
        SendGate retry = new SendGate();
        check(retry.dispatch(offers::incrementAndGet), "retry dispatches");
        check(!retry.dispatch(offers::incrementAndGet) && offers.get() == 1, "claim once");
    }

    private static void cancelAfterDispatchBegins() throws Exception {
        SendGate gate = new SendGate();
        CountDownLatch writing = new CountDownLatch(1), release = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        List<String> calls = new ArrayList<>();
        Thread writer = background(failure, () -> gate.dispatch(() -> {
            writing.countDown();
            await(release);
            calls.add("send");
        }));
        await(writing);
        gate.requestCancel();
        Thread cancel = background(failure, () -> {
            check(!gate.cancel(() -> calls.add("cancel")), "already active");
        });
        release.countDown();
        join(writer, failure);
        join(cancel, failure);
        check(calls.equals(Arrays.asList("send", "cancel")), "cancel ordered after write");
        gate.finish();
        gate.cancel(() -> { throw new AssertionError("finished sends aren't cancelled again"); });
    }

    private static void staleShutdownBeforeRetry() throws Exception {
        CountDownLatch end = new CountDownLatch(1), shutdown = new CountDownLatch(1);
        List<String> calls = new ArrayList<>();
        RadioQueue.enqueue(() -> {
            try { await(shutdown); } catch (Exception e) { throw new AssertionError(e); }
            calls.add("old stop");
        });
        RadioQueue.enqueue(() -> { calls.add("new start"); end.countDown(); });
        shutdown.countDown();
        await(end);
        check(calls.equals(Arrays.asList("old stop", "new start")), "shutdown cannot overtake retry");
    }

    // A picker starts discovery after Cancel. The service's late release must not
    // be a raw stop that runs after that discovery start.
    private static void discoverySurvivesLateServiceRelease() throws Exception {
        List<String> calls = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        RadioQueue.acquire(() -> { calls.add("discovery-start"); return null; }, null);
        RadioQueue.acquire(() -> { calls.add("service-start"); return null; }, null);
        RadioQueue.release(() -> calls.add("service-stop"));
        RadioQueue.enqueue(() -> {
            calls.add("observed");
            done.countDown();
        });
        await(done);
        check(calls.equals(Arrays.asList("discovery-start", "observed")),
            "late service release leaves discovery up");
        CountDownLatch stopped = new CountDownLatch(1);
        RadioQueue.release(() -> calls.add("discovery-stop"));
        RadioQueue.enqueue(() -> stopped.countDown());
        await(stopped);
        check(calls.equals(Arrays.asList("discovery-start", "observed", "discovery-stop")),
            "last owner stops the radio");
    }

    private static void failedStartIsNotAHold() throws Exception {
        List<String> calls = new ArrayList<>();
        CountDownLatch done = new CountDownLatch(1);
        RadioQueue.release(() -> calls.add("stray-stop"));
        RadioQueue.acquire(() -> { calls.add("start"); return "down"; }, null);
        RadioQueue.release(() -> calls.add("stop-after-failure"));
        RadioQueue.enqueue(() -> done.countDown());
        await(done);
        check(calls.equals(Arrays.asList("start")), "a failed start does not take a hold");
    }

    // Double-tapping receive used to bump the generation, fail the pending Wi-Fi
    // check, and leave receiving on with no receiver.
    private static void duplicateReceiveKeepsTheInFlightCheck() {
        ReceiveGate gate = new ReceiveGate();
        int first = gate.onRequest();
        check(first != 0, "receive check starts");
        check(gate.onRequest() == 0, "second receive joins the check");
        check(gate.phase() == ReceiveGate.Phase.CHECKING, "still checking");
        check(gate.current(first) && gate.acceptCheck(first), "pending check is current");
        check(gate.acceptStart(first), "receiver starts");
        check(gate.phase() == ReceiveGate.Phase.RUNNING, "receiving");
        check(gate.onRequest() == 0, "already receiving does not recheck");
        check(gate.restart(first) && gate.phase() == ReceiveGate.Phase.STARTING, "missing receiver restarts");
        check(gate.acceptStart(first) && gate.phase() == ReceiveGate.Phase.RUNNING, "restart finishes");
    }

    private static void stoppedReceiveRejectsThePendingCheck() {
        ReceiveGate gate = new ReceiveGate();
        int first = gate.onRequest();
        gate.stop();
        check(!gate.acceptCheck(first), "pending check cannot start");
        check(gate.phase() == ReceiveGate.Phase.IDLE, "receive is off");
        int again = gate.onRequest();
        check(again != 0 && again != first, "a later receive gets its own check");
        check(gate.acceptCheck(again) && gate.acceptStart(again), "that check can start");
        check(gate.phase() == ReceiveGate.Phase.RUNNING, "receiving again");
    }

    private static Thread background(AtomicReference<Throwable> failure, SendGate.Operation body) {
        Thread t = new Thread(() -> {
            try { body.run(); } catch (Throwable t1) { failure.compareAndSet(null, t1); }
        });
        t.setDaemon(true);
        t.start();
        return t;
    }
    private static void join(Thread t, AtomicReference<Throwable> failure) throws Exception {
        t.join(3000);
        check(!t.isAlive(), "worker finished");
        if (failure.get() != null) throw new AssertionError(failure.get());
    }
    private static void await(CountDownLatch latch) throws Exception {
        check(latch.await(3, TimeUnit.SECONDS), "latch reached");
    }
    private static void check(boolean condition, String reason) {
        if (!condition) throw new AssertionError(reason);
    }
}
