package com.dargeron.mkvtracks;

abstract class MediaTrack {
    static final int AUDIO = 2;
    static final int SUBTITLE = 17;

    long number, type;
    String codec = "", name = "", language = "und", languageTag = "";
    boolean forced, isDefault;

    String language() {
        return languageTag.isEmpty() ? language : languageTag;
    }

    abstract String nativeExtension();

    boolean supportsSrt() {
        return false;
    }
}
