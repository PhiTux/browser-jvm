package browserjvm.session;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.Map;

/**
 * Loads the project's classes from memory, and its libraries and resources
 * from files. Its parent is the platform loader, so the project does not
 * see this program. Each compilation gets a new one.
 */
final class ProjectLoader extends URLClassLoader {
    /** Binary name to class file. */
    final Map<String, byte[]> classes;

    ProjectLoader(Map<String, byte[]> classes, List<File> path) {
        super(urls(path), ClassLoader.getPlatformClassLoader());
        this.classes = classes;
    }

    private static URL[] urls(List<File> path) {
        URL[] urls = new URL[path.size()];
        try {
            for (int i = 0; i < urls.length; i++) urls[i] = path.get(i).toURI().toURL();
        } catch (MalformedURLException e) {
            throw new IllegalArgumentException(e);
        }
        return urls;
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
        byte[] bytes = classes.get(name);
        return bytes == null ? super.findClass(name) : defineClass(name, bytes, 0, bytes.length);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
        if (name.endsWith(".class")) {
            byte[] bytes = classes.get(name.substring(0, name.length() - 6).replace('/', '.'));
            if (bytes != null) return new ByteArrayInputStream(bytes);
        }
        return super.getResourceAsStream(name);
    }
}
