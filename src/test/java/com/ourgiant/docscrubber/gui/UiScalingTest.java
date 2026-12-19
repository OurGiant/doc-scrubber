package com.ourgiant.docscrubber.gui;

import com.formdev.flatlaf.FlatLightLaf;
import com.ourgiant.docscrubber.DocumentScanner.ScanResult;
import com.ourgiant.docscrubber.model.DocumentFormat;
import com.ourgiant.docscrubber.score.ScoreReport;
import com.ourgiant.docscrubber.score.Verdict;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import javax.swing.JLabel;
import javax.swing.JTable;
import javax.swing.JTextArea;
import java.awt.Component;
import java.awt.Container;
import java.awt.Font;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Text must follow the display scale, and nothing may be too small to hold it. */
class UiScalingTest {

    private static final Pattern FIXED_SIZE = Pattern.compile("new Font\\(|deriveFont\\([^)]*\\d+f?\\)|new FlowLayout\\(|new BorderLayout\\(\\d"
        + "|createEmptyBorder\\(|new Dimension\\(\\d|setRowHeight\\(\\d|setSize\\(\\d|setDividerLocation\\(\\d|Strut\\(\\d|font-size:\\s*\\d");

    @AfterEach
    void resetScale() {
        System.clearProperty("flatlaf.uiScale");
        FlatLightLaf.setup();
    }

    @Test
    void screensUseNoFixedFontsOrSizes() throws Exception {
        List<String> offenders = new ArrayList<>();
        try (Stream<Path> sources = Files.list(Path.of("src/main/java/com/ourgiant/docscrubber/gui"))) {
            for (Path source : sources.filter(p -> !p.endsWith("Ui.java")).toList()) {
                int number = 0;
                for (String line : Files.readAllLines(source)) {
                    number++;
                    if (FIXED_SIZE.matcher(line).find()) {
                        offenders.add(source.getFileName() + ":" + number + " " + line.strip());
                    }
                }
            }
        }
        assertEquals(List.of(), offenders, "Use Ui's scaled sizes and fonts instead");
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "1.5", "2"})
    void resultsTextFitsAndMatchesTheInterfaceSize(String scale) {
        System.setProperty("flatlaf.uiScale", scale);
        FlatLightLaf.setup();
        int interfaceSize = new JLabel().getFont().getSize();

        List<Component> components = new ArrayList<>();
        ResultsPanel panel = new ResultsPanel();
        panel.show(new ScanResult(Path.of("x.pdf"), DocumentFormat.PDF,
            new ScoreReport(0, Verdict.CLEAN, List.of(), List.of("A limitation.")), true));
        collect(panel, components);

        List<JTable> tables = components.stream().filter(JTable.class::isInstance).map(JTable.class::cast).toList();
        assertFalse(tables.isEmpty());
        for (JTable table : tables) {
            int textHeight = table.getFontMetrics(table.getFont()).getHeight();
            assertTrue(table.getRowHeight() >= textHeight, "row " + table.getRowHeight() + " < text " + textHeight);
        }
        List<Font> textFonts = components.stream().filter(JTextArea.class::isInstance).map(Component::getFont).toList();
        assertFalse(textFonts.isEmpty());
        for (Font font : textFonts) {
            assertTrue(font.getSize() >= interfaceSize - 1, font + " vs interface " + interfaceSize);
        }
    }

    private static void collect(Component component, List<Component> into) {
        into.add(component);
        if (component instanceof Container container) {
            for (Component child : container.getComponents()) {
                collect(child, into);
            }
        }
    }
}
