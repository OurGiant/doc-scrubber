package com.ourgiant.docscrubber.model;

/**
 * Identity token shared by consecutive {@link TextFragment}s that a reader (or a downstream text
 * extractor) sees as one continuous piece of text: the runs of a docx paragraph, the lines of a PDF
 * page. Compared by identity only, so two paragraphs that happen to share an index (a header's
 * first and a footer's first, say) can never be mistaken for one block.
 */
public final class TextBlock {
}
