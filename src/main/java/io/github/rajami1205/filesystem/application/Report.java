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
 * FS-F12 read model shared by infoFS, viewFCB and inspectFS: titled tables of text plus an optional
 * data block. The Runtime fills it under its lock; the client renders it afterwards.
 */
public record Report(List<Section> sections, boolean truncated) {
    /** What the optional data of a section holds. */
    public enum Kind {
        /** No data. */
        NONE,
        /** Raw bytes, shown as a hex dump starting at the byte offset base. */
        HEX,
        /** One ASCII letter per block (M I D F L .), starting at block base. */
        MAP,
        /** Six u32 block counts: reserved, index, directory, file, link, free. */
        BAR
    }

    public record Section(String title, List<String> columns, List<List<String>> rows, Kind kind, long base,
                          byte[] data) {}

    static final int MAX_COLUMNS = 16;
    /** Rows stop here, below the 8 MiB frame, leaving room for titles and data blocks. */
    private static final int ROW_BUDGET = 7 * 1024 * 1024;

    static Section table(String title, List<String> columns, List<List<String>> rows) {
        return new Section(title, columns, rows, Kind.NONE, 0, new byte[0]);
    }

    static Section data(String title, Kind kind, long base, byte[] data) {
        return new Section(title, List.of(), List.of(), kind, base, data);
    }

    // u8 truncated, u16 section count; per section: title, u8 column count, columns, u32 row count,
    // rows of column-count texts, u8 kind, i64 base, u32 data length, data. Texts are u16 + UTF-8.
    static byte[] encode(Report report) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var out = new DataOutputStream(bytes);
        boolean truncated = report.truncated();
        out.writeByte(0);
        out.writeShort(report.sections().size());
        int rowBytes = 0;
        for (Section section : report.sections()) {
            writeText(out, section.title());
            out.writeByte(section.columns().size());
            for (String column : section.columns()) {
                writeText(out, column);
            }
            var rows = new ByteArrayOutputStream();
            var rowOut = new DataOutputStream(rows);
            int written = 0;
            for (List<String> row : section.rows()) {
                int size = encodedSize(row);
                if (rowBytes + size > ROW_BUDGET) {
                    truncated = true;
                    break;
                }
                for (String cell : row) {
                    writeText(rowOut, cell);
                }
                rowBytes += size;
                written++;
            }
            out.writeInt(written);
            rows.writeTo(out);
            out.writeByte(section.kind().ordinal());
            out.writeLong(section.base());
            out.writeInt(section.data().length);
            out.write(section.data());
        }
        byte[] result = bytes.toByteArray();
        if (truncated) {
            result[0] = 1;
        }
        return result;
    }

    private static int encodedSize(List<String> row) {
        int size = 0;
        for (String cell : row) {
            size += 2 + cell.getBytes(StandardCharsets.UTF_8).length;
        }
        return size;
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
        if (b.remaining() < 3) throw new Protocol();
        int truncatedFlag = Byte.toUnsignedInt(b.get());
        if (truncatedFlag > 1) throw new Protocol();
        int sectionCount = Short.toUnsignedInt(b.getShort());
        var sections = new ArrayList<Section>();
        for (int i = 0; i < sectionCount; i++) {
            sections.add(decodeSection(b));
        }
        end(b);
        return new Report(sections, truncatedFlag == 1);
    }

    private static Section decodeSection(ByteBuffer b) throws IOException {
        String title = text(b, MAX_PATH);
        if (b.remaining() < 1) throw new Protocol();
        int columnCount = Byte.toUnsignedInt(b.get());
        if (columnCount > MAX_COLUMNS) throw new Protocol();
        var columns = new ArrayList<String>();
        for (int i = 0; i < columnCount; i++) {
            columns.add(text(b, MAX_PATH));
        }
        if (b.remaining() < 4) throw new Protocol();
        int rowCount = b.getInt();
        // Every cell takes at least its 2-byte length, so the count cannot exceed what remains.
        boolean impossible = rowCount < 0 || (rowCount > 0 && columnCount == 0)
                || (long) rowCount * columnCount * 2 > b.remaining();
        if (impossible) throw new Protocol();
        var rows = new ArrayList<List<String>>();
        for (int r = 0; r < rowCount; r++) {
            var row = new ArrayList<String>();
            for (int c = 0; c < columnCount; c++) {
                row.add(text(b, MAX_PATH));
            }
            rows.add(row);
        }
        if (b.remaining() < 13) throw new Protocol();
        int kindCode = Byte.toUnsignedInt(b.get());
        if (kindCode >= Kind.values().length) throw new Protocol();
        long base = b.getLong();
        int length = b.getInt();
        if (length < 0 || length > b.remaining()) throw new Protocol();
        byte[] data = new byte[length];
        b.get(data);
        Kind kind = Kind.values()[kindCode];
        if (kind == Kind.BAR && length != 24) throw new Protocol();
        return new Section(title, columns, rows, kind, base, data);
    }
}
