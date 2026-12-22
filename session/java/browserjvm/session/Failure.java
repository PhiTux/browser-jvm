package browserjvm.session;

/** A request that can't be carried out; code tells the host why. */
@SuppressWarnings("serial")
final class Failure extends Exception {
    final String code;

    Failure(String code, String message) {
        super(message, null, false, false);
        this.code = code;
    }

    static Failure badArgument(String message) {
        return new Failure("bad-argument", message);
    }
}
