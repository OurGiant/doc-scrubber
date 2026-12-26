package com.ourgiant.docscrubber.rules.detector;

import com.ourgiant.docscrubber.model.TextFragment;

import java.util.Map;

/** Fires on text smaller than {@code maxPt} that has at least one letter or digit: tiny spaces and spacer punctuation carry nothing to read. */
public final class TinyFontDetector implements Detector {

    @Override
    public String id() {
        return "tinyFont";
    }

    @Override
    public boolean evaluate(TextFragment fragment, Map<String, Object> params) {
        Double sizePt = fragment.getVisibility().getFontSizePt();
        if (sizePt == null) {
            return false;
        }
        double maxPt = ParamUtil.getDouble(params, "maxPt", 2.0);
        return sizePt < maxPt && fragment.getText().codePoints().anyMatch(Character::isLetterOrDigit);
    }
}
