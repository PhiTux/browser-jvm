# Projektplan: Java-Runtime für eine BlueJ-artige IDE im Browser

Fork von `uhvesta/browser-jvm` (Stand beim Fork: `f04b2d4`). Diese Datei hält Ziel,
Entscheidungen und Etappen fest, damit jede neue Sitzung daran anknüpfen kann.
Bei Fortschritt den Abschnitt „Stand“ aktualisieren.

## Ziel

Langfristig: BlueJ im Browser, mit Nutzerverwaltung und Klassen wie in Schoco.
Java wird vollständig im Browser kompiliert und ausgeführt, auch mit GUI-Fenstern.

Zwei getrennte Produkte:

1. **Runtime (dieses Repo):** OpenJDK in WebAssembly mit einer JavaScript-Schnittstelle.
   Kennt weder Nutzer noch Klassen noch das BlueJ-Dateiformat.
2. **IDE (eigenes Repo, später):** auf Basis von `PhiTux/schoco` (Vue, FastAPI, Gitea).
   Editor, Klassendiagramm, Objektleiste, Nutzer, Aufgaben, BlueJ-Import/-Export.

## Feste Vorgaben

- Alles Open Source und auf GitHub. CheerpJ scheidet deshalb aus.
- BlueJ-Projekte müssen importierbar sein.
- Die Entwicklung übernimmt die KI, der Projektinhaber testet und entscheidet.
- Die Runtime bleibt unter GPLv2 mit Classpath Exception (wie OpenJDK).
- Swing zuerst, JavaFX danach (Etappe 5, vom Projektinhaber gewünscht).

## Ausgangslage

- OpenJDK 27, HotSpot Zero (reiner Interpreter), wasm32, Emscripten, Bazel.
- `javac`, `java`, `jshell` laufen laut Projekt im Browser und unter Node.
- Jeder Befehl startet eine neue JVM (`web/jvm-host.js`, `web/runner.js`).
- `java.desktop` fehlte beim Fork im Laufzeit-Image (seit Etappe 3 enthalten).
- Threads sind Web Worker. Die Seite braucht COOP/COEP-Header.
- Speicher: 256 MB Start, höchstens 4 GB.

## Vorlage für GUI und JIT

`totisai/totis-jdk21u-wasm` (geprüfter Stand: `167fe61`), OpenJDK 21, ebenfalls GPLv2.
Nur gelesen, nicht gebaut. Messwerte dort sind Angaben des Projekts.

| Thema | Ort im totis-Repo | Umfang |
|---|---|---|
| JIT | `src/hotspot/share/interpreter/wasm/` | knapp 3.900 Zeilen |
| JIT-Einstieg | `bytecodeInterpreter.cpp`, `case method_entry`; `javaThread.{hpp,cpp}` | |
| AWT-Klassen | `src/java.desktop/emscripten/classes/sun/awt/` | rund 700 Zeilen |
| AWT nativ | `wasm-jvm/native/awt/` | rund 300 Zeilen |
| Canvas | `wasm-jvm/framework/screen.js` | rund 300 Zeilen |
| JIT-Tests | `wasm-jvm/jit/bench/*Diff.java` | |
| Dauerhafte JVM | `wasm-jvm/framework/kernel/ReplServer.java` | |

Nicht übernehmen: totis mischt `java.desktop`-Klassen aus einem macOS-JDK mit eigenen
Patches. Hier soll `java.desktop` regulär aus dem OpenJDK-27-Quelltext gebaut werden.
Bei übernommenem Code Herkunft und Copyright-Hinweise erhalten.

## Etappen

### 1. Unveränderten Stand bauen
- `scripts/bazel build //:pages` und `scripts/bazel test //tests/...`
- Messen und unten eintragen: Downloadgröße, JVM-Start, `javac` für eine kleine Klasse,
  Speicherbedarf, jeweils in Chrome und Firefox, möglichst auch Safari/iPad.
- **Fertig, wenn:** „Hello World“ im Browser kompiliert und läuft.

### 2. Dauerhafte JVM mit Objektzugriff
- Eine JVM bleibt aktiv und nimmt Aufträge von JavaScript an.
- Schnittstelle (Entwurf): `compile`, `listClasses`, `describeClass`, `construct`,
  `invoke`, `inspect`, `release`, `reset`, `stop`.
