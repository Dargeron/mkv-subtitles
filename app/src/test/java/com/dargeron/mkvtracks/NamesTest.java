package com.dargeron.mkvtracks;

import static org.junit.Assert.assertEquals;

import org.junit.Test;

import java.util.List;

public class NamesTest {
    private static String names(String code) {
        Languages.Name name = Languages.of(code);
        return name.own + "|" + name.english;
    }

    @Test
    public void languagesInTheirOwnScript() {
        assertEquals("中文|Chinese", names("chi"));
        assertEquals("中文|Chinese", names("zho"));
        assertEquals("中文|Chinese", names("zh"));
        assertEquals("简体中文|Simplified Chinese", names("zh-Hans"));
        assertEquals("繁體中文（台灣）|Chinese, Taiwan", names("zh-Hant-TW"));
        assertEquals("粵語|Cantonese", names("yue"));
        assertEquals("English|", names("eng"));
        assertEquals("Français|French", names("fre"));
        assertEquals("Français|French", names("fra"));
        assertEquals("日本語|Japanese", names("jpn"));
        assertEquals("Español|Spanish", names("spa"));
        assertEquals("Language not given|", names("und"));
        assertEquals("Language not given|", names(""));
    }

    @Test
    public void strangeCodesDoNotFail() {
        for (String code : new String[] { "x", "???", "english", "zh_CN", "qaa", "-", "a-b-c-d", "\u4e2d" }) names(code);
    }

    private static Matroska.Track track(String codec, long type) {
        Matroska.Track track = new Matroska.Track();
        track.codec = codec;
        track.type = type;
        return track;
    }

    @Test
    public void onlyFormatsThatDifferAreOffered() {
        MediaTrack srt = track("S_TEXT/UTF8", 17), ass = track("S_TEXT/ASS", 17), pgs = track("S_HDMV/PGS", 17),
                vobsub = track("S_VOBSUB", 17), audio = track("A_AC3", 2);
        assertEquals(List.of(Formats.Choice.SRT, Formats.Choice.MKS), Formats.choices(List.of(srt, audio)));
        assertEquals(List.of(Formats.Choice.values()), Formats.choices(List.of(srt, ass)));
        assertEquals(List.of(Formats.Choice.SRT), Formats.choices(List.of(vobsub)));
        assertEquals(List.of(), Formats.choices(List.of(audio)));
        assertEquals(Formats.Choice.SRT, Formats.equivalent(List.of(srt), Formats.Choice.ORIGINAL));
        assertEquals("srt", Formats.extension(ass, Formats.Choice.SRT));
        assertEquals("ass", Formats.extension(ass, Formats.Choice.ORIGINAL));
        assertEquals("sup", Formats.extension(pgs, Formats.Choice.SRT));
        assertEquals("mks", Formats.extension(vobsub, Formats.Choice.SRT));
        assertEquals("mka", Formats.extension(audio, Formats.Choice.MKS));
    }
}
