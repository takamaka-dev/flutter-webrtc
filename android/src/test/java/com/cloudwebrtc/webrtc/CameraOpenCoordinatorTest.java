package com.cloudwebrtc.webrtc;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * CameraOpenCoordinator: the main thread never waits, one session per camera (F3), exactly one reply per request,
 * the reply watchdog (F4), the release with the session stop confirmed before the dispose (F1), a throwing
 * registrar (F5), engine detach (F7) and throwing callbacks (F8). A single-thread executor stands in for the main
 * Handler, another for the camera thread; FakeCamera models CameraCapturer: stopCapture waits for an open in
 * progress, and the session stop it queues runs later on the camera thread and ends with onCameraClosed.
 */
public class CameraOpenCoordinatorTest {
    private static final long OPEN_BOUND_MS = 300;
    private static final long CLOSE_BOUND_MS = 1000;
    private static final long REPLY_TIMEOUT_MS = 2000;

    private ExecutorService main;
    private ExecutorService cameraThread;
    private ScheduledExecutorService timer;
    private final AtomicReference<Thread> mainThreadRef = new AtomicReference<>();
    private final AtomicReference<Throwable> uncaughtOnMain = new AtomicReference<>();
    /** Every call into the coordinator, registrar, sharer and reply, in order. */
    private final List<String> order = Collections.synchronizedList(new ArrayList<String>());

