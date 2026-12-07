/*
 * Verifica parsing, opciones y representación del shell. Incluye ancho visible, controles,
 * permisos octales y entrada segura de contraseñas.
 */
package io.github.rajami1205.filesystem.presentation;

import io.github.rajami1205.filesystem.model.disk.Fcb;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class CommandLineTest {
    /** Verifica conservación de nombres y ajuste a columnas visibles. */
    @Test void widthModesKeepNamesAndUseDisplayColumns() {
        for(int width:new int[]{79,80,119,120}) {
            String row=Shell.listingRow(width,"dir","75","OWNER","GROUP","42","TIME","  日本/");
            assertTrue(row.contains("日本/"));
            assertEquals(width>=80,row.contains("75"));
            assertEquals(width>=120,row.contains("OWNER"));
            assertTrue(new org.jline.utils.AttributedString(row).columnLength()<=width);
        }
    }

    /**
     * Comprueba el rechazo de la entrada insegura antes de leer la contraseña.
     *
     * @throws Exception si falla la preparación o ejecución del escenario
     */
    @Test void insecureInteractivePasswordIsRefusedBeforeReading() throws Exception {
        var output=new java.io.ByteArrayOutputStream();
        try(var terminal=new org.jline.terminal.impl.DumbTerminal(
                new java.io.ByteArrayInputStream("keptSecret\n".getBytes()),output)) {
            var shell=new Shell(terminal);
            assertThrows(org.jline.reader.UserInterruptException.class,()->shell.dumbSecret("Clave: ",true));
            assertArrayEquals("keptSecret".toCharArray(),shell.dumbSecret("Clave: ",false));
            assertFalse(output.toString().contains("keptSecret"));
        }
    }

    /** Verifica la agrupación por comillas sin escapes. */
    @Test void quotesGroupTextWithoutEscapes() {
        assertEquals(List.of("cd", "mi carpeta", "it's"), CommandLine.tokenize("  cd 'mi carpeta'   \"it's\" "));
        assertEquals(List.of("a\"b", "c\\d"), CommandLine.tokenize("'a\"b' c\\d"));
        assertEquals(List.of("prefijo y sufijo"), CommandLine.tokenize("prefijo' y 'sufijo"));
        assertEquals(List.of("rm", "*.txt", "?a"), CommandLine.tokenize("rm *.txt ?a"));
        assertEquals(List.of("cd", "/usuarios/José 日本"), CommandLine.tokenize("cd \"/usuarios/José 日本\""));
        assertEquals(List.of("x", ""), CommandLine.tokenize("x ''"));
        assertEquals(List.of(), CommandLine.tokenize("   "));
    }

    /** Comprueba el rechazo de comillas sin cerrar. */
    @Test void unclosedQuotesAreRejected() {
        assertThrows(IllegalArgumentException.class, () -> CommandLine.tokenize("cd \"abc"));
        assertThrows(IllegalArgumentException.class, () -> CommandLine.tokenize("cd 'abc"));
    }

    /** Verifica opciones conocidas y fin de opciones con doble guion. */
    @Test void onlyKnownOptionsAreAcceptedUntilDoubleDash() {
        var groupOption = Set.of("--group");
        var parsed = CommandLine.arguments(List.of("ana", "--group", "profes"), groupOption, Set.of());
        assertEquals(List.of("ana"), parsed.positional());
        assertEquals(Map.of("--group", "profes"), parsed.options());

        var literal = CommandLine.arguments(List.of("--", "-raro", "--group"), groupOption, Set.of());
        assertEquals(List.of("-raro", "--group"), literal.positional());
        assertEquals(List.of("-"), CommandLine.arguments(List.of("-"), Set.of(), Set.of()).positional());

        assertThrows(IllegalArgumentException.class, () -> CommandLine.arguments(List.of("-R", "x"), groupOption, Set.of()));
        assertThrows(IllegalArgumentException.class, () -> CommandLine.arguments(List.of("ana", "--group"), groupOption, Set.of()));
        assertThrows(IllegalArgumentException.class,
                () -> CommandLine.arguments(List.of("--group", "a", "--group", "b"), groupOption, Set.of()));
    }

    /** Comprueba que los flags no admiten valor ni repetición. */
    @Test void flagsTakeNoValueAndCannotRepeat() {
        var recursive = Set.of("-R");
        var parsed = CommandLine.arguments(List.of("-R", "docs"), Set.of(), recursive);
        assertEquals(Set.of("-R"), parsed.flags());
        assertEquals(List.of("docs"), parsed.positional());
        assertEquals(Set.of(), CommandLine.arguments(List.of("docs"), Set.of(), recursive).flags());
        assertEquals(List.of("-R"), CommandLine.arguments(List.of("--", "-R"), Set.of(), recursive).positional());
        assertThrows(IllegalArgumentException.class, () -> CommandLine.arguments(List.of("-R", "-R", "x"), Set.of(), recursive));
        assertThrows(IllegalArgumentException.class, () -> CommandLine.arguments(List.of("-r", "x"), Set.of(), recursive));
    }

    /** Verifica que chmod exige exactamente dos dígitos octales. */
    @Test void chmodModeIsExactlyTwoOctalDigits() {
        assertEquals(075, Shell.parseMode("75"));
        assertEquals(0, Shell.parseMode("00"));
        assertEquals("rw-r-- 64", Fcb.modeText(Shell.parseMode("64")));
        for (String invalid : List.of("7", "750", "78", "x5", "", "+7"))
            assertThrows(IllegalArgumentException.class, () -> Shell.parseMode(invalid));
    }

    /** Comprueba neutralización de controles en la salida visible. */
    @Test void controlCharactersAreSanitizedForDisplay() {
        assertEquals("a?b?c", Shell.sanitize("a\u001Bb\u009Bc"));
    }
}
