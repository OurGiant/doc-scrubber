package com.ourgiant.docscrubber.parser;

import org.junit.jupiter.api.Test;

import java.awt.Color;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

class CssValuesTest {

    @Test
    void declarations() {
        assertEquals(Map.of("display", "none", "color", "red"), CssValues.declarations(" Display : none !important; color:red;;bad"));
    }

    @Test
    void colours() {
        assertEquals(new Color(0xFFFFFF), CssValues.color("#FFF"));
        assertEquals(new Color(0x123456), CssValues.color("#123456"));
        assertEquals(new Color(10, 20, 30), CssValues.color("rgb(10, 20, 30)"));
        assertEquals(new Color(255, 0, 0), CssValues.color("rgb(100% 0% 0%)"));
        assertSame(CssValues.TRANSPARENT, CssValues.color("rgba(0,0,0,0)"));
        assertSame(CssValues.TRANSPARENT, CssValues.color("#ffffff00"));
        assertSame(CssValues.TRANSPARENT, CssValues.color("transparent"));
        assertEquals(Color.WHITE, CssValues.color("White"));
        assertNull(CssValues.color("var(--fg)"));
        assertNull(CssValues.color("#12"));
        assertEquals(new Color(0x222222), CssValues.backgroundColor("#222 no-repeat"));
        assertNull(CssValues.backgroundColor("#222 url(a.png)"));
    }

    @Test
    void lengths() {
        assertEquals(12.0, CssValues.lengthPx("12px", 16));
        assertEquals(16.0, CssValues.lengthPx("12pt", 16));
        assertEquals(8.0, CssValues.lengthPx("0.5em", 16));
        assertEquals(-9999.0, CssValues.lengthPx("-9999px", 16));
        assertEquals(0.0, CssValues.lengthPx("0", 16));
        assertNull(CssValues.lengthPx("calc(1px + 2px)", 16));
        assertNull(CssValues.lengthPx("12", 16));
        assertEquals(0.0, CssValues.number("0%"));
    }
}