- Objekte liegen in der JVM, JavaScript bekommt nur IDs.
- Neuer ClassLoader nach jedem Kompilieren. Alte Objekte werden dabei verworfen.
- Endlosschleifen: Nutzercode läuft in eigenem Thread; hilft nichts anderes,
  wird die JVM beendet und neu gestartet.
- **Fertig, wenn:** Objekt erzeugen, Methode mit Parametern aufrufen, private Felder
  anzeigen, Compilerfehler mit Zeilennummer erhalten und Endlosschleife abbrechen.

### 3. Swing-Fenster
- `java.desktop` samt nativen Bibliotheken bauen und ins Image aufnehmen.
- AWT-Toolkit mit Fenster-Peers, Schriften, Canvas-Ausgabe, Maus und Tastatur.
- **Fertig, wenn:** JFrame mit JButton und JTextField bedienbar ist, zwei Fenster
  gleichzeitig offen sein können und `JOptionPane` sowie `paintComponent` funktionieren.

### 4. JIT
- Geplant war, den JIT aus totis auf JDK 27 zu portieren. Entschieden wurde ein eigener,
  der auf den Frames des Interpreters arbeitet (Gründe unter „Stand“).
- Zuschaltbar halten, der Interpreter bleibt Rückfallebene.
- Vergleichstests JIT gegen Interpreter übernehmen.
- **Fertig, wenn:** alle Vergleichstests bestehen und `javac` sowie Swing messbar
  schneller sind als in Etappe 3.

### 5. JavaFX
- OpenJFX regulär aus dem Quelltext bauen, mit eigener Plattform für Fenster und Schriften.
- Ohne WebView, Medien, 3D und Drucken.
- **Fertig, wenn:** JavaFX-Programme mit Steuerelementen, FXML, CSS, Dialogen und Animation
  in einer Session mehrmals nacheinander laufen und sich mit `stop` beenden lassen.

## Später (noch nicht begonnen)

- **Speicher auf iPads:** Auf einem iPad bricht die Testseite nach mehrmaligem Neuladen mit
  „jvm crashed: out of memory“ ab (vom Projektinhaber gemeldet). iPads sind erwünscht, aber
  kein Muss. Noch ungeprüfte Ansätze: JVM und Worker beim Verlassen der Seite beenden
  (`pagehide`), `INITIAL_MEMORY` und `MAXIMUM_MEMORY` senken, kleinerer Thread-Pool.
- **Time-Travel-Debugger:** Der Prototyp steht, siehe „Stand“. Danach die Schnittstelle
  festlegen, dann die Oberfläche in `PhiTux/brownie-ide` (erledigt). Der Code von Fenstern (Klicks,
  JavaFX) wird nicht aufgezeichnet (vom Projektinhaber entschieden).

## Anforderungen der IDE (gehören nicht in dieses Repo)

- Import und Export von BlueJ-Projekten als ZIP. `package.bluej` enthält unter anderem
  die Positionen im Klassendiagramm und muss beim Export erhalten bleiben.
- JARs mit reinem Bytecode zulassen. Bei `.dll`, `.so`, `.dylib`, `.jnilib` warnen.
- JUnit-Tests laufen nur im Browser, verschleiert. Der Server führt keinen Schülercode aus.
  Nachprüfen kann die Lehrkraft im eigenen Browser. Neue Tests mit JUnit 6 (noch nicht in
  der Runtime ausprobiert), alte JUnit-4-Tests möglichst weiter unterstützen.
- Zunächst ohne: Debugger mit Haltepunkten, Stride-Klassen. Time-Travel-Debugger: siehe „Später“.

## Bekannte Grenzen

- Keine direkten Netzwerkverbindungen (`Socket`, Datenbanktreiber wie MySQL).
- Keine weiteren Prozesse, keine nativen Bibliotheken.
- Dateisystem nur virtuell.

## Offene Fragen

- Welche Geräte und Browser nutzen die Schüler? (iPads: siehe „Später“)
- Welche Bibliotheken werden im Unterricht benutzt? (Antwort bisher: beliebige)
- Welche Java-Version sollen Schülerprogramme höchstens verwenden dürfen?

## Arbeitsweise

