/*
 * Representa informes como un título y campos ordenados. Su codec transporta la misma vista del
 * Runtime al cliente de terminal.
 */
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
 * Read model con título y campos. El Runtime lo construye bajo su lock y el cliente lo presenta
 * después.
 */
public record Report(String title, List<Field> fields) {
    public record Field(String name, String value) {}

    static final int MAX_FIELDS = 64;
    static final String NEXT = "Página siguiente";

    /**
     * Obtiene la posición de continuación o cero al terminar.
     *
     * @return posición de continuación, o cero al finalizar
     */
    public int next() {
        if (fields.isEmpty() || !fields.getLast().name().equals(NEXT)) return 0;
        return Integer.parseInt(fields.getLast().value());
    }

    /**
     * Añade al informe el campo de continuación.
     *
     * @param fields campos ordenados del informe
     * @param next posición o referencia siguiente
     */
    static void continuation(List<Field> fields, int next) {
        fields.add(new Field(NEXT, Integer.toString(next)));
    }

    // Título, cantidad de campos u8 y pares de nombre y valor. Cada texto lleva longitud u16 y bytes UTF-8.
    /**
     * Codifica el título y los campos dentro de los límites del protocolo.
     *
     * @param report informe estructurado
     * @return bytes del título y los campos dentro de los límites del protocolo
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalStateException si el estado actual impide completar la operación
     */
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

    /**
     * Escribe la longitud y los bytes UTF-8 de un texto.
     *
     * @param out destino de escritura
     * @param text texto que se procesa
     * @throws IOException si falla la operación de entrada o salida
     * @throws IllegalStateException si el estado actual impide completar la operación
     */
    private static void writeText(DataOutputStream out, String text) throws IOException {
        byte[] raw = text.getBytes(StandardCharsets.UTF_8);
        if (raw.length > MAX_PATH) {
            throw new IllegalStateException("Report text too long");
        }
        out.writeShort(raw.length);
        out.write(raw);
    }

    /**
     * Valida y reconstruye un informe recibido por IPC.
     *
     * @param encoded representación binaria recibida
     * @return informe con sus campos ordenados
     * @throws IOException si falla la operación de entrada o salida
     */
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
