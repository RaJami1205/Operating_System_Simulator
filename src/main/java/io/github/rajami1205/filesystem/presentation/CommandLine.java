package io.github.rajami1205.filesystem.presentation;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Splits a command line into tokens. Single and double quotes group text, there are no escape
 * characters, and glob characters pass unchanged. No pipes, redirection or expansion.
 */
final class CommandLine {
    private CommandLine() {}

    record Arguments(List<String> positional, Map<String, String> options, Set<String> flags) {}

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
     * Separates options that take a value and flags without one from positional arguments. Any
     * other token starting with '-' is rejected, unless it follows "--", which ends the options.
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
