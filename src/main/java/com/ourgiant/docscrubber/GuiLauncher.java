package com.ourgiant.docscrubber;

import com.ourgiant.docscrubber.gui.MainWindow;

import javax.swing.SwingUtilities;
import javax.swing.UIManager;

/** Starts the window. Kept out of {@link Main} so the command line never loads a Swing class. */
final class GuiLauncher {

    private GuiLauncher() {
    }

    static void launch() {
        System.setProperty("awt.useSystemAAFontSettings", "on");
        System.setProperty("swing.aatext", "true");

        SwingUtilities.invokeLater(() -> {
            if (!ThemeManager.applyTheme("Flat Light")) {
                try {
                    UIManager.setLookAndFeel(UIManager.getSystemLookAndFeelClassName());
                } catch (Exception ignored) {
                    // Fall through to whatever the platform default is.
                }
            }

            MainWindow window = new MainWindow();
            window.setVisible(true);
        });
    }
}
