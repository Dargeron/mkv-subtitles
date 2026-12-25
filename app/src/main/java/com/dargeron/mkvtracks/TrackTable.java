package com.dargeron.mkvtracks;

import android.content.Context;
import android.content.res.ColorStateList;
import android.text.TextUtils;
import android.view.LayoutInflater;
import android.view.View;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.CompoundButton;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/** The list of audio and subtitle tracks. */
final class TrackTable {
    interface Listener {
        void save(MediaTrack track);
    }

    private final Context context;
    private final LinearLayout table;
    private final ExtractionSession session;
    private final Listener listener;
    private final boolean wide;
    private final List<Section> sections = new ArrayList<>();
    private VideoSource shown;

    TrackTable(LinearLayout table, ExtractionSession session, boolean wide, Listener listener) {
        context = table.getContext();
        this.table = table;
        this.session = session;
        this.wide = wide;
        this.listener = listener;
        table.setBackground(new FilmStrip(context, context.getColor(R.color.label)));
    }

    /** Returns true if the rows were built anew. */
    boolean show(VideoSource video) {
        boolean rebuild = video != shown;
        if (rebuild) {
            shown = video;
            table.removeAllViews();
            sections.clear();
            addSection(true);
            addSection(false);
            addNotes(video);
        }
        for (Section section : sections) section.update();
        return rebuild;
    }

    private void addSection(boolean audio) {
        List<MediaTrack> tracks = session.tracks(audio);
        if (!tracks.isEmpty()) sections.add(new Section(tracks, audio));
    }

    private void addNotes(VideoSource video) {
        if (video.tracks.isEmpty()) {
            addNote(context.getString(video.matroska == null ? R.string.no_mp4_tracks : R.string.no_tracks));
        }
        if (video.unsupportedSubtitles > 0) {
            addNote(context.getResources().getQuantityString(R.plurals.mp4_subtitles,
                    video.unsupportedSubtitles, video.unsupportedSubtitles));
        }
        View space = new View(context);
        table.addView(space, new LinearLayout.LayoutParams(1, dp(24)));
    }

    private void addNote(String text) {
        TextView note = new TextView(new android.view.ContextThemeWrapper(context, R.style.Text), null, 0, R.style.Text);
        note.setText(text);
        note.setTextColor(context.getColor(R.color.ink_soft));
        int left = context.getResources().getDimensionPixelSize(R.dimen.film) + dp(20);
        note.setPadding(left, dp(20), dp(20), 0);
        table.addView(note);
    }

    private int dp(int size) {
        return Math.round(size * context.getResources().getDisplayMetrics().density);
    }

