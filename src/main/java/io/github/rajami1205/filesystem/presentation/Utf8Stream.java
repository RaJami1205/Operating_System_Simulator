/*
 * Decodifica incrementalmente los bytes recibidos por los lectores de texto. Conserva secuencias
 * UTF-8 incompletas entre rangos.
 */
package io.github.rajami1205.filesystem.presentation;

import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;

/**
 * Decodificador incremental del contenido. Conserva bytes incompletos entre tramos y representa
 * entradas inválidas con U+FFFD sin modificar el archivo.
 */
final class Utf8Stream {
    private final CharsetDecoder decoder = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE)
            .onUnmappableCharacter(CodingErrorAction.REPLACE);
    private ByteBuffer pending = ByteBuffer.allocate(0);

    /**
     * Decodifica el tramo UTF-8 conservando los bytes incompletos entre lecturas.
     *
     * @param chunk tramo de bytes recibido
     * @param last último identificador de frame
     * @return el tramo UTF-8 conservando los bytes incompletos entre lecturas
     */
    String decode(byte[] chunk, boolean last) {
        ByteBuffer input = ByteBuffer.allocate(pending.remaining() + chunk.length);
        input.put(pending).put(chunk).flip();
        // UTF-8 produce como máximo un carácter por byte. El espacio adicional admite el último reemplazo.
        CharBuffer output = CharBuffer.allocate(input.remaining() + 1);
        decoder.decode(input, output, last);
        if (last) {
            decoder.flush(output);
        }
        pending = input;
        return output.flip().toString();
    }
}
