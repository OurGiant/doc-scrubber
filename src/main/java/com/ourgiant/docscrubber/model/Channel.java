package com.ourgiant.docscrubber.model;

/** The structural location a fragment of extracted text came from. */
public enum Channel {
    BODY,
    HEADER_FOOTER,
    COMMENT,
    TRACKED_CHANGE,
    FOOTNOTE,
    METADATA,
    ALT_TEXT,
    HYPERLINK_TARGET,
    FORM_FIELD,
    EMBEDDED_OBJECT,
    /** PowerPoint speaker notes: not shown to the audience, but read by any tool that extracts the deck. */
    SPEAKER_NOTES
}
