import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Properties;

/** Read each UTF-8 fixture with Properties.load(Reader) and emit one JSON result per input. */
public final class PropertiesOracle {

    public static void main(String[] args) throws IOException {
        System.setOut(new java.io.PrintStream(
                new java.io.FileOutputStream(java.io.FileDescriptor.out),
                true,
                StandardCharsets.UTF_8));
        for (String input : args) {
            load(Base64.getDecoder().decode(input));
        }
    }

    private static void load(byte[] input) throws IOException {
        Properties properties = new Properties();
        try (var reader = new InputStreamReader(new ByteArrayInputStream(input), StandardCharsets.UTF_8)) {
            properties.load(reader);
            StringBuilder out = new StringBuilder("{\"entries\": [");
            boolean first = true;
            for (String key : properties.stringPropertyNames()) {
                if (!first) {
                    out.append(", ");
                }
                first = false;
                out.append('[').append(json(key)).append(", ").append(json(properties.getProperty(key))).append(']');
            }
            out.append("], \"error\": null}");
            System.out.println(out);
        } catch (IllegalArgumentException e) {
            String message = e.getClass().getSimpleName();
            System.out.println("{\"entries\": [], \"error\": " + json(message) + "}");
        }
    }

    private static String json(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\f' -> out.append("\\f");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }
}