- `main` bleibt lauffähig. Getestete Änderungen gehen direkt auf `main`, ohne Pull Request
  (vom Projektinhaber erlaubt). Vorher `origin/main` holen, nie mit Force pushen.
- Jeder Push auf `main` startet den Build in Actions neu und bricht einen laufenden ab.
- Schnelle Iteration am Port: `port/build.sh` direkt mit dauerhaftem Build-Verzeichnis
  aufrufen, siehe `docs/building.md`.
- Nur als erledigt melden, was tatsächlich ausgeführt wurde.
- Patches unter `third_party/openjdk/patches` brauchen vor jeder Datei eine Zeile
  `diff --git a/… b/…`. Ohne sie scheitert Bazel, auch wenn `patch` sie annimmt. Der erste
  Actions-Build von Etappe 4 brach deshalb ab.

## Stand

- [x] Etappe 1: Der GitHub-Actions-Build lief in 43 Minuten durch. Java lässt sich im
  Playground kompilieren und ausführen (vom Projektinhaber geprüft).
  - Messwerte auf echten Geräten fehlen noch: Chrome, Firefox, möglichst Safari/iPad,
    dazu der Speicherbedarf.
  - Download: `jdk.bundle.gz` 18,1 MB, `java.wasm` 4,9 MB, `java.js` 0,2 MB.
  - Anhaltspunkt, einmal gemessen in Chromium 159 headless im Cloud-Container (4 Kerne):
    `java -version` 0,9 s, `javac` für eine kleine Klasse 3,4 s, `java` damit 0,3 s.
- [x] Etappe 2: Der vollständige Build lief in Actions durch, die Testseite wurde vom
  Projektinhaber geprüft.
  - Schnittstelle: `web/session.js`, beschrieben in `docs/session.md`. JVM-Seite:
    `session/java`. Testseite: `/playground/session.html`.
  - Firefox und Safari wurden noch nicht ausgeführt.
- [x] Etappe 3: Der vollständige Build samt Tests lief in Actions in 26 Minuten durch, die
  veröffentlichte Seite wurde vom Projektinhaber geprüft.
  - Aufbau und Grenzen: `docs/windows.md`. Zum Ausprobieren: Beispiel „Fenster (Swing)“
    auf `/playground/session.html`.
  - Grundlage ist OpenJDKs eigenes LWAWT (`port/awt/install.py`), nicht der Code aus totis.
  - Mit einem hier gebauten Wasm-JDK ausgeführt: alle Punkte unter „Fertig, wenn“ in
    Chromium, dazu `tests/windows_test.js`, `session_test.js` und `smoke_test.js` unter Node.
  - Dabei behoben: Eine Schleife ohne Methodenaufruf in einem Nebenthread hielt bei der
    nächsten Garbage Collection die ganze JVM an (Patch 0002, `DO_BACKEDGE_CHECKS`).
    Enge Schleifen laufen dadurch etwa ein Drittel langsamer, `javac` nicht messbar.
  - Download: `jdk.bundle.gz` 25,0 MB (vorher 18,1), `java.wasm` 7,5 MB (vorher 4,9).
  - Chromium im Container: erstes Fenster 0,7 s, zweites 0,07 s, `JOptionPane` 0,1 s.
    Das Swing-Beispiel zu übersetzen dauert beim ersten Mal 6 bis 7 s.
  - Vom Projektinhaber in Firefox auf Android geprüft. Nicht bestätigt: Firefox auf dem
    Desktop, Safari/iPad.
