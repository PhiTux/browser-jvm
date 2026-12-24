// JavaFX programs, one after the other in one JVM, with page.js in the place
// of the page. They say on standard output what happens in them.
//
// usage: javafx_test.js <site dir> <session.jar>
"use strict";

const assert = require("assert/strict");
const { JavaSession, loadNodeRuntime } = require("../web/session.js");
const { Page, until } = require("./page.js");

const [site, jar] = process.argv.slice(2);

const SOURCES = {
  // Without a main method: java runs such a class as well.
  "Haupt.java": `import javafx.application.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.scene.layout.*;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;
import javafx.stage.Stage;

public class Haupt extends Application {
    private final TextField feld = new TextField();
    private final Button knopf = new Button("Los");
    private final ComboBox<String> wahl = new ComboBox<>();

    @Override public void init() { System.out.println("init " + Platform.isFxApplicationThread() + " " + getParameters().getRaw()); }

    @Override public void start(Stage stage) {
        wahl.getItems().addAll("eins", "zwei", "drei");
        wahl.setOnAction(e -> System.out.println("gewählt " + wahl.getValue()));
        feld.textProperty().addListener((o, alt, neu) -> System.out.println("text " + neu + "."));
        knopf.setOnAction(e -> {
            if (feld.getText().equals("frage")) {
                TextInputDialog d = new TextInputDialog();
                d.setTitle("Frage");
                d.setHeaderText(null);
                System.out.println("antwort " + d.showAndWait().orElse("keine"));
            } else if (feld.getText().equals("fehler")) {
                throw new IllegalStateException("Absicht");
            } else if (feld.getText().equals("schleife")) {
                while (true) { }
            } else {
                zeige(new Stage(), "Zwei", new Label("zweites"), Color.BLUE);
            }
        });
        stage.focusedProperty().addListener((o, alt, neu) -> System.out.println("fokus " + neu));
        zeige(stage, "Eins", new VBox(10, feld, knopf, wahl), Color.RED);
        for (Control c : new Control[] {feld, knopf, wahl}) {
            var b = c.localToScene(c.getBoundsInLocal());
            // The frame around the scene is 4 pixels wide, and 28 on top.
            System.out.println("ort " + (int) (b.getCenterX() + 4) + " " + (int) (b.getCenterY() + 28));
        }
    }

    private static void zeige(Stage stage, String titel, Node inhalt, Color farbe) {
        VBox box = new VBox(10, inhalt, new Rectangle(50, 40, farbe));
        stage.setTitle(titel);
        stage.setScene(new Scene(box, 220, 180));
        stage.show();
    }

    @Override public void stop() { System.out.println("stop"); }
}
`,
  "Bewegt.java": `import javafx.animation.*;
import javafx.application.Application;
import javafx.concurrent.Task;
import javafx.event.ActionEvent;
import javafx.fxml.*;
import javafx.scene.*;
import javafx.scene.control.*;
import javafx.scene.image.*;
import javafx.scene.layout.Pane;
import javafx.stage.Stage;
import javafx.util.Duration;

public class Bewegt extends Application {
    @FXML private Label anzeige;
    @FXML private ImageView bild;
    private int ticks;

    @FXML private void initialize() {
        Image image = new Image(Bewegt.class.getResource("bild.png").toExternalForm());
        bild.setImage(image);
        System.out.println("bild " + image.getWidth() + "x" + image.getHeight());
    }

    @FXML private void gedrueckt(ActionEvent e) { anzeige.setText("ja"); System.out.println("gedrückt"); }

    @Override public void start(Stage stage) throws Exception {
        Parent wurzel = FXMLLoader.load(getClass().getResource("ansicht.fxml"));
        Scene scene = new Scene(wurzel, 200, 150);
        scene.getStylesheets().add(getClass().getResource("stil.css").toExternalForm());
        stage.setScene(scene);
        stage.setTitle("Bewegt");
        stage.show();
        Timeline uhr = new Timeline(new KeyFrame(Duration.millis(20), e -> { if (++ticks % 5 == 0) System.out.println("tick " + ticks); }));
        uhr.setCycleCount(Animation.INDEFINITE);
        uhr.play();
        Task<Integer> task = new Task<>() {
            @Override protected Integer call() throws Exception { Thread.sleep(20); return 42; }
        };
        task.setOnSucceeded(e -> System.out.println("aufgabe " + task.getValue()));
        new Thread(task).start();
    }

    public static void main(String[] args) {
        launch(args);
        System.out.println("main fertig");
    }
}
`,
  "Regler.java": `public class Regler extends javafx.scene.control.Slider {
    private final javafx.scene.control.Button knopf = new javafx.scene.control.Button("Los");
    public Regler(double wert) { super(0, 10, wert); }
    public String text() { return knopf.getText() + " " + getValue(); }
}
`,
  "Kaputt.java": `public class Kaputt extends javafx.application.Application {
    @Override public void start(javafx.stage.Stage stage) { throw new RuntimeException("nein"); }
}
`,
  "Beide.java": `import java.awt.Color;
import javafx.application.Platform;
import javafx.embed.swing.*;
import javafx.scene.Scene;
import javafx.scene.layout.StackPane;
import javafx.scene.shape.Rectangle;
import javax.swing.*;

public class Beide {
    public static void main(String[] args) {
        SwingUtilities.invokeLater(() -> {
            JFrame frame = new JFrame("Swing");
            JFXPanel panel = new JFXPanel();
            frame.add(panel);
            frame.setSize(200, 150);
            frame.setVisible(true);
            Platform.runLater(() -> panel.setScene(new Scene(new StackPane(new Rectangle(50, 40, javafx.scene.paint.Color.LIME)))));
        });
    }
}
`,
};

