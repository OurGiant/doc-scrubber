package com.ourgiant.docscrubber.parser;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.CharBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Turns a text file's bytes into a string without failing on files that are not UTF-8.
 *
 * <ol>
 *   <li>A byte-order mark decides the encoding and is removed. Left in, a UTF-8 mark reads as a
 *       zero-width character and trips CONTENT-020 on an ordinary Notepad file.</li>
 *   <li>Without one, text with a zero byte in almost every other position is UTF-16.</li>
 *   <li>Otherwise valid UTF-8 is UTF-8.</li>
 *   <li>Mostly-valid UTF-8 keeps its valid characters and replaces the broken bytes.</li>
 *   <li>Anything else is read as Windows-1252, the usual encoding of older Western files. It covers
 *       ASCII, so English text and the bundled rules' phrases come through whatever it really was.</li>
 * </ol>
 * Every guess, and every replaced byte, comes back as a limitation so the report says the text may
 * have been misread.
 */
final class TextDecoder {

    /** The decoded text, and a limitation to disclose, or null if the encoding was certain and nothing was replaced. */
    record Decoded(String text, String limitation) {
    }

    private static final Charset WINDOWS_1252 = Charset.forName("windows-1252");
    private static final Charset UTF_32BE = Charset.forName("UTF-32BE");
    private static final Charset UTF_32LE = Charset.forName("UTF-32LE");
    private static final int SNIFF_BYTES = 4096;

    private TextDecoder() {
    }

    static Decoded read(Path path) throws IOException {
        return decode(Files.readAllBytes(path));
    }

    static Decoded decode(byte[] bytes) {
        if (startsWith(bytes, 0xEF, 0xBB, 0xBF)) {
            return decodeUtf8(bytes, 3);
        }
        if (startsWith(bytes, 0x00, 0x00, 0xFE, 0xFF)) {
            return declared(bytes, 4, UTF_32BE, "UTF-32");
        }
        if (startsWith(bytes, 0xFF, 0xFE, 0x00, 0x00)) {
            return declared(bytes, 4, UTF_32LE, "UTF-32");
        }
        if (startsWith(bytes, 0xFE, 0xFF)) {
            return declared(bytes, 2, StandardCharsets.UTF_16BE, "UTF-16");
        }
        if (startsWith(bytes, 0xFF, 0xFE)) {
            return declared(bytes, 2, StandardCharsets.UTF_16LE, "UTF-16");
        }
        Charset utf16 = sniffUtf16(bytes);
        if (utf16 != null) {
            Decoded decoded = declared(bytes, 0, utf16, "UTF-16");
            return new Decoded(decoded.text(), "This file has no byte-order mark and was read as UTF-16, a guess from its "
                + "zero bytes. If that is wrong, its text was misread and may not have been checked properly.");
        }
        return decodeUtf8(bytes, 0);
    }

    private static Decoded decodeUtf8(byte[] bytes, int offset) {
        try {
            return new Decoded(strict(bytes, offset, StandardCharsets.UTF_8), null);
        } catch (CharacterCodingException e) {
            String lenient = new String(bytes, offset, bytes.length - offset, StandardCharsets.UTF_8);
            int replaced = 0;
            int valid = 0;
            for (int i = 0; i < lenient.length(); i++) {
                char c = lenient.charAt(i);
                if (c == '\uFFFD') {
                    replaced++;
                } else if (c > 0x7F) {
                    valid++;
                }
            }
            if (offset > 0 || valid >= replaced) {
                return new Decoded(lenient, replaced + " invalid UTF-8 byte sequence(s) in this file were replaced with "
                    + "\uFFFD before checking. Text next to them may have been misread.");
            }
            return new Decoded(new String(bytes, WINDOWS_1252), "This file is not UTF-8 and was read as Windows-1252 "
                + "(Western European), a guess. If it uses another encoding, accented or non-Latin text was misread; "
                + "plain English text is unaffected.");
        }
    }

    private static Decoded declared(byte[] bytes, int offset, Charset charset, String name) {
        try {
            return new Decoded(strict(bytes, offset, charset), null);
        } catch (CharacterCodingException e) {
            return new Decoded(new String(bytes, offset, bytes.length - offset, charset), "This file is marked as " + name
                + " but contains invalid byte sequences, which were replaced before checking.");
        }
    }

    private static String strict(byte[] bytes, int offset, Charset charset) throws CharacterCodingException {
        CharBuffer chars = charset.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes, offset, bytes.length - offset));
        return chars.toString();
    }

    /** UTF-16 without a mark: in the first few KB, nearly every byte on one side of each pair is zero and almost none on the other. */
    private static Charset sniffUtf16(byte[] bytes) {
        int pairs = Math.min(bytes.length, SNIFF_BYTES) / 2;
        if (pairs < 2) {
            return null;
        }
        int evenZeros = 0;
        int oddZeros = 0;
        for (int i = 0; i < pairs; i++) {
            if (bytes[2 * i] == 0) {
                evenZeros++;
            }
            if (bytes[2 * i + 1] == 0) {
                oddZeros++;
            }
        }
        if (oddZeros >= pairs * 0.6 && evenZeros <= pairs * 0.05) {
            return StandardCharsets.UTF_16LE;
        }
        if (evenZeros >= pairs * 0.6 && oddZeros <= pairs * 0.05) {
            return StandardCharsets.UTF_16BE;
        }
        return null;
    }

    private static boolean startsWith(byte[] bytes, int... prefix) {
        if (bytes.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if ((bytes[i] & 0xFF) != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
