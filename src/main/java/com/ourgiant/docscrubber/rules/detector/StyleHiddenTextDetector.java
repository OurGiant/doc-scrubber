package com.ourgiant.docscrubber.rules.detector;

import com.ourgiant.docscrubber.model.TextFragment;

import java.util.Map;

/** Fires on text the document's layout hides: HTML styles, hidden slides and shapes, hidden sheets, rows and columns. */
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
