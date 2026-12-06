package io.github.rajami1205.filesystem.presentation;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.jline.terminal.impl.DumbTerminal;
import org.junit.jupiter.api.Test;
import static org.junit.jupiter.api.Assertions.*;

class PagerTest {
    @Test void utf8CharactersSplitBetweenChunksAreKept() {
        byte[] bytes = "aé日😀".getBytes(StandardCharsets.UTF_8);
        for (int split = 0; split <= bytes.length; split++) {
            var stream = new Utf8Stream();
            String first = stream.decode(Arrays.copyOfRange(bytes, 0, split), false);
            String second = stream.decode(Arrays.copyOfRange(bytes, split, bytes.length), true);
            assertEquals("aé日😀", first + second);
        }
        assertEquals("a�b", new Utf8Stream().decode(new byte[]{'a', (byte) 0xFF, 'b'}, true));
        assertEquals("a�", new Utf8Stream().decode(new byte[]{'a', (byte) 0xC3}, true));
    }

    @Test void fileTextKeepsLayoutButNotControlSequences() {
        assertEquals("a\tb\nc?[31m", Shell.sanitizeText("a\tb\nc\u001B[31m"));
    }

    @Test void lineModePagesThroughSeveralRangesInOrder() throws Exception {
        var expected = new StringBuilder();
        for (int i = 0; i < 10000; i++) {
            expected.append("línea ").append(i).append('\n');
        }
        byte[] content = expected.toString().getBytes(StandardCharsets.UTF_8);
        assertTrue(content.length > Shell.READ_CHUNK, "the file must need more than one range");
        var reads = new AtomicInteger();
        Pager.Source source = (offset, length) -> {
            reads.incrementAndGet();
            int end = (int) Math.min(content.length, offset + length);
            return Arrays.copyOfRange(content, (int) offset, end);
        };
        var prompts = new AtomicInteger();
        var output = new ByteArrayOutputStream();
        try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[0]), output)) {
            new Pager(terminal, "t", source, prompt -> {
                prompts.incrementAndGet();
                return prompt.startsWith("q +") ? "q" : "";
            }).run();
        }
        String shown = output.toString(StandardCharsets.UTF_8).replace("\r\n", "\n");
        assertEquals(expected + "(fin de t)\n", shown);
        assertEquals(2, reads.get());
        assertTrue(prompts.get() > 1);
    }

    @Test void lineModeStopsOnQAndReadsOnlyWhatItShows() throws Exception {
        var reads = new AtomicInteger();
        byte[] content = "x\n".repeat(50000).getBytes(StandardCharsets.UTF_8);
        Pager.Source source = (offset, length) -> {
            reads.incrementAndGet();
            int end = (int) Math.min(content.length, offset + length);
            return Arrays.copyOfRange(content, (int) offset, end);
        };
        var output = new ByteArrayOutputStream();
        try (var terminal = new DumbTerminal(new ByteArrayInputStream(new byte[0]), output)) {
            new Pager(terminal, "t", source, prompt -> "q").run();
        }
        assertEquals(1, reads.get());
        assertFalse(output.toString(StandardCharsets.UTF_8).contains("(fin de t)"));
    }
}
