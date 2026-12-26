package com.ourgiant.docscrubber.rules.detector;

import com.ourgiant.docscrubber.model.TextFragment;

import java.util.Map;

/** Fires on text a web page's styles hide (display:none, visibility:hidden, off-screen, clipped, transparent). */
public final class StyleHiddenTextDetector implements Detector {

    @Override
    public String id() {
        return "styleHiddenText";
    }

    @Override
    public boolean evaluate(TextFragment fragment, Map<String, Object> params) {
        return fragment.getVisibility().getStyleHiddenReason() != null;
    }
}
