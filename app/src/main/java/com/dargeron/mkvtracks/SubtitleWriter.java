package com.dargeron.mkvtracks;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.InflaterInputStream;

/** Turns the packets of one subtitle track into a standalone subtitle file. */
final class SubtitleWriter {
    private static final Pattern VTT_TIMESTAMP = Pattern.compile(
            "<(?:(\\d{1,6}):)?(\\d{2}):(\\d{2})\\.(\\d{3})>");
    private static final Pattern ASS_OVERRIDE = Pattern.compile("\\{([^{}]*)\\}");
    private static final Pattern ASS_DRAWING = Pattern.compile("\\\\p(\\d+)");
    private static final Pattern VTT_RUBY_TEXT = Pattern.compile("<rt(?=[.\\s>])[^>]*>.*?</rt>", Pattern.DOTALL);
    private static final Pattern VTT_TAG = Pattern.compile("</?(?:[biu]|c|ruby|rt|v|lang)(?=[.\\s>])[^>]*>");
    private static final Pattern VTT_ENTITY = Pattern.compile("&(amp|lt|gt|lrm|rlm|nbsp);");
    private static final Pattern BLANK_LINES = Pattern.compile("\\n[\\t ]*(?:\\n[\\t ]*)+");
    private static final Pattern EVENTS = Pattern.compile("(?im)^[ \\t]*\\[events\\][^\\n]*(?:\\n|$)");
    private static final Pattern EVENT_FORMAT = Pattern.compile("(?im)^[ \\t]*format[ \\t]*:([^\\n]*)(?:\\n|$)");
    private static final String ASS_FIELDS = "Layer, Start, End, Style, Name, MarginL, MarginR, MarginV, Effect, Text";
    private static final int ASS_BLOCK_FIELDS = 9;
    private static final long DEFAULT_CUE_MS = 2000;
    private static final long MAX_DIALOGUE_BYTES = 48L * 1024 * 1024;

    private final Matroska.Track track;
    private final String extension;
    private final String nativeExtension;
    private final OutputStream output;
    private final List<AssDialogue> dialogues = new ArrayList<>();
    /** Names of the fields in each Dialogue line, as the script's own Format line orders them. */
    private String[] assFields = new String[0];
    private String afterEvents = "";
    private Charset afterCharset = StandardCharsets.UTF_8;
    private long dialogueBytes, lastReadOrder;
    private Cue pending;
    private long index;

    SubtitleWriter(Matroska.Track track, String extension, byte[] privateData, OutputStream output)
            throws IOException {
        this.track = track;
        this.extension = extension;
        this.nativeExtension = track.nativeExtension();
        this.output = output;
        if (isAss()) {
            writeAssHeader(new Text(decode(privateData, 2)));
        } else if ("vtt".equals(extension)) {
            Text header = new Text(decode(privateData, 2));
            String value = header.value.trim();
            write((value.isEmpty() ? "WEBVTT" : value) + "\n\n", header.charset);
        }
    }

    /** Writes the script up to its list of events, whose fields can be in any order. */
    private void writeAssHeader(Text header) throws IOException {
        String script = header.value.trim();
        if (script.isEmpty()) throw new MediaException("This track has lost its style header. Save it as .mks or .srt instead.");
        String standard = "ssa".equals(extension) ? ASS_FIELDS.replace("Layer", "Marked") : ASS_FIELDS;
        Matcher events = EVENTS.matcher(script);
        String before = script + "\n\n[Events]\n";
        String format = "Format: " + standard + "\n";
        assFields = fieldNames(standard);
        if (events.find()) {
            before = script.substring(0, events.end());
            if (!before.endsWith("\n")) before += "\n";
            afterEvents = script.substring(events.end());
            int nextSection = afterEvents.indexOf("\n[");
            Matcher order = EVENT_FORMAT.matcher(afterEvents);
            if (order.find() && (nextSection < 0 || order.start() < nextSection)) {
                String[] names = fieldNames(order.group(1));
                List<String> known = Arrays.asList(names);
                if (known.contains("start") && known.contains("end") && names[names.length - 1].equals("text")) {
                    assFields = names;
                    format = order.group().trim() + "\n";
                }
                afterEvents = afterEvents.substring(0, order.start()) + afterEvents.substring(order.end());
            }
        }
        write(before + format, header.charset);
        if (!afterEvents.trim().isEmpty()) afterEvents = "\n" + afterEvents.trim() + "\n";
        else afterEvents = "";
        afterCharset = header.charset;
    }