    @Before
    public void setUp() throws Exception {
        main = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "test-main");
            t.setUncaughtExceptionHandler((th, ex) -> uncaughtOnMain.set(ex));
            mainThreadRef.set(t);
            return t;
        });
        cameraThread = Executors.newSingleThreadExecutor(r -> new Thread(r, "test-camera"));
        timer = Executors.newSingleThreadScheduledExecutor();
        // Warm the threads, so thread start-up does not eat into the timing margins below.
        CountDownLatch warm = new CountDownLatch(3);
        main.execute(warm::countDown);
        cameraThread.execute(warm::countDown);
        timer.execute(warm::countDown);
        assertTrue(warm.await(5, TimeUnit.SECONDS));
    }

    @After
    public void tearDown() {
        main.shutdownNow();
        cameraThread.shutdownNow();
        timer.shutdownNow();
    }

    private CameraOpenCoordinator<String> coordinator(long replyTimeoutMs) {
        return new CameraOpenCoordinator<>(cameraThread, main, (task, delayMs) -> {
            ScheduledFuture<?> f = timer.schedule(() -> main.execute(task), delayMs, TimeUnit.MILLISECONDS);
            return () -> f.cancel(false);
        }, replyTimeoutMs);
    }

    /** Runs {@code r} on the main stand-in and waits for it; returns how long the main thread was busy. */
    private long onMain(Runnable r) throws Exception {
        CountDownLatch done = new CountDownLatch(1);
        AtomicReference<Long> busy = new AtomicReference<>();
        main.execute(() -> {
            long start = System.nanoTime();
            try {
                r.run();
            } finally {
                busy.set((System.nanoTime() - start) / 1_000_000L);
                done.countDown();
            }
        });
        assertTrue(done.await(5, TimeUnit.SECONDS));
        return busy.get();
    }

    /** Lets late events land, then drains the main stand-in. */
    private void settle(long ms) throws Exception {
        Thread.sleep(ms);
        onMain(() -> { });
        CountDownLatch cam = new CountDownLatch(1);
        cameraThread.execute(cam::countDown);
        assertTrue(cam.await(5, TimeUnit.SECONDS));
        onMain(() -> { });
    }

    private final class RecordingReply implements CameraOpenCoordinator.Reply<String> {
        final String name;
        final List<String> replies = Collections.synchronizedList(new ArrayList<String>());
        final CountDownLatch first = new CountDownLatch(1);
        volatile Thread thread;
        volatile RuntimeException throwOnSuccess;

        RecordingReply(String name) {
            this.name = name;
        }

        @Override
        public void success(String value) {
            record("ok:" + value);
            if (throwOnSuccess != null) throw throwOnSuccess;
        }

        @Override
        public void failure(String message) {
            record("fail");
        }

        private void record(String what) {
            thread = Thread.currentThread();
            replies.add(what);
            order.add(name + "." + what);
            first.countDown();
        }

        String awaitReply() throws InterruptedException {
            assertTrue(name + " got no reply", first.await(5, TimeUnit.SECONDS));
            return replies.get(0);
        }
    }

    /** Models CameraCapturer around one capturer. */
    private static final class FakeCamera implements CameraOpenCoordinator.Camera {
        final CameraEventsHandler events;
        final List<String> log = Collections.synchronizedList(new ArrayList<String>());
        final AtomicInteger starts = new AtomicInteger();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch disposed = new CountDownLatch(1);
        /** After start: the first frame arrives after this many ms (-1: never). */
        volatile long openAfterMs = -1;
        /** After start: the final failure (ERROR then CLOSED) after this many ms (-1: never). */
        volatile long failAfterMs = -1;
        /** stop(): CameraCapturer's own 10 s open timeout sends onCameraError while stopCapture waits (N1). */
        volatile boolean timeoutErrorDuringStop;
        volatile boolean sessionUp;
        volatile CountDownLatch opening;
        /** The capturer's camera thread (the SurfaceTextureHelper's looper); dispose quits it, dropping queued work. */
        final ExecutorService cameraLooper = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "fake-camera-looper");
            t.setDaemon(true);
            return t;
        });

        FakeCamera(CameraEventsHandler events) {
            this.events = events;
        }

        @Override
        public void start() {
            starts.incrementAndGet();
            log.add("start");
            final CountDownLatch o = new CountDownLatch(1);
            opening = o;
            events.onCameraOpening("cam");
            started.countDown();
            if (openAfterMs >= 0) {
                later(openAfterMs, () -> {
                    sessionUp = true;
                    log.add("session-up");
                    o.countDown();
                    events.onFirstFrameAvailable();
                });
            } else if (failAfterMs >= 0) {
                later(failAfterMs, () -> {
                    log.add("failed");
                    o.countDown();
                    events.onCameraError("CameraService: access restricted (-13)");
                    events.onCameraClosed();
                });
            }
        }

        @Override
        public void stop() throws InterruptedException {
            log.add("stop");
            if (timeoutErrorDuringStop) {
                events.onCameraError("Camera failed to start within timeout.");
            }
            CountDownLatch o = opening;
            if (o != null) {
                o.await(5, TimeUnit.SECONDS); // stopCapture waits while the session is opening
            }
            if (sessionUp) {
                // The session stop is queued at the tail of the camera thread and ends with onCameraClosed.
                cameraLooper.execute(() -> {
                    try {
                        Thread.sleep(50); // CameraDevice.close() in the HAL
                    } catch (InterruptedException e) {
                        return;
                    }
                    sessionUp = false;
                    log.add("session-closed");
                    events.onCameraClosed();
                });
            }
        }

        @Override
        public boolean drainCameraThread(long timeoutMs) throws InterruptedException {
            CountDownLatch marker = new CountDownLatch(1);
            cameraLooper.execute(marker::countDown);
            return marker.await(timeoutMs, TimeUnit.MILLISECONDS);
        }

        @Override
        public void dispose() {
            log.add("dispose");
            // SurfaceTextureHelper.dispose quits the looper: whatever is still queued on it never runs.
            cameraLooper.shutdownNow();
            disposed.countDown();
        }

        void awaitDisposed() throws InterruptedException {
            assertTrue("never disposed: " + log, disposed.await(5, TimeUnit.SECONDS));
        }

        private static void later(long ms, Runnable r) {
            Thread t = new Thread(() -> {
                try {
                    Thread.sleep(ms);
                } catch (InterruptedException e) {
                    return;
                }
                r.run();
            }, "fake-camera-session");
            t.setDaemon(true);
            t.start();
        }
    }

    private static CameraEventsHandler events(long openBoundMs) {
        return new CameraEventsHandler(openBoundMs, CLOSE_BOUND_MS);
    }

    private CameraOpenCoordinator.Registrar<String> registrar(String value) {
        return () -> {
            order.add("register");
            assertSame(mainThreadRef.get(), Thread.currentThread());
            return value;
        };
    }

    @Test(timeout = 15_000)
    public void opensOffTheMainThreadAndRepliesOnIt() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS));
        cam.openAfterMs = 150;
        RecordingReply reply = new RecordingReply("r1");
        long busy = onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), reply));
        assertTrue("the main thread was busy " + busy + " ms", busy < 100);
        assertEquals("replied before the camera opened", 1, reply.first.getCount());
        assertEquals("ok:primary", reply.awaitReply());
        assertSame(mainThreadRef.get(), reply.thread);
        settle(100);
        assertEquals(Arrays.asList("start", "session-up"), cam.log);
        assertEquals(1, reply.replies.size());
        assertNull(uncaughtOnMain.get());
    }

    @Test(timeout = 15_000)
    public void aRefusedOpenFailsOnceAndIsReleased() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS * 10));
        cam.failAfterMs = 20;
        RecordingReply reply = new RecordingReply("r1");
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), reply));
        assertEquals("fail", reply.awaitReply());
        cam.awaitDisposed();
        settle(100);
        assertEquals(Arrays.asList("start", "failed", "stop", "dispose"), cam.log);
        assertFalse(order.contains("register"));
        assertEquals(1, reply.replies.size());
    }

    /** F1: the open timed out, then the session came up; its stop must run before the dispose. */
    @Test(timeout = 15_000)
    public void aLateSessionAfterTheOpenTimeoutIsClosedBeforeTheDispose() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS));
        cam.openAfterMs = OPEN_BOUND_MS + 200;
        RecordingReply reply = new RecordingReply("r1");
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), reply));
        cam.awaitDisposed();
        assertEquals("fail", reply.awaitReply());
        settle(100);
        // stop() was entered at the timeout and waited for the open (stopCapture waits on sessionOpening).
        assertEquals(Arrays.asList("start", "stop", "session-up", "session-closed", "dispose"), cam.log);
        assertFalse(order.contains("register"));
        assertEquals(1, reply.replies.size());
    }

    /**
     * N1: as above, but CameraCapturer's own open timeout sends onCameraError while stopCapture waits, before the
     * session comes up. The release must still let the queued session stop run before the dispose.
     */
    @Test(timeout = 15_000)
    public void aTimeoutErrorDuringTheStopDoesNotLetTheDisposeDropTheSessionStop() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS));
        cam.openAfterMs = OPEN_BOUND_MS + 200;
        cam.timeoutErrorDuringStop = true;
        RecordingReply reply = new RecordingReply("r1");
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), reply));
        cam.awaitDisposed();
        assertEquals("fail", reply.awaitReply());
        settle(100);
        assertEquals(Arrays.asList("start", "stop", "session-up", "session-closed", "dispose"), cam.log);
        assertEquals(1, reply.replies.size());
    }

    /** F3: a second request for a camera that is opening waits for it and shares it: one session. */
    @Test(timeout = 15_000)
    public void aSecondRequestForAnOpeningCameraSharesItsSession() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS * 10));
        cam.openAfterMs = 400;
        RecordingReply r1 = new RecordingReply("r1");
        RecordingReply r2 = new RecordingReply("r2");
        AtomicReference<Boolean> joined = new AtomicReference<>();
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), r1));
        onMain(() -> joined.set(c.joinIfOpening("cam", () -> {
            order.add("share");
            return "shared";
        }, r2)));
        assertTrue(joined.get());
        assertEquals("ok:primary", r1.awaitReply());
        assertEquals("ok:shared", r2.awaitReply());
        settle(100);
        assertEquals(1, cam.starts.get());
        assertEquals(Arrays.asList("register", "r1.ok:primary", "share", "r2.ok:shared"), order);
        // Done: a later request for the camera is not joined (the caller then finds the registered capturer).
        AtomicReference<Boolean> again = new AtomicReference<>();
        onMain(() -> again.set(c.joinIfOpening("cam", () -> "x", new RecordingReply("r3"))));
        assertFalse(again.get());
    }

    @Test(timeout = 15_000)
    public void aJoinedRequestFailsWithTheOpenerAndAThrowingSharerFailsOnlyItsRequest() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera refused = new FakeCamera(events(OPEN_BOUND_MS * 10));
        refused.failAfterMs = 400;
        RecordingReply r1 = new RecordingReply("r1");
        RecordingReply r2 = new RecordingReply("r2");
        onMain(() -> c.open("cam", refused.events, refused, registrar("primary"), r1));
        onMain(() -> c.joinIfOpening("cam", () -> "shared", r2));
        assertEquals("fail", r1.awaitReply());
        assertEquals("fail", r2.awaitReply());

        FakeCamera ok = new FakeCamera(events(OPEN_BOUND_MS * 10));
        ok.openAfterMs = 400;
        RecordingReply r3 = new RecordingReply("r3");
        RecordingReply r4 = new RecordingReply("r4");
        onMain(() -> c.open("cam2", ok.events, ok, registrar("primary2"), r3));
        onMain(() -> c.joinIfOpening("cam2", () -> {
            throw new IllegalStateException("factory gone");
        }, r4));
        assertEquals("ok:primary2", r3.awaitReply());
        assertEquals("fail", r4.awaitReply());
        settle(100);
        for (RecordingReply r : Arrays.asList(r1, r2, r3, r4)) {
            assertEquals(r.name + " " + r.replies, 1, r.replies.size());
        }
        assertNull(uncaughtOnMain.get());
    }

    /**
     * F4: the camera thread is wedged (a stopCapture waiting forever): the watchdog fails the request once; a
     * request for that camera fails at once meanwhile; the cancelled open never starts and is disposed.
     */
    @Test(timeout = 15_000)
    public void theWatchdogFailsAWedgedRequestOnceAndItsStartIsSkipped() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(300);
        CountDownLatch wedge = new CountDownLatch(1);
        cameraThread.execute(() -> {
            try {
                wedge.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
            }
        });
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS));
        cam.openAfterMs = 10;
        RecordingReply r1 = new RecordingReply("r1");
        long start = System.nanoTime();
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), r1));
        assertEquals("fail", r1.awaitReply());
        long ms = (System.nanoTime() - start) / 1_000_000L;
        assertTrue("watchdog after " + ms + " ms", ms >= 300 && ms < 3000);

        RecordingReply r2 = new RecordingReply("r2");
        AtomicReference<Boolean> joined = new AtomicReference<>();
        onMain(() -> joined.set(c.joinIfOpening("cam", () -> "shared", r2)));
        assertTrue(joined.get());
        assertEquals("fail", r2.awaitReply());

        wedge.countDown();
        cam.awaitDisposed();
        settle(150);
        assertEquals(0, cam.starts.get());
        assertEquals(Collections.singletonList("dispose"), cam.log);
        assertEquals(1, r1.replies.size());
        assertEquals(1, r2.replies.size());
        assertFalse(order.contains("register"));
    }

    /** F4: the first frame arrives after the watchdog fired: the camera is released, never registered. */
    @Test(timeout = 15_000)
    public void anOpenedAfterTheWatchdogIsReleasedNotRegistered() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(400);
        FakeCamera cam = new FakeCamera(events(3000));
        cam.openAfterMs = 1000;
        RecordingReply r1 = new RecordingReply("r1");
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), r1));
        assertEquals("fail", r1.awaitReply());
        cam.awaitDisposed();
        settle(150);
        assertEquals(Arrays.asList("start", "session-up", "stop", "session-closed", "dispose"), cam.log);
        assertFalse(order.contains("register"));
        assertEquals(1, r1.replies.size());
    }

    /** F5: the registrar throws after the camera opened: one failure, and the running camera is released. */
    @Test(timeout = 15_000)
    public void aThrowingRegistrarFailsOnceAndReleasesTheCamera() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS * 10));
        cam.openAfterMs = 400;
        RecordingReply r1 = new RecordingReply("r1");
        RecordingReply r2 = new RecordingReply("r2");
        onMain(() -> c.open("cam", cam.events, cam, () -> {
            throw new IllegalStateException("PeerConnectionFactory has been disposed");
        }, r1));
        onMain(() -> c.joinIfOpening("cam", () -> "shared", r2));
        assertEquals("fail", r1.awaitReply());
        assertEquals("fail", r2.awaitReply());
        cam.awaitDisposed();
        settle(150);
        assertEquals(Arrays.asList("start", "session-up", "stop", "session-closed", "dispose"), cam.log);
        assertEquals(1, r1.replies.size());
        assertEquals(1, r2.replies.size());
        assertNull(uncaughtOnMain.get());
    }

    /** F7: engine detach during an open: fail now; the late OPENED is released; later opens fail at once. */
    @Test(timeout = 15_000)
    public void disposeFailsInFlightOpensAndReleasesTheirCameras() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS * 10));
        cam.openAfterMs = 200;
        RecordingReply r1 = new RecordingReply("r1");
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), r1));
        // Detach while the camera is opening (a detach before the start skips the start: covered by the watchdog test).
        assertTrue(cam.started.await(5, TimeUnit.SECONDS));
        onMain(c::dispose);
        assertEquals(1, r1.replies.size());
        assertEquals("fail", r1.replies.get(0));
        cam.awaitDisposed();
        settle(150);
        assertEquals(Arrays.asList("start", "session-up", "stop", "session-closed", "dispose"), cam.log);
        assertFalse(order.contains("register"));
        assertEquals(1, r1.replies.size());

        FakeCamera after = new FakeCamera(events(OPEN_BOUND_MS));
        after.openAfterMs = 10;
        RecordingReply r2 = new RecordingReply("r2");
        onMain(() -> c.open("cam", after.events, after, registrar("primary"), r2));
        assertEquals("fail", r2.awaitReply());
        after.awaitDisposed();
        assertEquals(0, after.starts.get());
    }

    /** F8: a reply that throws on the main thread is contained; the other requests still get theirs. */
    @Test(timeout = 15_000)
    public void aThrowingReplyDoesNotCrashTheMainThread() throws Exception {
        CameraOpenCoordinator<String> c = coordinator(REPLY_TIMEOUT_MS);
        FakeCamera cam = new FakeCamera(events(OPEN_BOUND_MS * 10));
        cam.openAfterMs = 400;
        RecordingReply r1 = new RecordingReply("r1");
        r1.throwOnSuccess = new IllegalStateException("Reply already submitted");
        RecordingReply r2 = new RecordingReply("r2");
        onMain(() -> c.open("cam", cam.events, cam, registrar("primary"), r1));
        onMain(() -> c.joinIfOpening("cam", () -> "shared", r2));
        assertEquals("ok:primary", r1.awaitReply());
        assertEquals("ok:shared", r2.awaitReply());
        settle(100);
        assertNull(uncaughtOnMain.get());
        assertEquals(1, r1.replies.size());
        assertEquals(1, r2.replies.size());
    }
}
