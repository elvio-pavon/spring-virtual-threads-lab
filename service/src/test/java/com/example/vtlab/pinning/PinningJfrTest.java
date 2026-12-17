package com.example.vtlab.pinning;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;

/**
 * Locks the JDK 25 pinning behaviour this lab documents.
 * {@code synchronized} and {@link java.util.concurrent.locks.ReentrantLock} must not record
 * {@code jdk.VirtualThreadPinned} for a sleep. The native callback must record one,
 * with reason {@code Native or VM frame on stack}.
 */
class PinningJfrTest {

    private final BlockingPin pinning = new BlockingPin(new NativeCallbackPin());

    @Test
    void nativeCallbackRecordsVirtualThreadPinned() throws Exception {
        List<RecordedEvent> events = record(() -> pinning.around(PinningMode.NATIVE, () -> sleep(50)));
        List<RecordedEvent> ours = events.stream().filter(PinningJfrTest::stackMentionsPin).toList();
        assertThat(ours).isNotEmpty();
        RecordedEvent event = ours.getFirst();
        assertThat(event.getString("pinnedReason")).isEqualTo("Native or VM frame on stack");
        assertThat(event.getString("blockingOperation")).isEqualTo("LockSupport.park");
        assertThat(event.getDuration()).isGreaterThan(Duration.ZERO);
    }

    @Test
    void synchronizedSleepDoesNotRecordVirtualThreadPinned() throws Exception {
        List<RecordedEvent> events = record(() -> pinning.around(PinningMode.SYNCHRONIZED, () -> sleep(50)));
        assertThat(events.stream().filter(PinningJfrTest::stackMentionsPin)).isEmpty();
    }

    @Test
    void reentrantLockSleepDoesNotRecordVirtualThreadPinned() throws Exception {
        List<RecordedEvent> events = record(() -> pinning.around(PinningMode.REENTRANT_LOCK, () -> sleep(50)));
        assertThat(events.stream().filter(PinningJfrTest::stackMentionsPin)).isEmpty();
    }

    private static List<RecordedEvent> record(Runnable body) throws Exception {
        AtomicReference<Throwable> failure = new AtomicReference<>();
        try (Recording recording = new Recording()) {
            recording.enable("jdk.VirtualThreadPinned").withThreshold(Duration.ofMillis(1));
            recording.start();
            Thread thread = Thread.ofVirtual().name("pin-jfr").start(() -> {
                try {
                    body.run();
                } catch (Throwable thrown) {
                    failure.set(thrown);
                }
            });
            thread.join();
            recording.stop();
            assertThat(failure.get()).isNull();
            Path path = Files.createTempFile("vtlab-pin", ".jfr");
            recording.dump(path);
            List<RecordedEvent> events = new ArrayList<>();
            try (RecordingFile file = new RecordingFile(path)) {
                while (file.hasMoreEvents()) {
                    RecordedEvent event = file.readEvent();
                    if ("jdk.VirtualThreadPinned".equals(event.getEventType().getName())) {
                        events.add(event);
                    }
                }
            }
            return events;
        }
    }

    private static boolean stackMentionsPin(RecordedEvent event) {
        if (event.getStackTrace() == null) {
            return false;
        }
        for (RecordedFrame frame : event.getStackTrace().getFrames()) {
            String type = frame.getMethod().getType().getName();
            if (type.startsWith("com.example.vtlab.pinning.")) {
                return true;
            }
        }
        return false;
    }

    private static void sleep(int millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(ex);
        }
    }
}
