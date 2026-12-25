package com.dargeron.mkvtracks;

import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.MissingResourceException;

/** Names of languages, in the language itself and in English. */
final class Languages {
    /** Older Matroska files use the bibliographic codes, which Java does not know. */
    private static final String[] BIBLIOGRAPHIC = {
        "alb", "sq", "arm", "hy", "baq", "eu", "bur", "my", "chi", "zh", "cze", "cs", "dut", "nl",
        "fre", "fr", "geo", "ka", "ger", "de", "gre", "el", "ice", "is", "mac", "mk", "mao", "mi",
        "may", "ms", "per", "fa", "rum", "ro", "slo", "sk", "tib", "bo", "wel", "cy"
    };
    private static final Map<String, String> SHORT_CODES = new HashMap<>();

    static {
        for (String code : Locale.getISOLanguages()) {
            if (code.length() != 2) continue;
            try {
                SHORT_CODES.put(new Locale(code).getISO3Language(), code);
            } catch (MissingResourceException ignored) {
                // This language has no three-letter code.
            }
        }
        for (int i = 0; i < BIBLIOGRAPHIC.length; i += 2) SHORT_CODES.put(BIBLIOGRAPHIC[i], BIBLIOGRAPHIC[i + 1]);
    }

    static final class Name {
        /** The name to show large: the language's own, or a plain description if it is not known. */
        final String own;
        /** The English name, or an empty string if it would only repeat the other one. */
        final String english;
        /** For choosing the right Chinese, Japanese or Korean letter shapes. */
        final Locale locale;

        Name(String own, String english, Locale locale) {
            this.own = own;
            this.english = own.equalsIgnoreCase(english) ? "" : english;
            this.locale = locale;
        }

        String spoken() {
            return english.isEmpty() ? own : english;
        }
    }

    static Name of(String code) {
        Locale locale = Locale.forLanguageTag(code.trim().replace('_', '-'));
        String language = locale.getLanguage();
        String known = SHORT_CODES.get(language);
        if (known != null) {
            language = known;
            locale = new Locale.Builder().setLanguage(known).setScript(locale.getScript())
                    .setRegion(locale.getCountry()).build();
        }
        switch (language) {
            case "":
            case "und":
            case "mis": return new Name("Language not given", "", Locale.ROOT);
            case "mul": return new Name("Several languages", "", Locale.ROOT);
            case "zxx": return new Name("No language", "", Locale.ROOT);
            case "cmn": return new Name("普通话", "Mandarin", Locale.SIMPLIFIED_CHINESE);
            case "yue": return new Name("粵語", "Cantonese", Locale.TRADITIONAL_CHINESE);
            case "zh": return chinese(locale);
            default: break;
        }
        String own = locale.getDisplayName(locale);
        String english = locale.getDisplayName(Locale.ENGLISH);
        if (own.isEmpty()) own = code;
        // Many languages write their own name in lower case. At the start of a row it needs a capital.
        own = own.substring(0, 1).toUpperCase(locale) + own.substring(1);
        return new Name(own, english, locale);
    }

    private static Name chinese(Locale locale) {
        switch (locale.getCountry()) {
            case "TW": return new Name("繁體中文（台灣）", "Chinese, Taiwan", Locale.TRADITIONAL_CHINESE);
            case "HK": return new Name("繁體中文（香港）", "Chinese, Hong Kong", Locale.TRADITIONAL_CHINESE);
            case "CN":
            case "SG": return new Name("简体中文", "Simplified Chinese", Locale.SIMPLIFIED_CHINESE);
            default: break;
        }
        if ("Hant".equals(locale.getScript())) {
            return new Name("繁體中文", "Traditional Chinese", Locale.TRADITIONAL_CHINESE);
        }
        if ("Hans".equals(locale.getScript())) {
            return new Name("简体中文", "Simplified Chinese", Locale.SIMPLIFIED_CHINESE);
        }
        return new Name("中文", "Chinese", Locale.SIMPLIFIED_CHINESE);
    }

    private Languages() {}
}
