package com.example.vtlab.gate;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;

/**
 * Test hook. A request holds a JDBC connection until {@link #releaseAll()}.
 * The pool-limit test uses this so it can assert Hikari's pending gauge
 * without depending on how long {@code pg_sleep} takes.
 *
 * <p>{@code Object.wait} inside {@code synchronized} does not pin the carrier on JDK 24+ (JEP 491).
 * This class is not the pinning demo; {@code BlockingPin} is.
 */
@Component
@ConditionalOnProperty(prefix = "lab.gate", name = "enabled", havingValue = "true")
public class ConnectionGate {

    private final Object monitor = new Object();
    private boolean released;
    private int holding;

    public void arm() {
        synchronized (monitor) {
            released = false;
        }
    }

    public int holding() {
        synchronized (monitor) {
            return holding;
        }
    }

    public void awaitRelease() throws InterruptedException {
        synchronized (monitor) {
            holding++;
            try {
                while (!released) {
                    monitor.wait();
                }
            } finally {
                holding--;
            }
        }
    }

    public void releaseAll() {
        synchronized (monitor) {
            released = true;
            monitor.notifyAll();
        }
    }
}
