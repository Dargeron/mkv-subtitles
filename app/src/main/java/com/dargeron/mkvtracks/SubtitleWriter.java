package com.dargeron.mkvtracks;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.InflaterInputStream;

final class SubtitleWriter {
    private static final Pattern VTT_TIMESTAMP = Pattern.compile(
            "<(?:(\\d+):)?(\\d{2}):(\\d{2})\\.(\\d{3})>");
    private static final Pattern ASS_OVERRIDE = Pattern.compile("\\{([^{}]*)\\}");
    private static final Pattern ASS_DRAWING = Pattern.compile("\\\\p(\\d+)");
    private static final Pattern VTT_RUBY_TEXT = Pattern.compile("<rt(?=[.\\s>])[^>]*>.*?</rt>", Pattern.DOTALL);
    private static final Pattern VTT_TAG = Pattern.compile("</?(?:[biu]|c|ruby|rt|v|lang)(?=[.\\s>])[^>]*>");
    private static final Pattern VTT_ENTITY = Pattern.compile("&(amp|lt|gt|lrm|rlm|nbsp);");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n[\\t ]*(?:\\n[\\t ]*)+");
    private static final long DEFAULT_CUE_MS = 2000;
    private final Matroska.Track track;
    private final String extension;
    private final String nativeExtension;
    private final OutputStream output;
    private final List<AssDialogue> dialogues = new ArrayList<>();
    private Cue pending;
    private long index;

    SubtitleWriter(Matroska.Track track, String extension, byte[] privateData, OutputStream output)
            throws IOException {
        this.track = track;
        this.extension = extension;
        this.nativeExtension = track.nativeExtension();
        this.output = output;
        if (isAss()) {
            String script = lines(decode(privateData, 2)).trim();
            if (script.isEmpty()) throw new IOException("The ASS or SSA track is missing its script header.");
            if (!script.contains("[Events]")) {
                String layer = "ssa".equals(extension) ? "Marked" : "Layer";
                script += "\n\n[Events]\nFormat: " + layer
                        + ", Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text";
            }
            write(script + "\n");
        } else if ("vtt".equals(extension)) {
            String header = lines(decode(privateData, 2)).trim();
            write((header.isEmpty() ? "WEBVTT" : header) + "\n\n");
        }
    }

    void packet(long nanos, long durationNanos, byte[] payload, byte[] additions) throws IOException {
        byte[] decoded = decode(payload, 1);
        if ("sup".equals(extension)) {
            writePgs(Math.max(0, Math.round(nanos * 90_000.0 / 1_000_000_000)), decoded);
            return;
        }
        long start = Math.max(0, Math.round(nanos / 1_000_000.0));
        if (pending != null) {
            writeCue(pending, start > pending.start ? start : pending.start + DEFAULT_CUE_MS);
            pending = null;
        }
        Cue cue = new Cue(start, lines(decoded), additions == null ? "" : lines(additions));
        if (durationNanos > 0) {
            long end = Math.max(start + 1, Math.round((nanos + durationNanos) / 1_000_000.0));
            writeCue(cue, end);
        } else {
            pending = cue;
        }
    }

    void finish() throws IOException {
        if (pending != null) writeCue(pending, pending.start + DEFAULT_CUE_MS);
        if ("srt".equals(extension) && !"srt".equals(nativeExtension) && index == 0) {
            throw new IOException("This subtitle track contains no text that can be saved as .srt.");
        }
        dialogues.sort(Comparator.comparingLong(dialogue -> dialogue.readOrder));
        for (AssDialogue dialogue : dialogues) write(dialogue.text);
    }

    boolean usesWebVttAdditions() {
        return "vtt".equals(extension) && "S_TEXT/WEBVTT".equals(track.codec);
    }

    private boolean isAss() {
        return "ass".equals(extension) || "ssa".equals(extension);
    }

