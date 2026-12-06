package io.github.rajami1205.filesystem.application;

import java.io.ByteArrayOutputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import static io.github.rajami1205.filesystem.application.RuntimeWire.*;

/**
 * Read model of infoFS and viewFCB: a title and named values. The Runtime fills it under its lock;
 * the client prints it afterwards.
 */
public record Report(String title, List<Field> fields) {
    public record Field(String name, String value) {}

    static final int MAX_FIELDS = 64;
    static final String NEXT = "Página siguiente";

    public int next() {
        if (fields.isEmpty() || !fields.getLast().name().equals(NEXT)) return 0;
        return Integer.parseInt(fields.getLast().value());
    }

    static void continuation(List<Field> fields, int next) {
        fields.add(new Field(NEXT, Integer.toString(next)));
    }

    // title, u8 field count, then name and value per field. Texts are u16 + UTF-8.
    static byte[] encode(Report report) throws IOException {
        if (report.fields().size() > MAX_FIELDS) {
            throw new IllegalStateException("Too many report fields");
        }
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        writeText(out, report.title());
        out.writeByte(report.fields().size());
        for (Field field : report.fields()) {
            writeText(out, field.name());
            writeText(out, field.value());
        }
        return bytes.toByteArray();
    }

    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length > MAX_PATH) {
            throw new IllegalStateException("Report text too long");
        }
        out.writeShort(raw.length);
        out.write(raw);
    }

    static Report decode(byte[] encoded) throws IOException {
        var b = ByteBuffer.wrap(encoded);
        String title = text(b, MAX_PATH);
        if (b.remaining() < 1) throw new Protocol();
        int fieldCount = Byte.toUnsignedInt(b.get());
        if (fieldCount > MAX_FIELDS) throw new Protocol();
        var fields = new ArrayList<Field>();
        for (int i = 0; i < fieldCount; i++) {
            String name = text(b, MAX_PATH);
            String value = text(b, MAX_PATH);
            fields.add(new Field(name, value));
        }
        end(b);
        return new Report(title, fields);
    }
}
