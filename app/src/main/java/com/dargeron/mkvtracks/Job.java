package com.dargeron.mkvtracks;

import android.net.Uri;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.List;

/** Opening a video, or saving one or more of its tracks. Written to disk so that it outlives the process. */
final class Job {
    enum State { WAITING, SAVED, FAILED }

    /** One track to save. */
    static final class Item {
        final long track;
        final String extension;
        final String name;
        /** The file being written. For a folder it is unknown until the app creates it. */
        volatile Uri output;
        volatile State state = State.WAITING;
        /** The name that the file ended up with. */
        volatile String savedName;
        volatile String problem, details;
        /** True if the track may still be saved somewhere else. */
        volatile boolean placeAtFault;

        Item(long track, String extension, String name, Uri output) {
            this.track = track;
            this.extension = extension;
            this.name = name;
            this.output = output;
        }
    }

    /** The video to open, or null for a job that saves tracks. */
    final Uri video;
    /** The folder to save in, or null if each item has a file of its own from the start. */
    final Uri folder;
    final List<Item> items = new ArrayList<>();
    /** True if the app is reopening the last video by itself. */
    boolean restoring;

    /** Shown to the user. Only used on the main thread. */
    String stage = "";
    int percent = -1;

    private boolean cancelled, timedOut, finishing;

    private Job(Uri video, Uri folder) {
        this.video = video;
        this.folder = folder;
    }

    static Job open(Uri video) {
        return new Job(video, null);
    }

    static Job saveInFolder(Uri folder) {
        return new Job(null, folder);
    }

    static Job saveAs() {
        return new Job(null, null);
    }

    boolean isSave() {
        return video == null;
    }

    synchronized boolean cancel(boolean becauseOfTimeLimit) {
        if (cancelled || finishing) return false;
        cancelled = true;
        timedOut = becauseOfTimeLimit;
        return true;
    }

    synchronized boolean isCancelled() {
        return cancelled;
    }

    synchronized boolean isTimedOut() {
        return timedOut;
    }

    synchronized void checkCancelled() throws InterruptedIOException {
        if (cancelled) throw new InterruptedIOException("Cancelled");
    }

    /** After this the job can no longer be cancelled. */
    synchronized void finishing() throws InterruptedIOException {
        checkCancelled();
        finishing = true;
    }

    Item item(long track) {
        for (Item item : items) if (item.track == track) return item;
        return null;
    }

    int count(State state) {
        int count = 0;
        for (Item item : items) if (item.state == state) count++;
        return count;
    }

    /** A job for the items that are not saved yet. */
    Job remaining() {
        Job rest = new Job(null, folder);
        for (Item item : items) {
            if (item.state == State.SAVED) continue;
            rest.items.add(new Item(item.track, item.extension, item.name, folder == null ? item.output : null));
        }
        return rest;
    }

    JSONObject toJson() throws JSONException {
        JSONArray list = new JSONArray();
        for (Item item : items) {
            list.put(new JSONObject().put("track", item.track).put("extension", item.extension)
                    .put("name", item.name).put("state", item.state.name())
                    .putOpt("output", item.output == null ? null : item.output.toString()));
        }
        return new JSONObject().put("items", list).putOpt("folder", folder == null ? null : folder.toString());
    }

    static Job fromJson(JSONObject json) throws JSONException {
        Job job = new Job(null, uri(json, "folder"));
        JSONArray list = json.getJSONArray("items");
        for (int i = 0; i < list.length(); i++) {
            JSONObject entry = list.getJSONObject(i);
            Item item = new Item(entry.getLong("track"), entry.getString("extension"), entry.getString("name"),
                    uri(entry, "output"));
            item.state = State.valueOf(entry.getString("state"));
            job.items.add(item);
        }
        return job;
    }

    static Uri uri(JSONObject json, String key) {
        String value = json.optString(key);
        return value.isEmpty() ? null : Uri.parse(value);
    }
}
