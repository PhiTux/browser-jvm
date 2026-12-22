// What session.complete and session.parameters have to find, for
// session_test.js. "|" is the cursor. has and not: names of items.
"use strict";

const LAMPE = `/** Eine Lampe. */
public class Lampe {
    private boolean an;
    public static final int WATT = 60;
    public Lampe() { }
    public Lampe(String farbe, boolean an) { this.an = an; }
    /** Schaltet sie an oder aus. */
    public void schalte(boolean neu) { an = neu; }
    public String gibFarbe() { return "rot"; }
    public static Lampe neue() { return new Lampe(); }
}
`;
const OTHERS = {
  "Lampe.java": LAMPE,
  "Farbe.java": "public enum Farbe { ROT, GELB }",
  "Leuchte.java": "public class Leuchte extends Lampe { protected int hell; }",
  "form/Kreis.java": "package form; public class Kreis { public double radius; }",
};
const inMethod = (code, more = "") => `import java.util.*;
public class Ampel {
    private Lampe lampe = new Lampe();
    private Farbe farbe;
    private List<Lampe> liste = new ArrayList<>();
    static int anzahl;
    void anders() { int nichtHier = 1; }
    static void statisch(int zahl) { ${more} }
    void test(String wort) {
        int davor = 1;
        ${code}
        int danach = 2;
    }
}
`;

const complete = {
  "after a dot": { code: inMethod("lampe.|"), context: "member", has: ["schalte", "gibFarbe", "toString"], not: ["an", "WATT", "neue", "Lampe"] },
  "in the middle of a word": { code: inMethod("lampe.gib|Fa;"), has: ["gibFarbe"] },
  "own private members": { code: inMethod("this.|"), has: ["lampe", "test"], not: ["anzahl"] },
  "a missing semicolon before": { code: inMethod("int q = 1\n lampe.|"), has: ["schalte"] },
  "wrong types before": { code: inMethod('int q = "x"; Foo y = new Foo(); lampe.|'), has: ["schalte"] },
  "a missing parenthesis": { code: inMethod("if (lampe.|"), has: ["schalte"] },
  "in an argument": { code: inMethod("System.out.println(lampe.|)"), has: ["gibFarbe"] },
  "in an argument, not closed": { code: inMethod("System.out.println(lampe.|"), has: ["gibFarbe"] },
  "the end missing": { code: "public class A { Lampe l; void f() { l.|", has: ["schalte"] },
  "a class with static members": { code: inMethod("Lampe.|"), has: ["WATT", "neue", "class"], not: ["schalte"] },
  "a class of the JDK": { code: inMethod("Math.|"), has: ["max", "PI"] },
  "a string": { code: inMethod("wort.|"), has: ["length", "substring", "equals"] },
  "a call before the dot": { code: inMethod("liste.get(0).gibFarbe().|"), has: ["length"] },
  "a generic element": { code: inMethod("liste.get(0).|"), has: ["schalte"] },
  "an array": { code: inMethod("int[] a = {1}; a.|"), has: ["length"] },
  "a local variable, inherited": { code: inMethod("Leuchte l = new Leuchte(); l.|"), has: ["hell", "schalte"] },
  "var": { code: inMethod("var l = new Lampe(); l.|"), has: ["schalte"] },
  "a lambda": { code: inMethod("liste.forEach(l -> l.|)"), has: ["schalte"] },
  "a lambda with a block": { code: inMethod("liste.forEach(l -> { l.| });"), has: ["schalte"] },
  "the variable of a loop": { code: inMethod("for (Lampe l : liste) { l.| }"), has: ["schalte"] },
  "an anonymous class": { code: inMethod("Runnable r = new Runnable() { public void run() { lampe.| } };"), has: ["schalte"] },
  "after super": { code: "public class A extends Lampe { void f() { super.| } }", has: ["schalte"], not: ["WATT"] },
  "a word": { code: inMethod("da|"), context: "expression", has: ["davor"], not: ["danach", "wort", "zahl"] },
  "an empty line": { code: inMethod("|"), context: "expression", has: ["davor", "wort", "lampe", "anzahl", "test", "Lampe", "Farbe"], not: ["danach", "nichtHier", "zahl"] },
  "before an assignment": { code: inMethod("|\n        davor = 3;"), context: "expression", has: ["davor", "test"] },
  "in a static method": { code: inMethod("", "|"), context: "expression", has: ["zahl", "anzahl", "statisch"], not: ["lampe", "test"] },
  "after return": { code: "public class A { int x; int f() { return | } }", has: ["x"] },
  "after new": { code: inMethod("Lampe l = new |"), context: "new", has: ["Lampe"], not: ["davor", "test"] },
  "the type of a field": { code: "public class A { private La| x; }", context: "body", has: ["Lampe"], not: ["toString"] },
  "the type of a parameter": { code: "public class A { void f(La| x) { } }", context: "type", has: ["Lampe"] },
  "in a class": { code: "public class A { pr| }", context: "body", not: ["toString"] },
  "after extends": { code: "public class A extends | { }", context: "type", has: ["Lampe"] },
  "a constant to switch to": { code: inMethod("switch (farbe) { case |: break; }"), context: "member", has: ["ROT", "GELB"], not: ["davor"] },
  "an enum": { code: inMethod("farbe = Farbe.|"), has: ["ROT", "values"] },
  "a method reference": { code: inMethod("liste.forEach(Lampe::|);"), has: ["gibFarbe"] },
  "an import": { code: "import java.util.|\npublic class A { }", context: "member", has: ["ArrayList", "Scanner"] },
  "a package of the project": { code: "import form.|;\npublic class A { }", has: ["Kreis"] },
};

const parameters = {
  "a call": { code: inMethod("lampe.schalte(|)"), active: 0, signatures: ["schalte(boolean neu)"] },
  "a call that is not closed": { code: inMethod("lampe.schalte(|"), active: 0, signatures: ["schalte(boolean neu)"] },
  "the second argument": { code: inMethod('new Lampe("a, (b", |)'), active: 1, signatures: ["Lampe()", "Lampe(String farbe, boolean an)"] },
  "an own method": { code: inMethod("test(wo|)"), active: 0, signatures: ["test(String wort)"] },
  "within another": { code: inMethod("test(lampe.schalte(true|), 2);"), active: 0, signatures: ["schalte(boolean neu)"] },
  "after it": { code: inMethod("test(lampe.gibFarbe(), |);"), active: 1, signatures: ["test(String wort)"] },
  "none": { code: inMethod("int a = 3 + |"), none: true },
  "of a method being declared": { code: "public class A { void f(int a, |) { } }", none: true },
};

module.exports = { OTHERS, complete, parameters };
