// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/** Read-only queries. A cursor is a QQ message ID, never a timestamp or a numeric offset. */
final class MessageApi {
    private static final int MAX_SCAN = 500;
    private static final int PAGE_SIZE = 20;

    private static final Pattern CHAT = Pattern.compile("(?:(?:private|group):[1-9][0-9]{4,11}|private:u_[A-Za-z0-9_-]{22})");

    interface Backend {
        String account();
        Map<String, Long> recentChats() throws Exception;
        History open(String chat) throws Exception;
    }

    interface History {
        List<Message> before(long anchor, int count) throws Exception;
    }

    static final class Message {
        final long id, time, sequence;
        final JSONObject data;

        Message(long id, long time, long sequence, JSONObject data) {
            this.id = id;
            this.time = time;
            this.sequence = sequence;
            this.data = data;
        }
    }

    static final class Failure extends Exception {
        final int status;

        Failure(int status, String code) {
            super(code);
            this.status = status;
        }
    }

    private final Backend backend;
    private final String owner;

    MessageApi(Backend backend, String owner) {
        if (!owner.matches("[1-9][0-9]{4,11}")) {
            throw new IllegalArgumentException();
        }
        this.backend = backend;
        this.owner = owner;
    }

    static boolean isChat(String chat) {
        return CHAT.matcher(chat).matches();
    }

    // Discovery is only a snapshot. An older conversation can still be addressed directly.
    private JSONObject snapshot() throws Exception {
        long capturedAt = System.currentTimeMillis() / 1000;
        Map<String, Long> recent = backend.recentChats();
        requireOwner();
        JSONObject heads = new JSONObject();
        for (Map.Entry<String, Long> entry : recent.entrySet()) {
            long id = entry.getValue();
            heads.put(entry.getKey(), id == 0 ? JSONObject.NULL : Long.toString(id));
        }
        return new JSONObject().put("scope", "all").put("chats", new JSONArray(recent.keySet()))
                .put("heads", heads).put("captured_at", capturedAt);
    }

    private void requireOwner() throws Failure {
        if (!owner.equals(backend.account())) {
            throw new Failure(403, "account_unavailable");
        }
    }

    JSONObject get(String target) throws Exception {
        requireOwner();
        if (target.equals("/v1/chats")) {
            return snapshot();
        }
        if (!target.startsWith("/v1/messages?")) {
            throw new Failure(404, "unknown_endpoint");
        }
        Map<String, String> params = new HashMap<>();
        for (String pair : target.substring(target.indexOf('?') + 1).split("&", -1)) {
            int eq = pair.indexOf('=');
            if (eq < 1 || params.put(pair.substring(0, eq), pair.substring(eq + 1)) != null) {
                throw new Failure(400, "bad_query");
            }
        }
        String chat = params.remove("chat");
        String limit = params.remove("limit");
        String nth = params.remove("nth");
        String after = params.remove("after");
        if (!params.isEmpty() || chat == null || (nth != null && (limit != null || after != null))) {
            throw new Failure(400, "bad_query");
        }
        // Only the colon can need percent encoding in this closed query grammar.
        chat = chat.replace("%3A", ":").replace("%3a", ":");
        if (!isChat(chat)) {
            throw new Failure(400, "invalid_chat");
        }
        String count = nth != null ? nth : limit != null ? limit : "20";
        if (!count.matches("[1-9][0-9]?|100")) {
            throw new Failure(400, "count_out_of_range");
        }
        if (after != null) {
            try {
                long id = Long.parseLong(after);
                if (id == 0 || !Long.toString(id).equals(after)) {
                    throw new Failure(400, "bad_cursor");
                }
            } catch (NumberFormatException invalid) {
                throw new Failure(400, "bad_cursor");
            }
        }
        int n = Integer.parseInt(count);
        List<Message> rows = read(backend.open(chat), n, after);
        requireOwner();
        if (nth != null && rows.size() < n) {
            throw new Failure(404, "message_not_found");
        }
        // Deliver the oldest pending items first. Only advance to a message actually returned.
        boolean more = rows.size() > n;
        int size = nth != null ? 1 : Math.min(rows.size(), n);
        JSONArray messages = new JSONArray();
        String cursor = after;
        for (int i = 0; i < size; i++) {
            Message row = rows.get(i);
            cursor = Long.toString(row.id);
            messages.put(row.data.put("id", cursor).put("time", row.time));
        }
        return new JSONObject().put("chat", chat).put("messages", messages)
                .put("cursor", cursor == null ? JSONObject.NULL : cursor).put("has_more", more);
    }

    private List<Message> read(History history, int n, String after) throws Exception {
        List<Message> rows = new ArrayList<>();
        Set<Long> seen = new HashSet<>();
        long anchor = 0;
        boolean found = false;
        int max = after == null ? n : MAX_SCAN;
        // QQ versions differ in page order and whether the anchor itself is included.
        for (int page = 0; page < 32 && rows.size() < max; page++) {
            requireOwner();
            int count = Math.min(PAGE_SIZE, max - rows.size() + (anchor == 0 ? 0 : 1));
            if (after != null && anchor == 0) {
                // An idle poll only needs the newest message.
                count = 1;
            }
            List<Message> batch = new ArrayList<>(history.before(anchor, count));
            batch.sort(Comparator.comparingLong((Message m) -> m.time).thenComparingLong(m -> m.sequence).reversed());
            int previous = rows.size();
            for (Message item : batch) {
                if (item.id == 0) {
                    throw new Failure(502, "missing_message_id");
                }
                if (!seen.add(item.id)) {
                    continue;
                }
                if (Long.toString(item.id).equals(after)) {
                    found = true;
                    break;
                }
                rows.add(item);
                anchor = item.id;
                if (rows.size() == max) {
                    break;
                }
            }
            if (found || previous == rows.size()) {
                break;
            }
        }
        if (after != null && !found) {
            // The anchor may have been deleted or fallen outside the bounded scan. Never skip the gap.
            throw new Failure(409, "cursor_not_found");
        }
        Collections.reverse(rows);
        return rows;
    }
}
