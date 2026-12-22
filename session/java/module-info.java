/** The long-lived JVM side of web/session.js: compiles a project and gives access to its objects. */
module browserjvm.session {
    requires java.compiler;
    requires java.desktop;
    requires jdk.compiler;
}
