/*
 * Analiza la línea de comandos del shell y separa opciones y argumentos preservando comillas y
 * comodines para sus consumidores.
 */
package io.github.rajami1205.filesystem.presentation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Separa tokens respetando comillas simples y dobles. Conserva los comodines y prescinde de
 * escapes, pipes, redirección y expansión.
 */
final class CommandLine {
    /** Impide construir el analizador de comandos. */
    private CommandLine() {}

    record Arguments(List<String> positional, Map<String, String> options, Set<String> flags) {}

    /**
     * Separa argumentos respetando el texto entre comillas.
     *
     * @param line línea de entrada
     * @return textos en orden
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    static List<String> tokenize(String line) {
        var tokens = new ArrayList<String>();
        var current = new StringBuilder();
        boolean insideToken = false;
        char openQuote = 0;
        for (int index = 0; index < line.length(); index++) {
            char character = line.charAt(index);
            if (openQuote != 0) {
                if (character == openQuote) {
                    openQuote = 0;
                } else {
                    current.append(character);
                }
            } else if (character == '\'' || character == '"') {
                openQuote = character;
                insideToken = true;
            } else if (Character.isWhitespace(character)) {
                if (insideToken) {
                    tokens.add(current.toString());
                    current.setLength(0);
                    insideToken = false;
                }
            } else {
                current.append(character);
                insideToken = true;
            }
        }
        if (openQuote != 0) {
            throw new IllegalArgumentException("comillas sin cerrar");
        }
        if (insideToken) {
            tokens.add(current.toString());
        }
        return tokens;
    }

    /**
     * Clasifica argumentos y opciones admitidas hasta el delimitador. Distingue opciones con valor,
     * flags y argumentos posicionales. Un guion inicial desconocido se rechaza antes del delimitador
     * --.
     *
     * @param tokens tokens de la línea analizada
     * @param valueOptions opciones que requieren valor
     * @param flagOptions opciones sin valor
     * @return opciones y argumentos posicionales
     * @throws IllegalArgumentException si los datos no cumplen las restricciones de la operación
     */
    static Arguments arguments(List<String> tokens, Set<String> valueOptions, Set<String> flagOptions) {
        var positional = new ArrayList<String>();
        var options = new HashMap<String, String>();
        var flags = new HashSet<String>();
        boolean optionsEnded = false;
        for (int index = 0; index < tokens.size(); index++) {
            String token = tokens.get(index);
            boolean looksLikeOption = token.startsWith("-") && token.length() > 1;
            if (optionsEnded || !looksLikeOption) {
                positional.add(token);
            } else if (token.equals("--")) {
                optionsEnded = true;
            } else if (flagOptions.contains(token)) {
                if (!flags.add(token)) {
                    throw new IllegalArgumentException("opción repetida: " + token);
                }
            } else if (!valueOptions.contains(token)) {
                throw new IllegalArgumentException("opción desconocida: " + token);
            } else if (options.containsKey(token)) {
                throw new IllegalArgumentException("opción repetida: " + token);
            } else if (index + 1 >= tokens.size()) {
                throw new IllegalArgumentException("falta el valor de " + token);
            } else {
                index++;
                options.put(token, tokens.get(index));
            }
        }
        return new Arguments(positional, options, flags);
    }
}
