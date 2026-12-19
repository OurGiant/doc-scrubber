package com.ourgiant.docscrubber.gui;

import com.formdev.flatlaf.util.UIScale;

import javax.swing.BorderFactory;
import javax.swing.JComponent;
import javax.swing.border.Border;
import java.awt.BorderLayout;
import java.awt.Color;
import java.awt.Dimension;
import java.awt.FlowLayout;
import java.awt.GraphicsEnvironment;
import java.awt.Rectangle;
import java.awt.Window;

/**
 * Sizes and fonts that follow the display scale. Every screen uses these instead of fixed pixel
 * sizes and {@code new Font(...)}, which come out half size (or crop the text) on a 2x display.
 * A cut-down version of codes-switcher's class of the same name.
 */
final class Ui {

    /** Text on this app's fixed pale or amber backgrounds, which stay light in dark themes too. */
    static final Color ON_PALE = new Color(0x1A, 0x1A, 0x1A);

    private Ui() {
    }

    /** A size given for a 1x display, in this display's pixels. */
    static int px(int size) {
        return UIScale.scale(size);
    }

    static Dimension size(int width, int height) {
        return new Dimension(px(width), px(height));
    }

    static Border pad(int top, int left, int bottom, int right) {
        return BorderFactory.createEmptyBorder(px(top), px(left), px(bottom), px(right));
    }

    static BorderLayout border(int hgap, int vgap) {
        return new BorderLayout(px(hgap), px(vgap));
    }

    /** @param align a {@link FlowLayout} constant */
    static FlowLayout row(int align, int hgap, int vgap) {
        return new FlowLayout(align, px(hgap), px(vgap));
    }

    /** Sizes a window for the display scale, without letting it outgrow the screen. */
    static void sizeWindow(Window window, int width, int height) {
        Rectangle screen = GraphicsEnvironment.getLocalGraphicsEnvironment().getMaximumWindowBounds();
        window.setSize(Math.min(px(width), screen.width), Math.min(px(height), screen.height));
    }

    /** Code font, at the same size as the rest of the interface. */
    static void mono(JComponent c) {
        style(c, "monospaced");
    }

    /** Applies a FlatLaf typography class ("h2", "large", "medium", ...), which tracks both theme and scale. */
    static void style(JComponent c, String styleClass) {
        c.putClientProperty("FlatLaf.styleClass", styleClass);
    }
}