    private static String[] fieldNames(String list) {
        String[] names = list.split(",");
        for (int i = 0; i < names.length; i++) names[i] = names[i].trim().toLowerCase(Locale.ROOT);
        return names;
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
        Cue cue = new Cue(start, new Text(decoded), additions == null ? "" : new Text(additions).value);
        if (durationNanos > 0) {
            long end = Math.max(start + 1, Math.round((nanos + durationNanos) / 1_000_000.0));
            writeCue(cue, end);
        } else {
            pending = cue;
        }
    }

    void finish() throws IOException {
        if (pending != null) writeCue(pending, pending.start + DEFAULT_CUE_MS);
        if ("srt".equals(extension) && index == 0) {
            throw new MediaException("This track has no text to save as .srt.");
        }
        dialogues.sort(Comparator.comparingLong(dialogue -> dialogue.readOrder));
        for (AssDialogue dialogue : dialogues) output.write(dialogue.line);
        write(afterEvents, afterCharset);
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
                if (total > EbmlReader.MAX_PAYLOAD) throw tooLarge();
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
                        if (count > EbmlReader.MAX_PAYLOAD - expanded.size()) throw tooLarge();
                        expanded.write(buffer, 0, count);
                    }
                    data = expanded.toByteArray();
                }
            }
        }
        return data;
    }

    private static IOException tooLarge() {
        return new MediaException("This track is too large to convert on this device. Save it as .mks instead.");
    }

    private void writeCue(Cue cue, long end) throws IOException {
        if (isAss()) {
            addDialogue(cue, end);
        } else if ("vtt".equals(extension)) {
            writeWebVtt(cue, end);
        } else {
            String body = cue.text.value;
            if ("vtt".equals(nativeExtension)) body = webVttText(body).trim();
            else if (!"srt".equals(nativeExtension)) body = assText(body).trim();
            body = withoutBlankLines(body);
            // An empty packet only marks the end of the one before.
            if (body.trim().isEmpty()) return;
            write(++index + "\n" + time(cue.start, ',') + " --> " + time(end, ',')
                    + "\n" + body + "\n\n", cue.text.charset);
        }
    }

    /** A blank line would end the cue early and turn the rest of it into garbage. */
    private static String withoutBlankLines(String body) {
        int start = 0, end = body.length();
        while (start < end && body.charAt(start) == '\n') start++;
        while (end > start && body.charAt(end - 1) == '\n') end--;
        return BLANK_LINES.matcher(body.substring(start, end)).replaceAll("\n");
    }

    private void addDialogue(Cue cue, long end) throws IOException {
        String text = withoutBlankLines(cue.text.value).replace("\n", "\\N");
        String[] fields = text.split(",", ASS_BLOCK_FIELDS);
        if (fields.length < 3) throw new MediaException("This track has a line that is not valid ASS. Save it as .mks instead.");
        try {
            lastReadOrder = Long.parseLong(fields[0].trim());
        } catch (NumberFormatException error) {
            // Without its own number, a line stays next to the one before it.
        }
        String start = assTime(cue.start);
        String finish = assTime(Math.max(cue.start + 10, end));
        StringBuilder line = new StringBuilder(text.length() + 40).append("Dialogue: ");
        if (fields.length < ASS_BLOCK_FIELDS) {
            line.append(layer(fields[1], assFields[0])).append(',').append(start).append(',').append(finish);
            for (int i = 2; i < fields.length; i++) line.append(',').append(fields[i]);
        } else {
            for (int i = 0; i < assFields.length; i++) {
                if (i > 0) line.append(',');
                switch (assFields[i]) {
                    case "layer":
                    case "marked": line.append(layer(fields[1], assFields[i])); break;
                    case "start": line.append(start); break;
                    case "end": line.append(finish); break;
                    case "style": line.append(fields[2]); break;
                    case "name":
                    case "actor": line.append(fields[3]); break;
                    case "marginl": line.append(fields[4]); break;
                    case "marginr": line.append(fields[5]); break;
                    case "marginv": line.append(fields[6]); break;
                    case "effect": line.append(fields[7]); break;
                    case "text": line.append(fields[8]); break;
                    default: break;
                }
            }
        }
        AssDialogue dialogue = new AssDialogue(lastReadOrder,
                line.append('\n').toString().getBytes(cue.text.charset));
        dialogueBytes += dialogue.line.length;
        if (dialogueBytes > MAX_DIALOGUE_BYTES) throw tooLarge();
        dialogues.add(dialogue);
    }

    private static String layer(String value, String field) {
        String layer = value.trim();
        if (layer.isEmpty()) layer = "0";
        return field.equals("marked") && !layer.startsWith("Marked=") ? "Marked=" + layer : layer;
    }

    private static String assText(String text) throws IOException {
        String[] fields = text.split(",", ASS_BLOCK_FIELDS);
        if (fields.length != ASS_BLOCK_FIELDS) throw new MediaException("This track has a line that is not valid ASS. Save it as .mks instead.");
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
        String settings = "", identifier = "", body = cue.text.value;
        if ("S_TEXT/WEBVTT".equals(track.codec)) {
            String[] metadata = cue.additions.split("\n", 3);
            settings = metadata[0];
            if (metadata.length > 1) identifier = metadata[1];
            if (metadata.length > 2 && !metadata[2].trim().isEmpty()) write(metadata[2].trim() + "\n\n", cue.text.charset);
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
        write((identifier.isEmpty() ? "" : identifier + "\n")
                + time(cue.start, '.') + " --> " + time(end, '.')
                + (settings.isEmpty() ? "" : " " + settings)
                + "\n" + withoutBlankLines(body) + "\n\n", cue.text.charset);
    }

    private void writePgs(long pts, byte[] payload) throws IOException {
        int offset = 0;
        while (offset < payload.length) {
            if (payload.length - offset < 3) throw new MediaException("This track has a damaged image. Save it as .mks instead.");
            int size = ((payload[offset + 1] & 255) << 8) | (payload[offset + 2] & 255);
            int length = size + 3;
            if (length > payload.length - offset) throw new MediaException("This track has a damaged image. Save it as .mks instead.");
            output.write('P');
            output.write('G');
            MkvWriter.writeBigEndian(output, pts, 4);
            MkvWriter.writeBigEndian(output, 0, 4);
            output.write(payload, offset, length);
            offset += length;
        }
    }

    private static String time(long ms, char separator) {
        StringBuilder text = new StringBuilder(12);
        digits(text, ms / 3_600_000, 2).append(':');
        digits(text, ms / 60_000 % 60, 2).append(':');
        digits(text, ms / 1000 % 60, 2).append(separator);
        return digits(text, ms % 1000, 3).toString();
    }

    /** ASS times have hundredths of a second. */
    private static String assTime(long ms) {
        long hundredths = (ms + 5) / 10;
        StringBuilder text = new StringBuilder(10).append(hundredths / 360_000).append(':');
        digits(text, hundredths / 6000 % 60, 2).append(':');
        digits(text, hundredths / 100 % 60, 2).append('.');
        return digits(text, hundredths % 100, 2).toString();
    }

    /** String.format is slow enough on a tablet to notice in a track with many lines. */
    private static StringBuilder digits(StringBuilder text, long value, int width) {
        String number = Long.toString(value);
        for (int i = number.length(); i < width; i++) text.append('0');
        return text.append(number);
    }

    private void write(String text, Charset charset) throws IOException {
        output.write(text.getBytes(charset));
    }

    /**
     * Subtitle text with uniform line breaks. Matroska text is meant to be UTF-8, but some files carry
     * other encodings, such as GBK. Those bytes pass through unchanged instead of turning into replacement marks.
     */
    private static final class Text {
        final String value;
        final Charset charset;

        Text(byte[] data) {
            Charset used = StandardCharsets.UTF_8;
            String text;
            try {
                text = used.newDecoder().decode(ByteBuffer.wrap(data)).toString();
            } catch (CharacterCodingException error) {
                used = StandardCharsets.ISO_8859_1;
                text = new String(data, used);
            }
            charset = used;
            value = text.replace("\r\n", "\n").replace('\r', '\n').replace("\0", "");
        }
    }

    private static final class Cue {
        final long start;
        final Text text;
        final String additions;

        Cue(long start, Text text, String additions) {
            this.start = start;
            this.text = text;
            this.additions = additions;
        }
    }

    private static final class AssDialogue {
        final long readOrder;
        final byte[] line;

        AssDialogue(long readOrder, byte[] line) {
            this.readOrder = readOrder;
            this.line = line;
        }
    }
}
