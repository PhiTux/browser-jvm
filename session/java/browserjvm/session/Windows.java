package browserjvm.session;

import java.awt.Window;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import javax.swing.Timer;

/** The windows the project opened, and its Swing timers. */
final class Windows {
    private Windows() {
    }

    /**
     * Closes them all, which also ends the calls that wait for a dialog.
     * Takes at most so long: the event thread may be in an endless loop.
     */
    static void close(long millis) {
        // Asking AWT itself would start it.
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        while (root.getParent() != null) root = root.getParent();
        Thread[] threads = new Thread[root.activeCount() + 20];
        int count = root.enumerate(threads);
        boolean used = Arrays.stream(threads, 0, count).anyMatch((t) -> t.getName().startsWith("AWT-"));
        if (!used) return;
        Thread closer = new Thread(() -> {
            stopTimers();
            for (Window w : Window.getWindows()) w.dispose();
        }, "close windows");
        closer.setDaemon(true);
        closer.start();
        try {
            closer.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** They run on a thread of Swing's own, and would go on for the next project. */
    private static void stopTimers() {
        try {
            Field shared = Class.forName("javax.swing.TimerQueue").getDeclaredField("sharedInstance");
            shared.setAccessible(true);
            Object timers = shared.get(null);
            if (timers == null) return;
            Field queue = timers.getClass().getDeclaredField("queue");
            queue.setAccessible(true);
            for (Object entry : ((Collection<?>) queue.get(timers)).toArray()) {
                Method timer = entry.getClass().getDeclaredMethod("getTimer");
                timer.setAccessible(true);
                ((Timer) timer.invoke(entry)).stop();
            }
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
    }
}
