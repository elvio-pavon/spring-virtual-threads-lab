package com.example.vtlab.pinning;

import java.lang.foreign.Arena;
import java.lang.foreign.FunctionDescriptor;
import java.lang.foreign.Linker;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import org.springframework.stereotype.Component;

/**
 * Runs work on a virtual thread while a native frame is still on the stack.
 *
 * <p>libc {@code qsort} takes a function pointer and calls it. The compare
 * upcall runs {@code blocking}. On JDK 24 and later that is one of the cases
 * that still pins the carrier: native or FFM code calls back into Java, and
 * that Java blocks. See JEP 491. {@code synchronized} does not do this anymore.
 *
 * <p>The process needs {@code --enable-native-access=ALL-UNNAMED}.
 */
@Component
public final class NativeCallbackPin {

    private static final ThreadLocal<Runnable> TASK = new ThreadLocal<>();
    private static final ThreadLocal<Throwable> FAILURE = new ThreadLocal<>();
    private static final ThreadLocal<Boolean> INVOKED = ThreadLocal.withInitial(() -> Boolean.FALSE);

    private volatile Linker linker;
    private volatile MethodHandle compareHandle;
    private volatile MethodHandle qsort;

    public NativeCallbackPin() {
    }

    public void runPinned(Runnable blocking) {
        bind();
        INVOKED.set(Boolean.FALSE);
        FAILURE.remove();
        try (Arena arena = Arena.ofConfined()) {
            MemorySegment callback = linker.upcallStub(
                    compareHandle,
                    FunctionDescriptor.of(ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    arena);
            MemorySegment array = arena.allocate(ValueLayout.JAVA_INT, 2);
            array.setAtIndex(ValueLayout.JAVA_INT, 0, 2);
            array.setAtIndex(ValueLayout.JAVA_INT, 1, 1);
            TASK.set(blocking);
            try {
                qsort.invokeExact(array, 2L, ValueLayout.JAVA_INT.byteSize(), callback);
            } catch (Throwable ex) {
                throw new IllegalStateException("libc qsort failed", ex);
            } finally {
                TASK.remove();
            }
        }
        if (!Boolean.TRUE.equals(INVOKED.get())) {
            throw new IllegalStateException("libc qsort did not call back into Java, so the work was not pinned");
        }
        Throwable failure = FAILURE.get();
        FAILURE.remove();
        INVOKED.remove();
        if (failure instanceof RuntimeException runtime) {
            throw runtime;
        }
        if (failure instanceof Error error) {
            throw error;
        }
        if (failure != null) {
            throw new IllegalStateException(failure);
        }
    }

    /**
     * Called by libc on this same thread. Pointers are not read: the upcall
     * segments have an unknown size, and the sort order does not matter.
     * Exceptions must not escape into native code.
     */
    private static int compare(MemorySegment ignoredLeft, MemorySegment ignoredRight) {
        if (Boolean.TRUE.equals(INVOKED.get())) {
            return 0;
        }
        INVOKED.set(Boolean.TRUE);
        Runnable task = TASK.get();
        TASK.remove();
        if (task != null) {
            try {
                task.run();
            } catch (Throwable ex) {
                FAILURE.set(ex);
            }
        }
        return 0;
    }

    private void bind() {
        if (qsort != null) {
            return;
        }
        synchronized (this) {
            if (qsort != null) {
                return;
            }
            Linker boundLinker = Linker.nativeLinker();
            MemorySegment symbol = boundLinker.defaultLookup().find("qsort").orElseThrow(() -> new IllegalStateException(
                    "libc qsort was not found. Native pinning mode needs a libc that exports qsort "
                            + "(Linux and macOS do)."));
            MethodHandle boundQsort = boundLinker.downcallHandle(
                    symbol,
                    FunctionDescriptor.ofVoid(
                            ValueLayout.ADDRESS,
                            ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG,
                            ValueLayout.ADDRESS));
            MethodHandle boundCompare;
            try {
                boundCompare = MethodHandles.lookup().findStatic(
                        NativeCallbackPin.class,
                        "compare",
                        MethodType.methodType(int.class, MemorySegment.class, MemorySegment.class));
            } catch (NoSuchMethodException | IllegalAccessException ex) {
                throw new IllegalStateException("Could not bind the qsort callback", ex);
            }
            linker = boundLinker;
            compareHandle = boundCompare;
            qsort = boundQsort;
        }
    }
}