const FILES = {
  "ansicht.fxml": `<?xml version="1.0" encoding="UTF-8"?>
<?import javafx.scene.control.*?>
<?import javafx.scene.image.ImageView?>
<?import javafx.scene.layout.VBox?>
<VBox fx:controller="Bewegt" xmlns:fx="http://javafx.com/fxml">
  <Button text="Drück" onAction="#gedrueckt" prefWidth="200" prefHeight="40"/>
  <Label fx:id="anzeige" text="nein" styleClass="bunt"/>
  <ImageView fx:id="bild"/>
</VBox>
`,
  "stil.css": ".root { -fx-background-color: #00ff00; }\n",
  // 2 by 1 pixels
  "bild.png": Buffer.from("iVBORw0KGgoAAAANSUhEUgAAAAIAAAABCAIAAAB7QOjdAAAADUlEQVR4nGP4zwAE/wEHAAH/4iOeWQAAAABJRU5ErkJggg==", "base64"),
};

(async () => {
  const runtime = loadNodeRuntime(site, { jar });
  const page = new Page();
  let restarts = 0, out = "", errors = "";
  const text = new TextDecoder();
  const session = await JavaSession.start({
    runtime, windows: page, files: FILES, onRestart: () => { restarts++; },
    onOutput: (fd, bytes) => {
      if (fd === 1) out += text.decode(bytes);
      else errors += text.decode(bytes);
    },
  });
  const step = async (name, run) => {
    const start = Date.now();
    out = errors = "";
    try {
      await run();
    } catch (e) {
      console.error(`--- output of "${name}"\n${out}${errors}---`);
      throw e;
    }
    console.log(`ok  ${name} (${Date.now() - start} ms)`);
  };
  const says = (line) => until(JSON.stringify(line), () => out.split("\n").includes(line));
  const start = (name, args = []) => {
    const run = session.invoke(name, "main", [args]);
    run.catch(() => {});
    return run;
  };
  const shown = (title) => until(title, () => page.titled(title));
  let run, w1, places;

  await step("compiles, and knows what can be run", async () => {
    const { success, diagnostics } = await session.compile(SOURCES);
    assert.ok(success, JSON.stringify(diagnostics));
    assert.deepEqual((await session.listClasses()).filter((c) => c.javafx).map((c) => c.name).sort(), ["Bewegt", "Haupt", "Kaputt"]);
  });
  await step("creates controls before any program has started", async () => {
    const { id } = await session.construct("Regler", [4]);
    assert.equal((await session.invoke({ id }, "text", [])).value, "Los 4.0");
    assert.ok((await session.inspect({ id })).fields.some((f) => f.name === "knopf"));
  });
  const open = async () => {
    out = "";
    run = start("Haupt", ["a", "b"]);
    w1 = await shown("Eins");
    await until("a red rectangle", () => page.count(w1, 255, 0, 0) === 2000);
    await until("places", () => (places = [...out.matchAll(/^ort (\d+) (\d+)$/gm)]).length === 3);
    places = places.map((p) => [+p[1], +p[2]]);
  };
  await step("runs an application without a main method", async () => {
    await open();
    assert.ok(out.includes("init false [a, b]\n"));
    await until("active", () => w1.active);
    assert.deepEqual([w1.width, w1.height, w1.kind], [228, 212, 1]);
  });
  await step("types into a text field, umlauts too, and pastes", async () => {
    page.click(w1, ...places[0]);
    page.type(w1, "Grüße €");
    await says("text Grüße €.");
    page.key(w1, 8);
    await says("text Grüße .");
    page.key(w1, 65, 128); // Ctrl+A
    page.key(w1, 88, 128); // Ctrl+X
    await until("cut", () => page.clipboard === "Grüße ");
    page.post({ type: "awt-event", data: [9, 0], text: "frage" });
    page.key(w1, 86, 128); // Ctrl+V
    await says("text frage.");
  });
  await step("answers a dialog that the program waits for", async () => {
    page.click(w1, ...places[1]);
    const dialog = await shown("Frage");
    assert.equal(dialog.kind, 2);
    await until("the dialog has the keyboard", () => dialog.active && dialog.pixels);
    page.type(dialog, "Ada");
    page.key(dialog, 10);
    await says("antwort Ada");
    await until("the window is active again", () => w1.active && !page.titled("Frage"));
  });
  await step("chooses from a list", async () => {
    page.click(w1, ...places[2]);
    const list = await until("the list", () => [...page.windows.values()].find((w) => w.kind === 3 && w.visible && w.pixels));
    assert.ok(w1.active);
    page.key(w1, 40);
    page.key(w1, 40);
    page.key(w1, 10);
    await says("gewählt zwei");
    await until("the list is gone", () => !page.windows.has(list.id) || !list.visible);
  });
  await step("opens a second window, and the page moves the first", async () => {
    page.click(w1, ...places[0]);
    page.key(w1, 65, 128);
    page.type(w1, "x");
    page.click(w1, ...places[1]);
    const w2 = await shown("Zwei");
    await until("a blue rectangle", () => page.count(w2, 0, 0, 255) === 2000);
    await until("the second one is active", () => w2.active && !w1.active);
    page.event(6, w1.id, 10, 20, 328, 232);
    await until("resized", () => w1.width === 328 && page.count(w1, 255, 0, 0) === 2000);
    page.event(5, w2.id);
    await until("closed", () => !page.windows.has(w2.id) && w1.active);
  });
  await step("prints what a handler throws, and goes on", async () => {
    page.click(w1, ...places[0]);
    page.key(w1, 65, 128);
    page.type(w1, "fehler");
    page.click(w1, ...places[1]);
    await until("a stack trace", () => /IllegalStateException: Absicht[^]*Haupt\.java:\d+/.test(errors));
    page.type(w1, "");
  });
  await step("ends when the last window is closed", async () => {
    page.event(5, w1.id);
    await run;
    assert.ok(out.includes("stop\n"));
    assert.equal(page.windows.size, 0);
  });
  await step("runs another one: FXML, a style sheet, an animation, a task", async () => {
    run = start("Bewegt");
    const w = await shown("Bewegt");
    await says("bild 2.0x1.0");
    await says("aufgabe 42");
    await says("tick 10");
    await until("a green background", () => page.count(w, 0, 255, 0) > 5000);
    page.click(w, 100, 48);
    await says("gedrückt");
  });
  await step("stop ends it, animations too", async () => {
    assert.deepEqual(await session.stop(), { restarted: false });
    await assert.rejects(run, { code: "stopped" });
    assert.equal(page.windows.size, 0);
    const before = out;
    await new Promise((resolve) => setTimeout(resolve, 200));
    assert.equal(out, before);
    assert.equal(errors, "");
  });
  await step("says why an application does not start", async () => {
    await assert.rejects(start("Kaputt"), (e) => e.code === "exception" && /Caused by.*nein/.test(e.exception.trace));
    assert.equal(page.windows.size, 0);
  });
  await step("shows JavaFX in a Swing window", async () => {
    await start("Beide");
    const w = await shown("Swing");
    await until("a green rectangle", () => page.count(w, 0, 255, 0) === 2000);
    assert.deepEqual(await session.stop(), { restarted: false });
    assert.equal(page.windows.size, 0);
  });
  await step("compiling closes the windows", async () => {
    await open();
    await assert.rejects(session.compile(SOURCES), { code: "busy" });
    await session.stop();
    assert.ok((await session.compile(SOURCES)).success);
    assert.equal(page.windows.size, 0);
    assert.equal(restarts, 0);
  });
  await step("an endless loop in the event thread restarts the JVM", async () => {
    await open();
    page.click(w1, ...places[0]);
    page.type(w1, "schleife");
    await says("text schleife.");
    page.click(w1, ...places[1]);
    await new Promise((resolve) => setTimeout(resolve, 300));
    assert.deepEqual(await session.stop(), { restarted: true });
    assert.equal(page.windows.size, 0);
    await open();
  });
  session.close();

  await step("without a page JavaFX does not start", async () => {
    const other = await JavaSession.start({ runtime });
    await other.compile(SOURCES);
    for (let i = 0; i < 2; i++) { // the second one does not hang
      await assert.rejects(other.invoke("Haupt", "main", [[]]), (e) => /shows no windows/.test(e.exception.trace));
    }
    other.close();
  });
})().then(() => process.exit(0), (e) => {
  console.error(e);
  process.exit(1);
});
