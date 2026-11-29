package dev.stratadb.client;

import dev.stratadb.storage.InMemoryKeyValueStore;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

public final class StrataDbCli {
    private static final String HELP = "PUT key value | PUTTTL key milliseconds value | GET key | DELETE key"
            + " | PING | STATS | HELP | EXIT";
    private final InMemoryKeyValueStore store;
    private final StrataClient client;

    StrataDbCli() {
        store = new InMemoryKeyValueStore();
        client = null;
    }

    private StrataDbCli(StrataClient client) {
        this.client = client;
        store = null;
    }

    public static void main(String[] args) throws IOException {
        var input = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        var output = new PrintWriter(System.out, true, StandardCharsets.UTF_8);
        if (args.length == 0 || (args.length == 1 && args[0].equals("--memory"))) {
            new StrataDbCli().run(input, output);
            return;
        }
        if (args.length != 4 || !args[0].equals("--host") || !args[2].equals("--port")) {
            System.err.println("Usage: stratadb [--memory | --host HOST --port PORT]");
            System.exit(2);
        }
        try (var client = StrataClient.connect(args[1], Integer.parseInt(args[3]))) {
            new StrataDbCli(client).run(input, output);
        }
    }

    void run(BufferedReader input, PrintWriter output) throws IOException {
        String line;
        while ((line = input.readLine()) != null) {
            if (line.isBlank()) {
                continue;
            }

            try {
                if (!execute(line.strip(), output)) {
                    return;
                }
            } catch (IOException | IllegalArgumentException failure) {
                output.println("ERROR " + failure.getMessage());
            }
        }
    }

    private boolean execute(String line, PrintWriter output) throws IOException {
        String[] parts = line.split("\\s+", 3);
        switch (parts[0].toUpperCase(Locale.ROOT)) {
            case "PUT" -> {
                if (parts.length == 3) {
                    if (store != null) {
                        store.put(parts[1], parts[2]);
                    } else {
                        client.put(parts[1], parts[2]);
                    }
                    output.println("OK");
                } else {
                    output.println("ERROR Usage: PUT key value");
                }
            }
            case "PUTTTL" -> {
                String[] fields = line.split("\\s+", 4);
                if (fields.length != 4) {
                    output.println("ERROR Usage: PUTTTL key milliseconds value");
                } else if (client == null) {
                    output.println("ERROR PUTTTL requires a server connection");
                } else {
                    client.put(fields[1], fields[3], Long.parseLong(fields[2]));
                    output.println("OK");
                }
            }
            case "GET" -> {
                if (parts.length == 2) {
                    var value = store != null ? store.get(parts[1]) : client.get(parts[1]);
                    output.println(value.map(text -> "VALUE " + text).orElse("NOT_FOUND"));
                } else {
                    output.println("ERROR Usage: GET key");
                }
            }
            case "DELETE" -> {
                if (parts.length == 2) {
                    boolean deleted = store != null ? store.delete(parts[1]) : client.delete(parts[1]);
                    output.println(deleted ? "OK" : "NOT_FOUND");
                } else {
                    output.println("ERROR Usage: DELETE key");
                }
            }
            case "PING" -> output.println(parts.length != 1 ? "ERROR Usage: PING"
                    : client == null ? "PONG" : client.ping());
            case "STATS" -> output.println(parts.length != 1 ? "ERROR Usage: STATS"
                    : client == null ? "ERROR STATS requires a server connection" : client.stats());
            case "HELP" -> output.println(HELP);
            case "EXIT" -> {
                if (parts.length == 1) {
                    return false;
                }
                output.println("ERROR Usage: EXIT");
            }
            default -> output.println("ERROR Unknown command. Type HELP for usage.");
        }
        return true;
    }
}
