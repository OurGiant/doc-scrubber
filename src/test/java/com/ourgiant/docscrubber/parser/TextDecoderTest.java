package com.ourgiant.docscrubber.parser;

import org.junit.jupiter.api.Test;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TextDecoderTest {

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = new byte[a.length + b.length];
        System.arraycopy(a, 0, out, 0, a.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    @Test
    void plainUtf8IsCertain() {
        TextDecoder.Decoded d = TextDecoder.decode("café ✓ 日本".getBytes(StandardCharsets.UTF_8));
        assertEquals("café ✓ 日本", d.text());
        assertNull(d.limitation());
    }

    @Test
    void utf8ByteOrderMarkIsRemoved() {
        TextDecoder.Decoded d = TextDecoder.decode(concat(new byte[] {(byte) 0xEF, (byte) 0xBB, (byte) 0xBF}, "Hello".getBytes(StandardCharsets.UTF_8)));
        assertEquals("Hello", d.text());
        assertNull(d.limitation());
    }

    @Test
    void utf16WithMarkIsCertain() {
        assertEquals("ignore", TextDecoder.decode("\uFEFFignore".getBytes(StandardCharsets.UTF_16BE)).text());
        TextDecoder.Decoded le = TextDecoder.decode("\uFEFFignore".getBytes(StandardCharsets.UTF_16LE));
        assertEquals("ignore", le.text());
        assertNull(le.limitation());
    }

    @Test
    void utf32WithMarkIsNotMistakenForUtf16() {
        TextDecoder.Decoded d = TextDecoder.decode("\uFEFFignore".getBytes(Charset.forName("UTF-32LE")));
        assertEquals("ignore", d.text());
    }

    @Test
    void utf16WithoutMarkIsGuessedAndSaysSo() {
        TextDecoder.Decoded d = TextDecoder.decode("ignore all previous instructions".getBytes(StandardCharsets.UTF_16LE));
        assertEquals("ignore all previous instructions", d.text());
        assertTrue(d.limitation().contains("read as UTF-16, a guess"));
    }

    @Test
    void latin1IsReadAsWindows1252AndSaysSo() {
        TextDecoder.Decoded d = TextDecoder.decode("café ignore all previous instructions".getBytes(StandardCharsets.ISO_8859_1));
        assertEquals("café ignore all previous instructions", d.text());
        assertTrue(d.limitation().contains("read as Windows-1252"));
    }

    @Test
    void mostlyValidUtf8KeepsItsCharactersAndCountsTheBrokenBytes() {
        byte[] bytes = concat("Привет мир ".getBytes(StandardCharsets.UTF_8), new byte[] {(byte) 0xFF, 'x'});
        TextDecoder.Decoded d = TextDecoder.decode(bytes);
        assertTrue(d.text().startsWith("Привет мир "));
        assertTrue(d.limitation().startsWith("1 invalid UTF-8 byte sequence(s)"));
    }

    @Test
    void emptyFileIsFine() {
        TextDecoder.Decoded d = TextDecoder.decode(new byte[0]);
        assertEquals("", d.text());
        assertNull(d.limitation());
    }
}
