package com.ourgiant.docscrubber.gui;

import org.junit.jupiter.api.Test;

import java.io.IOException;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MainWindowErrorTextTest {

    @Test
    void keepsTheFirstLineAndThePosition() {
        IOException e = new IOException("Unexpected character ('b' (code 98)): was expecting double-quote to start field name\n"
            + " at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 20]");
        assertEquals("Unexpected character ('b' (code 98)): was expecting double-quote to start field name (line 1, column 20)",
            MainWindow.describeError(e));
    }

    @Test
    void oneLineMessagesAreUnchangedAndMissingOnesUseTheExceptionName() {
        assertEquals("File too large", MainWindow.describeError(new IOException("File too large")));
        assertEquals("java.lang.IllegalStateException", MainWindow.describeError(new IllegalStateException()));
    }
}
