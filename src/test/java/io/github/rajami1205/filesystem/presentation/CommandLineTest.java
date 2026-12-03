package io.github.rajami1205.filesystem.presentation;

import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CommandLineTest {
    @Test void quotesGroupTextWithoutEscapes() {
        assertEquals(List.of("cd", "mi carpeta", "it's"), CommandLine.tokenize("  cd 'mi carpeta'   \"it's\" "));
        assertEquals(List.of("a\"b", "c\\d"), CommandLine.tokenize("'a\"b' c\\d"));
        assertEquals(List.of("prefijo y sufijo"), CommandLine.tokenize("prefijo' y 'sufijo"));
        assertEquals(List.of("rm", "*.txt", "?a"), CommandLine.tokenize("rm *.txt ?a"));
        assertEquals(List.of("cd", "/usuarios/José 日本"), CommandLine.tokenize("cd \"/usuarios/José 日本\""));
        assertEquals(List.of("x", ""), CommandLine.tokenize("x ''"));
        assertEquals(List.of(), CommandLine.tokenize("   "));
    }

    @Test void unclosedQuotesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> CommandLine.tokenize("cd \"abc"));
        assertThrows(IllegalArgumentException.class, () -> CommandLine.tokenize("cd 'abc"));
    }

    @Test void onlyKnownOptionsAreAcceptedUntilDoubleDash() {
        var groupOption = Set.of("--group");
        var parsed = CommandLine.arguments(List.of("ana", "--group", "profes"), groupOption);
        assertEquals(List.of("ana"), parsed.positional());
        assertEquals(Map.of("--group", "profes"), parsed.options());

        var literal = CommandLine.arguments(List.of("--", "-raro", "--group"), groupOption);
        assertEquals(List.of("-raro", "--group"), literal.positional());
        assertEquals(List.of("-"), CommandLine.arguments(List.of("-"), Set.of()).positional());

        assertThrows(IllegalArgumentException.class, () -> CommandLine.arguments(List.of("-R", "x"), groupOption));
        assertThrows(IllegalArgumentException.class, () -> CommandLine.arguments(List.of("ana", "--group"), groupOption));
        assertThrows(IllegalArgumentException.class,
                () -> CommandLine.arguments(List.of("--group", "a", "--group", "b"), groupOption));
    }

    @Test void controlCharactersAreSanitizedForDisplay() {
        assertEquals("a?b?c", Shell.sanitize("a\u001Bb\u009Bc"));
    }
}
