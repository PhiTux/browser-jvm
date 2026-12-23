package browserjvm.session;

import java.awt.Window;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import javax.swing.Timer;

/** The windows the project opened, with Swing or JavaFX, and what moves in them. */
final class Windows {
    private Windows() {
    }

    static final String JAVAFX_THREAD = "JavaFX Application Thread";

    /**
     * Closes them all, which also ends the calls that wait for a dialog.
     * Takes at most so long for each toolkit: its event thread may be in an
     * endless loop. Returns the thread that still waits for JavaFX's, or null.
     */
    static Thread close(long millis) {
        // Asking the toolkits themselves would start them.
        ThreadGroup root = Thread.currentThread().getThreadGroup();
        while (root.getParent() != null) root = root.getParent();
        Thread[] threads = new Thread[root.activeCount() + 20];
        int count = root.enumerate(threads);
        Thread swing = null, javafx = null;
        if (Arrays.stream(threads, 0, count).anyMatch((t) -> t.getName().startsWith("AWT-"))) {
            swing = start("close windows", () -> {
                stopTimers();
                for (Window w : Window.getWindows()) w.dispose();
            });
        }
        if (Arrays.stream(threads, 0, count).anyMatch((t) -> t.getName().equals(JAVAFX_THREAD))) {
            javafx = start("end JavaFX program", Windows::endJavaFX);
        }
        try {
            if (swing != null) swing.join(millis);
            if (javafx != null) javafx.join(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return javafx != null && javafx.isAlive() ? javafx : null;
    }

    private static Thread start(String name, Runnable work) {
        Thread thread = new Thread(work, name);
        thread.setDaemon(true);
        thread.start();
        return thread;
    }

    /** A method that port/javafx adds: the toolkit stays, for the next program. */
    private static void endJavaFX() {
        try {
            Class.forName("com.sun.javafx.application.PlatformImpl").getMethod("endProgram").invoke(null);
        } catch (InvocationTargetException e) {
            e.getCause().printStackTrace();
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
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
