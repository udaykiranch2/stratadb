package dev.stratadb.client;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.PrintWriter;
import java.io.StringReader;
import java.io.StringWriter;
import java.util.List;
import org.junit.jupiter.api.Test;

class StrataDbCliTest {
    @Test
    void handlesCommandsAndKeepsRunningAfterInvalidInput() throws IOException {
        var input = new BufferedReader(new StringReader("""
                PUT item two words
                GET item extra
                get item
                DELETE item
                GET item
                EXIT
                GET item
                """));
        var output = new StringWriter();

        new StrataDbCli().run(input, new PrintWriter(output));

        assertEquals(List.of("OK", "ERROR Usage: GET key", "VALUE two words", "OK", "NOT_FOUND"),
                output.toString().lines().toList());
    }
}