    private byte[] decode(byte[] payload, int scope) throws IOException {
        byte[] data = payload;
        for (Matroska.Encoding encoding : track.encodings) {
            if ((encoding.scope & scope) == 0) continue;
            if (encoding.algorithm == 3) {
                int total = encoding.settings.length + data.length;
                if (total > Matroska.MAX_SUBTITLE_BYTES) throw tooLarge();
                byte[] expanded = new byte[total];
                System.arraycopy(encoding.settings, 0, expanded, 0, encoding.settings.length);
                System.arraycopy(data, 0, expanded, encoding.settings.length, data.length);
                data = expanded;
            } else if (encoding.algorithm == 0) {
                try (InflaterInputStream input = new InflaterInputStream(new ByteArrayInputStream(data));
                     ByteArrayOutputStream expanded = new ByteArrayOutputStream()) {
                    byte[] buffer = new byte[8192];
                    int count;
                    while ((count = input.read(buffer)) != -1) {
                        if (count > Matroska.MAX_SUBTITLE_BYTES - expanded.size()) throw tooLarge();
                        expanded.write(buffer, 0, count);
                    }
                    data = expanded.toByteArray();
                }
            }
        }
        return data;
    }

    private static IOException tooLarge() {
        return new IOException("A subtitle packet exceeds the standalone export limit. Try saving as .mks.");
    }

    private static String lines(byte[] data) {
        return new String(data, StandardCharsets.UTF_8).replace("\r\n", "\n").replace('\r', '\n');
    }

    private void writeCue(Cue cue, long end) throws IOException {
        if (isAss()) {
            String[] fields = cue.text.split(",", 3);
            if (fields.length != 3) throw new IOException("An ASS or SSA dialogue packet is incomplete.");
            long readOrder;
            try {
                readOrder = Long.parseLong(fields[0].trim());
            } catch (NumberFormatException e) {
                throw new IOException("An ASS or SSA dialogue packet has an invalid order number.", e);
            }
            String layer = fields[1].trim();
            if (layer.isEmpty()) layer = "0";
            if ("ssa".equals(extension) && !layer.startsWith("Marked=")) layer = "Marked=" + layer;
            dialogues.add(new AssDialogue(readOrder, "Dialogue: " + layer + ',' + assTime(cue.start)
                    + ',' + assTime(Math.max(cue.start + 10, end)) + ',' + fields[2] + "\n"));
        } else if ("vtt".equals(extension)) {
            writeWebVtt(cue, end);
        } else {
            String body = cue.text;
            if (!"srt".equals(nativeExtension)) {
                body = "vtt".equals(nativeExtension) ? webVttText(body) : assText(body);
                body = BLANK_LINES.matcher(body.trim()).replaceAll("\n");
                if (body.isEmpty()) return;
            }
            write(++index + "\n" + time(cue.start, ',') + " --> " + time(end, ',')
                    + "\n" + body + "\n\n");
        }
    }

    private static String assText(String text) throws IOException {
        String[] fields = text.split(",", 9);
        if (fields.length != 9) throw new IOException("An ASS or SSA dialogue packet is incomplete.");
        String dialogue = fields[8];
        StringBuilder body = new StringBuilder(dialogue.length());
        Matcher overrides = ASS_OVERRIDE.matcher(dialogue);
        int start = 0;
        boolean drawing = false;
        while (overrides.find()) {
            if (!drawing) body.append(dialogue, start, overrides.start());
            Matcher mode = ASS_DRAWING.matcher(overrides.group(1));
            while (mode.find()) drawing = !mode.group(1).matches("0+");
            start = overrides.end();
        }
        if (!drawing) body.append(dialogue, start, dialogue.length());
        return body.toString().replace("\\N", "\n").replace("\\n", " ").replace("\\h", "\u00a0");
    }

