package dsp.ocr.common;

import java.util.HashMap;
import java.util.Map;

/** Parses "--name value" command line options of the manager and worker processes. */
public final class Args {
    private final Map<String, String> values = new HashMap<>();

    public Args(String[] argv) {
        for (int i = 0; i < argv.length; i++) {
            if (!argv[i].startsWith("--")) throw new IllegalArgumentException("unexpected argument: " + argv[i]);
            String name = argv[i].substring(2);
            if (i + 1 >= argv.length) throw new IllegalArgumentException("missing value for --" + name);
            values.put(name, argv[++i]);
        }
    }

    public String get(String name, String def) {
        return values.getOrDefault(name, def);
    }

    public String require(String name) {
        String v = values.get(name);
        if (v == null) throw new IllegalArgumentException("missing --" + name);
        return v;
    }

    public boolean has(String name) {
        return values.containsKey(name);
    }
}
