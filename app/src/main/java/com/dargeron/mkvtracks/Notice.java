package com.dargeron.mkvtracks;

import org.json.JSONException;
import org.json.JSONObject;

/** What the app last had to say, kept until the next action or until it is dismissed. */
final class Notice {
    enum Kind { SAVED, PARTLY_SAVED, PROBLEM, INFO, INTERRUPTED }

    /** What the button in the notice does. */
    enum Action { NONE, SAVE_ELSEWHERE, CONTINUE }

    final Kind kind;
    final String title, body;
    /** Technical text for the "Details" control, or an empty string. */
    final String details;
    final Action action;

    Notice(Kind kind, String title, String body, String details, Action action) {
        this.kind = kind;
        this.title = title;
        this.body = body == null ? "" : body;
        this.details = details == null ? "" : details;
        this.action = action;
    }

    JSONObject toJson() throws JSONException {
        return new JSONObject().put("kind", kind.name()).put("title", title).put("body", body)
                .put("details", details).put("action", action.name());
    }

    static Notice fromJson(JSONObject json) throws JSONException {
        return new Notice(Kind.valueOf(json.getString("kind")), json.getString("title"), json.getString("body"),
                json.getString("details"), Action.valueOf(json.getString("action")));
    }
}