    private static void setText(TextView view, String text) {
        // Setting the same text again would lay out the row, and make a screen reader repeat it.
        if (!TextUtils.equals(view.getText(), text)) view.setText(text);
        view.setVisibility(text.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private static void setChecked(CompoundButton box, boolean checked, CompoundButton.OnCheckedChangeListener listener) {
        box.setOnCheckedChangeListener(null);
        box.setChecked(checked);
        box.setOnCheckedChangeListener(listener);
    }

    private final class Section {
        private final List<MediaTrack> tracks;
        private final List<Row> rows = new ArrayList<>();
        private final CheckBox markAll;
        private final RadioGroup formats;
        private final TextView help;

        Section(List<MediaTrack> tracks, boolean audio) {
            this.tracks = tracks;
            View heading = LayoutInflater.from(context).inflate(R.layout.section, table, false);
            table.addView(heading);
            TextView title = heading.findViewById(R.id.section_title);
            title.setText(audio ? R.string.audio : R.string.subtitles);
            TextView count = heading.findViewById(R.id.section_count);
            count.setText(String.format(Locale.getDefault(), "%d", tracks.size()));
            count.setContentDescription(context.getResources().getQuantityString(R.plurals.track_count,
                    tracks.size(), tracks.size()));
            markAll = heading.findViewById(R.id.mark_all);
            markAll.setContentDescription(context.getString(audio ? R.string.mark_all_audio : R.string.mark_all_subtitles));
            // One track has a mark of its own. A second one with the same effect would only confuse.
            markAll.setVisibility(tracks.size() > 1 ? View.VISIBLE : View.INVISIBLE);
            formats = heading.findViewById(R.id.formats);
            help = heading.findViewById(R.id.format_help);
            heading.findViewById(R.id.format_row).setVisibility(audio ? View.GONE : View.VISIBLE);
            if (!audio) offerFormats();
            for (MediaTrack track : tracks) rows.add(new Row(track));
        }

        private void offerFormats() {
            List<Formats.Choice> choices = Formats.choices(tracks);
            boolean imagesOnly = true;
            for (MediaTrack track : tracks) imagesOnly &= Formats.isImage(track);
            for (Formats.Choice choice : Formats.Choice.values()) {
                RadioButton button = button(choice);
                button.setVisibility(choices.contains(choice) ? View.VISIBLE : View.GONE);
                button.setOnClickListener(view -> session.choose(choice));
            }
            // Without text tracks the first choice stands for the image format.
            if (imagesOnly) button(Formats.Choice.SRT).setText(R.string.format_original);
        }

        private RadioButton button(Formats.Choice choice) {
            switch (choice) {
                case SRT: return formats.findViewById(R.id.format_srt);
                case ORIGINAL: return formats.findViewById(R.id.format_original);
                default: return formats.findViewById(R.id.format_mks);
            }
        }

        void update() {
            boolean idle = session.job() == null;
            boolean all = true;
            for (MediaTrack track : tracks) all &= session.isMarked(track);
            setChecked(markAll, all, (box, checked) -> session.mark(tracks, checked));
            markAll.setEnabled(idle);
            markAll.setAlpha(idle ? 1f : 0.45f);
            formats.setAlpha(idle ? 1f : 0.45f);
            if (!tracks.get(0).isAudio()) updateFormats(idle);
            for (Row row : rows) row.update(idle);
        }

        private void updateFormats(boolean idle) {
            Formats.Choice choice = Formats.equivalent(tracks, session.choice());
            for (Formats.Choice each : Formats.Choice.values()) {
                button(each).setChecked(each == choice);
                button(each).setEnabled(idle);
            }
            boolean text = false;
            for (MediaTrack track : tracks) text |= track.supportsSrt();
            int message = choice == Formats.Choice.MKS ? R.string.help_mks
                    : !text ? R.string.help_sup
                    : choice == Formats.Choice.SRT ? R.string.help_srt : R.string.help_original;
            setText(help, context.getString(message));
        }
    }

    private final class Row {
        private final MediaTrack track;
        private final String spokenName, spokenDetails;
        private final View row;
        private final CheckBox mark;
        private final TextView extension;
        private final ImageView icon;

        Row(MediaTrack track) {
            this.track = track;
            View view = LayoutInflater.from(context).inflate(wide ? R.layout.track_wide : R.layout.track, table, false);
            table.addView(view);
            row = view.findViewById(R.id.row);
            mark = view.findViewById(R.id.mark);
            extension = view.findViewById(R.id.extension);
            icon = view.findViewById(R.id.save_icon);
            ((FilmFrame) view.findViewById(R.id.film)).show(track);

            Languages.Name language = Languages.of(track.language());
            TextView own = view.findViewById(R.id.language);
            own.setTextLocale(language.locale);
            setText(own, language.own);
            setText(view.findViewById(R.id.language_english), language.english);
            String name = track.name.isEmpty() ? context.getString(R.string.track_number, track.number) : track.name;
            setText(view.findViewById(R.id.name), name);
            String format = Formats.describe(track);
            String flags = flags();
            if (wide) {
                setText(view.findViewById(R.id.codec), format);
                TextView notes = view.findViewById(R.id.flags);
                setText(notes, flags.isEmpty() ? "" : flags.substring(0, 1).toUpperCase(Locale.ROOT) + flags.substring(1));
                // The column keeps its width, so that the others stay in line.
                notes.setVisibility(View.VISIBLE);
            } else {
                setText(view.findViewById(R.id.codec), flags.isEmpty() ? format : format + ", " + flags);
                if (track.name.isEmpty()) view.findViewById(R.id.name).setVisibility(View.GONE);
            }

            spokenName = language.spoken() + ", " + name;
            spokenDetails = flags.isEmpty() ? format : format + ", " + flags;
            mark.setContentDescription(context.getString(R.string.mark_track, spokenName));
            row.setOnClickListener(clicked -> {
                if (session.marked().isEmpty()) listener.save(track);
                else session.mark(List.of(track), !session.isMarked(track));
            });
            row.setOnLongClickListener(clicked -> {
                session.mark(List.of(track), !session.isMarked(track));
                return true;
            });
            row.setAccessibilityDelegate(new View.AccessibilityDelegate() {
                @Override
                public void onInitializeAccessibilityNodeInfo(View host, AccessibilityNodeInfo info) {
                    super.onInitializeAccessibilityNodeInfo(host, info);
                    info.setClassName(Button.class.getName());
                }
            });
        }

        private String flags() {
            List<String> flags = new ArrayList<>();
            if (track.isDefault) flags.add(context.getString(R.string.flag_default));
            if (track.forced) flags.add(context.getString(R.string.flag_forced));
            if (track.commentary) flags.add(context.getString(R.string.flag_commentary));
            if (track.hearingImpaired) flags.add(context.getString(R.string.flag_hearing_impaired));
            return String.join(", ", flags);
        }

        void update(boolean idle) {
            boolean marked = session.isMarked(track);
            boolean marking = !session.marked().isEmpty();
            Job job = session.job();
            Job.Item item = job == null ? null : job.item(track.number);
            String type = item != null ? item.extension : Formats.extension(track, session.choice());
            boolean saved = session.savedName(track) != null || (item != null && item.state == Job.State.SAVED);

            row.setActivated(marked);
            row.setEnabled(idle);
            // While saving, the rows that are not part of the job step back.
            row.setAlpha(idle || item != null ? 1f : 0.45f);
            setChecked(mark, marked, (box, checked) -> session.mark(List.of(track), checked));
            mark.setEnabled(idle);
            setText(extension, "." + type);
            icon.setImageResource(saved ? R.drawable.ic_done : R.drawable.ic_save);
            int color = context.getColor(saved ? R.color.done : R.color.ink);
            icon.setImageTintList(ColorStateList.valueOf(color));
            // With tracks marked, a tap marks another one instead of saving it.
            icon.setVisibility(saved || !marking || item != null ? View.VISIBLE : View.INVISIBLE);
            String description = (marking ? context.getString(R.string.mark_track, spokenName)
                    : context.getString(R.string.save_track, spokenName, type)) + ". " + spokenDetails;
            if (session.savedName(track) != null) {
                description += ". " + context.getString(R.string.saved_track, session.savedName(track));
            }
            if (!TextUtils.equals(row.getContentDescription(), description)) row.setContentDescription(description);
        }
    }

    /** Whether there is room for separate columns. */
    static boolean isWide(Context context, int widthDp) {
        float scale = context.getResources().getConfiguration().fontScale;
        return widthDp / Math.max(1f, scale) >= 700;
    }
}