- [x] Etappe 4: Der vollständige Build samt Tests lief in Actions in 35 Minuten durch, die
  veröffentlichte Seite wurde vom Projektinhaber geprüft.
  - Kein Port aus totis, sondern ein eigener Übersetzer (`port/jit`, Patch 0005, beschrieben
    in `docs/jit.md`). Gründe: Der von totis lässt alle Klassen unter `java/`, `jdk/` und
    `sun/` aus, verliert Zeilennummern und bemerkt nicht, wenn Klassen entladen werden.
  - Abschaltbar mit `-XX:-UseWasmJIT`, in der Session über `jvmOptions`.
  - Dazu: Native Methoden werden direkt statt über JavaScript aufgerufen. Davon profitiert
    auch der Interpreter.
  - Vergleichstests bestanden: `tests/jit_test.js` und alle 53 Programme aus totis
    (nicht ins Repo übernommen). `javac` erzeugt mit und ohne JIT dieselben Klassen.
    Die Tests zu Fenstern, Session und Hello laufen mit JIT durch.
  - Messwerte im Cloud-Container, Etappe 3 → jetzt. Chromium: `javac` für eine kleine Klasse
    3,3–3,9 → 1,8–2,3 s, Swing-Beispiel übersetzen 6,2–7,1 → 2,4 s, `java` und JVM-Start
    unverändert. Node, ohne → mit JIT: Swing-Fenster neu zeichnen 36 → 12 ms, erneut
    übersetzen in einer Session 2,4 → 0,6 s, enge Schleife 1.800 → 60 ms.
  - Download: `java.wasm` 7,6 MB (vorher 7,5), `jdk.bundle.gz` unverändert.
  - Grenze: 12.000 übersetzte Methoden und Schleifen je JVM, danach nur noch interpretiert.
  - Nicht bestätigt: mit welchem Browser der Projektinhaber geprüft hat, Safari/iPad.
- [x] Vorschläge beim Tippen für die IDE: `complete` und `parameters` in `web/session.js`,
  JVM-Seite in `Completer.java`, beschrieben in `docs/session.md`. Veröffentlicht und in
  `PhiTux/brownie-ide` in Gebrauch.
  - Läuft über `javac` in derselben JVM auf einem eigenen Thread, auch während ein Programm läuft.
  - Unter Node: erste Anfrage 1,8 s, danach meist 50 bis 100 ms.
- [ ] Etappe 5: JavaFX 27 aus OpenJFX (`27-ga`), beschrieben in `docs/windows.md`.
  - Bau: `port/javafx/build.sh`, Ziel `//:javafx`. Der native Teil wird in `java.wasm` gelinkt.
  - `tests/javafx_test.js` und alle übrigen Tests bestehen mit einem hier gebauten Wasm-JDK
    unter Node. In Chromium zusätzlich geprüft: Menüs, Tabellen, Diagramme, Effekte, Dateidialog,
    Ziehen und Ablegen, durchsichtige Fenster, Swing in JavaFX und umgekehrt.
  - Download: `jdk.bundle.gz` 28,8 MB (vorher 25,0), `java.wasm` 7,7 MB (vorher 7,6).
  - Chromium im Container: erstes Fenster nach dem Start der JVM rund 2 s, bei vielen
    verschiedenen Steuerelementen 5 s, danach 0,1 bis 1 s. Ein Canvas mit 60 bewegten Kreisen
    läuft mit 60 Bildern je Sekunde.
  - Grenzen: siehe `docs/windows.md`, dazu keine verbundenen arabischen Schriftzeichen.
  - Der vollständige Bazel-Build samt Tests lief im Cloud-Container in 31 Minuten durch, mit
    `autoconf`, `make` und `m4` aus Ubuntu statt von ftp.gnu.org.
  - In Actions lief er in 27 Minuten durch, die Seite ist veröffentlicht. Vom Projektinhaber
    noch nicht geprüft.
  - Vom Projektinhaber gefunden und behoben: Wer ein Objekt mit Steuerelementen erzeugte, bevor
    ein Programm lief, machte diese Klassen bis zum Neustart der JVM unbrauchbar. Die Session
    startet JavaFX jetzt vor dem Code eines Projekts, das es benutzt (`JavaFX.java`).
  - Firefox und Safari/iPad nicht geprüft.
- [x] Tempo und Speicher, Anlass war ein Bildbearbeitungsprojekt des Projektinhabers (JavaFX,
  ein `Color`-Objekt je Pixel). Beschrieben in `docs/jit.md`, dazu Patch 0006.
  - Der JIT bettet kleine Methoden ein und legt kurze Arrays selbst an. JNI-Feldzugriffe und
    geordnete Lesezugriffe kommen ohne volle Speicherbarrieren aus. Der Heap wird aufgeräumt,
    bevor er wächst.
  - Messwerte im Cloud-Container, vorher → jetzt. Node, Bild 1000×667: Drehen 1,0 → 0,7 s,
    Weichzeichnen 2,9 → 0,8 s. Projekt erneut übersetzen 2,4 → 1,5 s. Chromium,
    fortlaufend Bilder bearbeiten: im Mittel 1,4 → 0,55 s je Schritt. Der Tab stieg vorher in
    vier Minuten auf 1,5 GB, jetzt bleibt er ab etwa 30 s bei 1,1 GB (96 s lang gemessen).
  - Der vom Projektinhaber gemeldete Absturz des ganzen Tabs ließ sich nicht nachstellen.
    Vermutet wird der Speicher.
