package com.ourgiant.docscrubber.rules.detector;

import com.ourgiant.docscrubber.model.RenderMode;
import com.ourgiant.docscrubber.model.TextFragment;
import com.ourgiant.docscrubber.model.VisibilityAttributes;

import java.util.Map;

/** Fires on an explicit hidden flag: docx {@code w:vanish}, or fully transparent PDF text. Text in PDF render mode 3 is left to {@link InvisibleRenderModeDetector} so the two never double-count the same fragment. */
public final class HiddenRunDetector implements Detector {

    @Override
    public String id() {
        return "hiddenRun";
    }

    @Override
    public boolean evaluate(TextFragment fragment, Map<String, Object> params) {
        VisibilityAttributes v = fragment.getVisibility();
        return v.isHidden() && v.getRenderMode() != RenderMode.INVISIBLE;
    }
}
