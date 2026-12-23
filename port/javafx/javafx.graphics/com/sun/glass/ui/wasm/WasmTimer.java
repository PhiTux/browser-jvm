/*
 * browser-jvm: JavaFX for a web page. Licensed like OpenJDK, under the GNU
 * General Public License version 2 with the "Classpath" exception; see the
 * LICENSE file that accompanies this code.
 */
package com.sun.glass.ui.wasm;

import com.sun.glass.ui.Timer;

/** Runs on the event thread, between events. */
final class WasmTimer extends Timer {
    private final WasmApplication application;
    private Runnable runnable;
    private long period, next;
    private boolean running;

    WasmTimer(WasmApplication application, Runnable runnable) {
        super(runnable);
        this.application = application;
    }

    @Override
    protected long _start(Runnable runnable) {
        throw new RuntimeException("no vsync timer");
    }

    @Override
    protected long _start(Runnable runnable, int period) {
        synchronized (application.timers) {
            this.runnable = runnable;
            this.period = Math.max(1, period) * 1_000_000L;
            application.timers.add(this);
            running = true;
            next = System.nanoTime() + this.period;
        }
        application.wake();
        return 1;
    }

    @Override
    protected void _stop(long timer) {
        synchronized (application.timers) {
            running = false;
            application.timers.remove(this);
        }
    }

    @Override
    protected void _pause(long timer) {
        synchronized (application.timers) {
            running = false;
        }
    }

    @Override
    protected void _resume(long timer) {
        synchronized (application.timers) {
            if (running) return;
            running = true;
            next = System.nanoTime();
        }
        application.wake();
    }

    /** What to run now, if it is due. Holding application.timers. */
    Runnable due(long now) {
        if (!running || next - now > 0) return null;
        next += period;
        if (next - now <= 0) next = now + period; // too late to catch up
        return runnable;
    }

    /** Nanoseconds from now, or Long.MAX_VALUE. Holding application.timers. */
    long untilDue(long now) {
        return running ? Math.max(0, next - now) : Long.MAX_VALUE;
    }
}
