package com.example.vtlab.pinning;

import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import org.springframework.stereotype.Component;

/**
 * Wraps a blocking call in one of four ways.
 *
 * <ul>
 *   <li>{@code none} runs the call with no extra lock.
 *   <li>{@code synchronized} holds one shared monitor around the call.
 *       On JDK 21-23 this pinned the carrier. On JDK 24+ (JEP 491) it does not.
 *   <li>{@code reentrant-lock} is the same critical section with a
 *       {@link ReentrantLock}. That lock never pinned, on any JDK that has virtual threads.
 *   <li>{@code native} runs the call from a libc {@code qsort} upcall, which still pins on JDK 25.
 * </ul>
 *
 * <p>The monitor and the lock are process-wide, so concurrent requests queue.
 * That queue is lock contention. It is not, by itself, pinning. JFR tells them apart.
 */
@Component
public class BlockingPin {

    private final Object monitor = new Object();
    private final ReentrantLock lock = new ReentrantLock();
    private final NativeCallbackPin nativeCallbackPin;

    public BlockingPin(NativeCallbackPin nativeCallbackPin) {
        this.nativeCallbackPin = nativeCallbackPin;
    }

    public <T> T call(PinningMode mode, Supplier<T> blocking) {
        final class Box {
            T value;
        }
        Box box = new Box();
        around(mode, () -> box.value = blocking.get());
        return box.value;
    }

    public void around(PinningMode mode, Runnable blocking) {
        switch (mode) {
            case NONE -> blocking.run();
            case SYNCHRONIZED -> {
                synchronized (monitor) {
                    blocking.run();
                }
            }
            case REENTRANT_LOCK -> {
                lock.lock();
                try {
                    blocking.run();
                } finally {
                    lock.unlock();
                }
            }
            case NATIVE -> nativeCallbackPin.runPinned(blocking);
        }
    }
}
