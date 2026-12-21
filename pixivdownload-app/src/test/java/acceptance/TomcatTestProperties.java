package acceptance;

import org.springframework.boot.web.server.WebServer;

/** Embedded Tomcat writes absolute paths into JVM properties, even when its server is destroyed. */
public final class TomcatTestProperties implements AutoCloseable {
    private final String home = System.getProperty("catalina.home");
    private final String base = System.getProperty("catalina.base");

    public static void shutdown(WebServer server) {
        try {
            server.stop();
        } finally {
            server.destroy();
        }
    }

    @Override
    public void close() {
        restore("catalina.home", home);
        restore("catalina.base", base);
    }

    private static void restore(String name, String value) {
        if (value == null) System.clearProperty(name);
        else System.setProperty(name, value);
    }
}