    private String webVttText(String body) {
        body = webVttPayload(body);
        body = VTT_RUBY_TEXT.matcher(body).replaceAll("");
        body = VTT_TAG.matcher(body).replaceAll("");
        body = VTT_TIMESTAMP.matcher(body).replaceAll("");
        Matcher entities = VTT_ENTITY.matcher(body);
        StringBuffer decoded = new StringBuffer();
        while (entities.find()) {
            String character = switch (entities.group(1)) {
                case "amp" -> "&";
                case "lt" -> "<";
                case "gt" -> ">";
                case "lrm" -> "\u200e";
                case "rlm" -> "\u200f";
                default -> "\u00a0";
            };
            entities.appendReplacement(decoded, character);
        }
        return entities.appendTail(decoded).toString();
    }

    private String webVttPayload(String body) {
        if ("S_TEXT/WEBVTT".equals(track.codec)) return body;
        String[] lines = body.split("\n", 3);
        return lines.length == 3 ? lines[2] : body;
    }

    private void writeWebVtt(Cue cue, long end) throws IOException {
        String settings = "", identifier = "", body = cue.text;
        if ("S_TEXT/WEBVTT".equals(track.codec)) {
            String[] metadata = cue.additions.split("\n", 3);
            settings = metadata[0];
            if (metadata.length > 1) identifier = metadata[1];
            if (metadata.length > 2 && !metadata[2].trim().isEmpty()) write(metadata[2].trim() + "\n\n");
            Matcher timestamps = VTT_TIMESTAMP.matcher(body);
            StringBuffer adjusted = new StringBuffer();
            while (timestamps.find()) {
                long hours = timestamps.group(1) == null ? 0 : Long.parseLong(timestamps.group(1));
                long offset = hours * 3_600_000 + Long.parseLong(timestamps.group(2)) * 60_000
                        + Long.parseLong(timestamps.group(3)) * 1000 + Long.parseLong(timestamps.group(4));
                timestamps.appendReplacement(adjusted, "<" + time(cue.start + offset, '.') + ">");
            }
            body = timestamps.appendTail(adjusted).toString();
        } else {
            String[] lines = body.split("\n", 3);
            if (lines.length == 3) {
                identifier = lines[0];
                settings = lines[1];
                body = lines[2];
            }
        }
        if (!identifier.isEmpty()) write(identifier + "\n");
        write(time(cue.start, '.') + " --> " + time(end, '.')
                + (settings.isEmpty() ? "" : " " + settings) + "\n" + body + "\n\n");
    }

    private void writePgs(long pts, byte[] payload) throws IOException {
        int offset = 0;
        while (offset < payload.length) {
            if (payload.length - offset < 3) throw new IOException("A PGS segment header is incomplete.");
            int size = ((payload[offset + 1] & 255) << 8) | (payload[offset + 2] & 255);
            int length = size + 3;
            if (length > payload.length - offset) throw new IOException("A PGS segment is incomplete.");
            output.write('P');
            output.write('G');
            Matroska.writeBigEndian(output, pts, 4);
            Matroska.writeBigEndian(output, 0, 4);
            output.write(payload, offset, length);
            offset += length;
        }
    }

    private static String time(long ms, char separator) {
        return String.format(Locale.ROOT, "%02d:%02d:%02d%c%03d",
                ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, separator, ms % 1000);
    }

    private static String assTime(long ms) {
        return String.format(Locale.ROOT, "%d:%02d:%02d.%02d",
                ms / 3_600_000, ms / 60_000 % 60, ms / 1000 % 60, ms / 10 % 100);
    }

    private void write(String text) throws IOException {
        output.write(text.getBytes(StandardCharsets.UTF_8));
    }

    private static final class Cue {
        final long start;
        final String text, additions;

        Cue(long start, String text, String additions) {
            this.start = start;
            this.text = text;
            this.additions = additions;
        }
    }

    private static final class AssDialogue {
        final long readOrder;
        final String text;

        AssDialogue(long readOrder, String text) {
            this.readOrder = readOrder;
            this.text = text;
        }
    }
}
