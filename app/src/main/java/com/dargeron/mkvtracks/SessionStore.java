package com.dargeron.mkvtracks;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/** The part of the session that has to survive the end of the process. */
final class SessionStore {
    private final SharedPreferences preferences;

    Uri video;
    String videoName;
    /** Local copy of a video that Android could only deliver as a stream. */
    File copy;
    final Set<Long> marks = new TreeSet<>();
    final Map<Long, String> saved = new TreeMap<>();
    Formats.Choice choice = Formats.Choice.SRT;
    Uri lastFolder;
    Notice notice;
    /** A save that had not finished when the process ended. */
    Job unfinished;

    SessionStore(Context context) {
        preferences = context.getSharedPreferences("session", Context.MODE_PRIVATE);
        try {
            load();
        } catch (JSONException | IllegalArgumentException error) {
            // Written by another version. Start afresh.
            preferences.edit().clear().apply();
        }
    }

    private void load() throws JSONException {
        choice = Formats.Choice.valueOf(preferences.getString("choice", Formats.Choice.SRT.name()));
        String folder = preferences.getString("folder", null);
        lastFolder = folder == null ? null : Uri.parse(folder);
        String job = preferences.getString("job", null);
        if (job != null) unfinished = Job.fromJson(new JSONObject(job));
        String text = preferences.getString("state", null);
        if (text == null) return;
        JSONObject state = new JSONObject(text);
        video = Job.uri(state, "video");
        videoName = state.optString("name");
        String path = state.optString("copy");
        copy = path.isEmpty() ? null : new File(path);
        JSONArray marked = state.getJSONArray("marks");
        for (int i = 0; i < marked.length(); i++) marks.add(marked.getLong(i));
        JSONArray names = state.getJSONArray("saved");
        for (int i = 0; i < names.length(); i++) {
            JSONObject entry = names.getJSONObject(i);
            saved.put(entry.getLong("track"), entry.getString("name"));
        }
        if (state.has("notice")) notice = Notice.fromJson(state.getJSONObject("notice"));
    }

    void write() {
        try {
            JSONArray names = new JSONArray();
            for (Map.Entry<Long, String> entry : saved.entrySet()) {
                names.put(new JSONObject().put("track", entry.getKey()).put("name", entry.getValue()));
            }
            JSONObject state = new JSONObject()
                    .putOpt("video", video == null ? null : video.toString())
                    .putOpt("name", videoName)
                    .putOpt("copy", copy == null ? null : copy.getPath())
                    .put("marks", new JSONArray(marks))
                    .put("saved", names)
                    .putOpt("notice", notice == null ? null : notice.toJson());
            preferences.edit().putString("state", state.toString()).putString("choice", choice.name())
                    .putString("folder", lastFolder == null ? null : lastFolder.toString()).apply();
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }

    /** Waits for the disk, because the record matters most if the process is about to end. Not for the main thread. */
    void writeJob(Job job) {
        try {
            preferences.edit().putString("job", job == null ? null : job.toJson().toString()).commit();
        } catch (JSONException error) {
            throw new IllegalStateException(error);
        }
    }
}
