package browserjvm.session;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Collection;
import java.util.concurrent.CountDownLatch;

/** Starts JavaFX before the project does, for objects that are created without a program. */
final class JavaFX {
    private JavaFX() {
    }

    private static final byte[] ANY = "javafx/".getBytes(StandardCharsets.UTF_8);
    private static final byte[] CONTROLS = "javafx/scene/control/".getBytes(StandardCharsets.UTF_8);

    /**
     * If these classes use JavaFX, starts it and returns when it runs. Else a
     * button, for example, could not be created outside of a program, and never
     * after the first attempt, because its class had failed to initialize.
     */
    static void prepare(Collection<byte[]> classes) throws InterruptedException {
        if (classes.stream().noneMatch((c) -> contains(c, ANY))) return;
        boolean controls = classes.stream().anyMatch((c) -> contains(c, CONTROLS));
        CountDownLatch done = new CountDownLatch(1);
        Runnable first = () -> {
            try {
                // On this thread: on another one it can deadlock with this one.
                if (controls) Class.forName("javafx.scene.control.Control");
            } catch (ClassNotFoundException | LinkageError e) {
                // The project will see.
            } finally {
                done.countDown();
            }
        };
        try {
            Class.forName("javafx.application.Platform").getMethod("startup", Runnable.class).invoke(null, first);
        } catch (ReflectiveOperationException | LinkageError e) {
            return; // There is no page, for example. The project gets the error if it needs JavaFX.
        }
        done.await();
    }

    private static boolean contains(byte[] data, byte[] wanted) {
        for (int i = 0; i <= data.length - wanted.length; i++) {
            if (data[i] == wanted[0] && Arrays.equals(data, i, i + wanted.length, wanted, 0, wanted.length)) return true;
        }
        return false;
    }
}
