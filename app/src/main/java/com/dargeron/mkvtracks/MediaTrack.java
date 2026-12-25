package com.dargeron.mkvtracks;

abstract class MediaTrack {
    static final int AUDIO = 2;
    static final int SUBTITLE = 17;

    long number, type;
    String codec = "", name = "", language = "und", languageTag = "";
    boolean forced, isDefault, commentary, hearingImpaired;
    int channels;
    /** Length of the encoded track in bytes, or -1 if the file does not say. */
    long bytes = -1;

    String language() {
        return languageTag.isEmpty() ? language : languageTag;
    }

    boolean isAudio() {
        return type == AUDIO;
    }

    /** The extension that keeps the track in its own format, or null if only .mks can hold it. */
    abstract String nativeExtension();

    boolean supportsSrt() {
        return false;
    }
}