- [x] Klassendateien im Projektordner, Anlass war ein Projekt, das seine Klassen selbst im Ordner
  sucht. Beschrieben in `docs/session.md`, umgesetzt in `web/session.js`.
  - `compile` legt sie dort ab wie BlueJ, `readFiles` lässt sie weg. Mit `loadClasses` geladene
    Klassen (Tests) kommen nicht in den Ordner.
  - Mit dem Projekt in Chromium geprüft. 68 Klassen zu übersetzen dauert nicht messbar länger.
- [x] Methodenaufrufe und tiefe Rekursion, Anlass war der Sortiervergleich des Projektinhabers.
  Beschrieben in `docs/jit.md`, Patch 0005.
  - Übersetzte Methoden rufen einander direkt auf, auch über Interfaces und in Lambdas. Eine
    lange Schleife wechselt nach kurzer Zeit in den schnelleren Code des Browsers.
  - Messwerte in Chromium im Cloud-Container, vorher → jetzt, bester von mehreren Läufen:
    Bubblesort (5.000) 19 → 17 ms, erster Lauf 62 → 33 ms. Quicksort (1 Mio.) 139 → 111 ms,
    Mergesort (1 Mio.) 184 → 168 ms. Listen und Maps 231 → 86 ms, Streams 78 → 46 ms, viele
    kleine Objektmethoden 42 → 19 ms. Natives Java dort: 13, 87, 102, 29, 1, 2 ms.
  - Dabei behoben: Endlose oder tiefe Rekursion (ab etwa 1.000 Aufrufen) beendete in Chromium die
    ganze JVM, weil ein Worker nur 500 KB Stack hat. Jetzt kommt ein `StackOverflowError`.
    Grenze: je nach Methode rund 600 bis 1.700 Aufrufe tief, in BlueJ sind es viel mehr.
  - Firefox und Safari/iPad nicht geprüft.
- [ ] Time-Travel-Debugger, Prototyp: `record`, `recording` und `recordedStep` in
  `web/session.js`, JVM-Seite in `Instrumenter.java` und `Recorder.java`, beschrieben in
  `docs/session.md`. Zum Ausprobieren: „Aufzeichnen“ auf `/playground/session.html`.
  - Vorbild ist python.it-for-kids.org, auch bei der Grenze von 10.000 Schritten. Danach läuft
    das Programm ohne Aufzeichnung weiter. Ausgeschaltet bleiben die Klassen unverändert.
  - Chromium im Cloud-Container, ohne → mit Aufzeichnung: Bubblesort mit 20 Zahlen (1.228 Schritte)
    2 → 11 ms, mit 1.000 Zahlen (Ende nach 10.000 Schritten) 6 → 230 ms, Suchbaum mit 200
    Knoten 3 → 680 ms. Einen Schritt abzurufen dauert 1 bis 7 ms.
  - Speicher auf dem Java-Heap: höchstens 1,4 MB in diesen Beispielen (mit nativem Java gemessen).
  - `stop` beendet aufgezeichneten Code an der nächsten Zeile. Eine Endlosschleife kostet so weder
    die JVM noch die Aufzeichnung.
  - Grenze: Nur der Thread des Aufrufs wird aufgezeichnet, also weder Klicks noch JavaFX.
  - Den Prototyp hat der Projektinhaber geprüft. Die Oberfläche ist in `PhiTux/brownie-ide` eingebaut
    (Käfer-Knopf), ihre Tests bestehen in Chromium und Firefox 155. Vom Projektinhaber noch nicht geprüft.
- **Firefox 162 hängt manchmal beim Start der JVM** (Paket aus conda-forge, headless, im Cloud-Container: etwa jeder
  vierte Start). `new Worker` in einem Worker kehrt nicht zurück. Das passiert auch auf einer Seite ohne Java,
  die acht Worker aus einem Worker startet. Firefox 155 ist nicht betroffen. Auf echten Geräten ungeprüft.
