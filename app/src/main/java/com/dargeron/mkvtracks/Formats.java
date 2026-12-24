package com.dargeron.mkvtracks;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/** What tracks contain, in words, and the file formats that they can be saved in. */
final class Formats {
    /** How to save subtitles. A choice that a track cannot use falls back to the next one. */
    enum Choice { SRT, ORIGINAL, MKS }

    static String extension(MediaTrack track, Choice choice) {
        String original = track.nativeExtension();
        if (track.isAudio()) return original;
        if (choice == Choice.MKS || original == null) return "mks";
        return choice == Choice.SRT && track.supportsSrt() ? "srt" : original;
    }

    /** The choices that lead to different files for at least one of the tracks. */
    static List<Choice> choices(List<? extends MediaTrack> tracks) {
        List<Choice> result = new ArrayList<>();
        Set<List<String>> outcomes = new HashSet<>();
        for (Choice choice : Choice.values()) {
            List<String> outcome = outcome(tracks, choice);
            if (!outcome.isEmpty() && outcomes.add(outcome)) result.add(choice);
        }
        return result;
    }

    /** The one of {@link #choices} that has the same effect as the given one. */
    static Choice equivalent(List<? extends MediaTrack> tracks, Choice wanted) {
        for (Choice choice : choices(tracks)) {
            if (outcome(tracks, choice).equals(outcome(tracks, wanted))) return choice;
        }
        return wanted;
    }

    private static List<String> outcome(List<? extends MediaTrack> tracks, Choice choice) {
        List<String> result = new ArrayList<>();
        for (MediaTrack track : tracks) if (!track.isAudio()) result.add(extension(track, choice));
        return result;
    }

    static boolean isImage(MediaTrack track) {
        return !track.isAudio() && (track.codec.startsWith("S_HDMV/PGS") || track.codec.startsWith("S_VOBSUB")
                || track.codec.startsWith("S_DVBSUB") || track.codec.startsWith("S_IMAGE"));
    }

    private static boolean isText(MediaTrack track) {
        return track.supportsSrt() || track.codec.startsWith("S_TEXT/") || track.codec.startsWith("D_WEBVTT")
                || track.codec.equals("S_HDMV/TEXTST");
    }

    /** The codec's usual name, for Matroska codec IDs and for the MIME types of MP4 tracks. */
    static String codec(MediaTrack track) {
        String codec = track.codec;
        switch (codec) {
            case "S_TEXT/UTF8":
            case "S_TEXT/ASCII": return "SubRip";
            case "S_TEXT/ASS": return "ASS";
            case "S_TEXT/SSA": return "SSA";
            case "S_HDMV/PGS": return "PGS";
            case "S_HDMV/TEXTST": return "Blu-ray text";
            case "S_VOBSUB": return "VobSub";
            case "S_DVBSUB": return "DVB";
            case "S_TEXT/USF": return "USF";
            case "audio/ac3": return "AC-3";
            case "audio/eac3":
            case "audio/eac3-joc": return "E-AC-3";
            case "audio/mp4a-latm": return "AAC";
            case "audio/mpeg": return "MP3";
            case "audio/ac4": return "AC-4";
            case "audio/alac": return "ALAC";
            case "audio/raw": return "PCM";
            default: break;
        }
        if (codec.contains("WEBVTT")) return "WebVTT";
        if (codec.startsWith("A_AAC")) return "AAC";
        if (codec.startsWith("A_AC3")) return "AC-3";
        if (codec.startsWith("A_EAC3")) return "E-AC-3";
        if (codec.startsWith("A_DTS")) return "DTS";
        if (codec.startsWith("A_PCM")) return "PCM";
        if (codec.equals("A_MPEG/L3")) return "MP3";
        if (codec.equals("A_MPEG/L2")) return "MP2";
        if (codec.equals("A_VORBIS")) return "Vorbis";
        if (codec.equals("A_OPUS")) return "Opus";
        String plain = codec.replaceFirst("^(A_|S_|D_|audio/)", "");
        return plain.isEmpty() ? "Unknown format" : plain.toUpperCase(Locale.ROOT);
    }

    /** Speaker layout for audio, or whether subtitles are text or pictures. */
    static String kind(MediaTrack track) {
        if (!track.isAudio()) return isImage(track) ? "Images" : isText(track) ? "Text" : "";
        switch (track.channels) {
            case 0: return "";
            case 1: return "Mono";
            case 2: return "Stereo";
            case 6: return "5.1";
            case 8: return "7.1";
            default: return track.channels + " channels";
        }
    }

    /** Codec and, where it says something more, the kind. */
    static String describe(MediaTrack track) {
        String kind = kind(track);
        return kind.isEmpty() || (!track.isAudio() && !isImage(track)) ? codec(track)
                : codec(track) + ", " + (track.isAudio() ? kind : kind.toLowerCase(Locale.ROOT));
    }

    private Formats() {}
}
