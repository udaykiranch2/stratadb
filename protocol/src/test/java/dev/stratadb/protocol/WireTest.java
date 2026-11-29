package dev.stratadb.protocol;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.InputStream;
import java.net.ProtocolException;
import java.nio.ByteBuffer;

import org.junit.jupiter.api.Test;

import static dev.stratadb.protocol.Wire.*;
import static org.junit.jupiter.api.Assertions.*;

class WireTest {
    @Test
    void roundTripsMaximumValueAndMultipleFramesAcrossShortReads() throws Exception {
        var output = new ByteArrayOutputStream();
        var put = new Request(72, Op.PUT, "水".repeat(341), "v".repeat(MAX_VALUE_BYTES), 21);
        var get = new Request(73, Op.GET, "other", null, 0);
        writeRequest(output, put);
        writeRequest(output, get);
        var source = new ByteArrayInputStream(output.toByteArray());
        var input = new InputStream() {
            @Override public int read() { return source.read(); }
            @Override public int read(byte[] bytes, int offset, int size) {
                return source.read(bytes, offset, Math.min(size, 7));
            }
        };
        assertEquals(put, readRequest(input));
        assertEquals(get, readRequest(input));
        assertNull(readRequest(input));
    }

    @Test
    void rejectsInvalidLengthsTruncationAndInvalidUtf8() throws Exception {
        var huge = ByteBuffer.allocate(4).putInt(Integer.MAX_VALUE).array();
        assertThrows(ProtocolException.class, () -> readRequest(new ByteArrayInputStream(huge)));
        byte[] partial = {0, 0, 0, 17, 1, 2};
        assertThrows(EOFException.class, () -> readRequest(new ByteArrayInputStream(partial)));
        var invalidUtf8 = ByteBuffer.allocate(19).putInt(15).put((byte) 1).put((byte) 2).putLong(318)
                .putInt(1).put((byte) 0xff).array();
        assertEquals(318, assertThrows(InvalidRequest.class,
                () -> readRequest(new ByteArrayInputStream(invalidUtf8))).requestId());
        var response = new Response(73, Status.OK, "");
        var output = new ByteArrayOutputStream();
        writeResponse(output, response);
        assertEquals(response, readResponse(new ByteArrayInputStream(output.toByteArray())));
    }
}
