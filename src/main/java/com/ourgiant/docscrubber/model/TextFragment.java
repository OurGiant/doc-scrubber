package com.ourgiant.docscrubber.model;

/** A single unit of extracted text plus everything the rules engine needs to judge it. */
public final class TextFragment {

    private final String text;
    private final Channel channel;
    private final SourceLocation location;
    private final VisibilityAttributes visibility;
    private final TextBlock block;
    private final String separatorBefore;

    public TextFragment(String text, Channel channel, SourceLocation location, VisibilityAttributes visibility) {
        this(text, channel, location, visibility, null, "");
    }

    /**
     * @param block           the continuous text this fragment is part of, or null if it stands alone
     * @param separatorBefore what a reader sees between the block's previous fragment and this one
     *                        (empty for adjacent runs, a space for a line wrap)
     */
    public TextFragment(String text, Channel channel, SourceLocation location, VisibilityAttributes visibility,
                        TextBlock block, String separatorBefore) {
        this.text = text;
        this.channel = channel;
        this.location = location;
        this.visibility = visibility;
        this.block = block;
        this.separatorBefore = separatorBefore;
    }

    public String getText() {
        return text;
    }

    public Channel getChannel() {
        return channel;
    }

    public SourceLocation getLocation() {
        return location;
    }

    public VisibilityAttributes getVisibility() {
        return visibility;
    }

    /** The block this fragment shares with its neighbours, or null if it stands alone. */
    public TextBlock getBlock() {
        return block;
    }

    public String getSeparatorBefore() {
        return separatorBefore;
    }
}
