// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import static org.junit.Assert.*;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class MessageApiTest {
    private static final String QUERY = "/v1/messages?chat=group:12345";
    private String account = "10001";
    private int calls;
    private boolean switchAccount;
    private final MessageApi api = new MessageApi(new MessageApi.Backend() {
        @Override
        public String account() {
            return account;
        }

        @Override
        public MessageApi.History open(String chat) {
            return (anchor, count) -> {
                calls++;
                if (switchAccount) {
                    account = "10002";
                }
                List<MessageApi.Message> batch = new ArrayList<>();
                // Simulate short pages, repeated anchors, tied timestamps and alternating delivery order.
                for (long i = anchor == 0 ? 106 : anchor; i > 0 && batch.size() < Math.min(count, 8); i--) {
                    batch.add(new MessageApi.Message(i, i / 3, i, new JSONObject()));
                }
                if (calls % 2 == 0) {
                    Collections.reverse(batch);
                }
                return batch;
            };
        }
    }, account, MessageApi.parseChats("private:10002\ngroup:12345"));

    private void fails(String target, int status, String error) throws Exception {
        try {
            api.get(target);
            fail("Query should have failed");
        } catch (MessageApi.Failure expected) {
            assertEquals(status, expected.status);
            assertEquals(error, expected.getMessage());
        }
    }

    @Test
    public void recentAndNthCountFromNewestAcrossPages() throws Exception {
        JSONArray rows = api.get(QUERY + "&limit=100").getJSONArray("messages");
        assertEquals(100, rows.length());
        for (int i = 0; i < 100; i++) {
            assertEquals(Integer.toString(i + 7), rows.getJSONObject(i).getString("id"));
        }
        assertEquals("106", api.get(QUERY + "&nth=1").getString("cursor"));
        JSONObject nth = api.get(QUERY + "&nth=100");
        assertEquals(1, nth.getJSONArray("messages").length());
        assertEquals("7", nth.getString("cursor"));
    }

    @Test
    public void incrementalPagesAdvanceWithoutSkipping() throws Exception {
        JSONObject first = api.get(QUERY + "&after=90&limit=10");
        assertEquals("91", first.getJSONArray("messages").getJSONObject(0).getString("id"));
        assertTrue(first.getBoolean("has_more"));
        assertEquals("100", first.getString("cursor"));
        JSONObject second = api.get(QUERY + "&after=100&limit=10");
        assertFalse(second.getBoolean("has_more"));
        assertEquals(6, second.getJSONArray("messages").length());
        assertEquals("106", second.getString("cursor"));
        JSONObject idle = api.get(QUERY + "&after=106");
        assertEquals(0, idle.getJSONArray("messages").length());
        assertEquals("106", idle.getString("cursor"));
        fails(QUERY + "&after=-999", 409, "cursor_not_found");
    }

    @Test
    public void scopeAndAccountAreCheckedBeforeAndAfterQuery() throws Exception {
        assertEquals(2, api.get("/v1/chats").getJSONArray("chats").length());
        fails("/v1/messages?chat=private:12345", 403, "chat_not_allowed");
        assertEquals(0, calls);
        switchAccount = true;
        fails(QUERY + "&nth=1", 403, "account_unavailable");
        fails("/v1/chats", 403, "account_unavailable");
        assertEquals(1, calls);
    }

    @Test
    public void malformedQueriesNeverReadHistory() throws Exception {
        for (String suffix : Arrays.asList("&limit=0", "&limit=101", "&nth=-1", "&nth=1.5")) {
            fails(QUERY + suffix, 400, "count_out_of_range");
        }
        for (String suffix : Arrays.asList("&nth=2&limit=5", "&after=4&nth=2", "&limit=1&limit=1", "&foo=x", "&chat=private:10002")) {
            fails(QUERY + suffix, 400, "bad_query");
        }
        fails(QUERY + "&after=0", 400, "bad_cursor");
        assertEquals(0, calls);
    }

    @Test
    public void emptyAndShortHistoriesAndNegativeIds() throws Exception {
        MessageApi small = new MessageApi(new MessageApi.Backend() {
            public String account() {
                return "10001";
            }

            public MessageApi.History open(String chat) {
                return (id, count) -> {
                    if ("private:10002".equals(chat)) {
                        return Collections.emptyList();
                    }
                    return Collections.singletonList(new MessageApi.Message(Long.MIN_VALUE, 10, 1, new JSONObject()));
                };
            }
        }, account, MessageApi.parseChats("private:10002,group:12345"));
        assertTrue(small.get("/v1/messages?chat=private%3A10002").isNull("cursor"));
        assertEquals(1, small.get(QUERY).getJSONArray("messages").length());
        assertEquals(0, small.get(QUERY + "&after=" + Long.MIN_VALUE).getJSONArray("messages").length());
        try {
            small.get(QUERY + "&nth=2");
            fail();
        } catch (MessageApi.Failure expected) {
            assertEquals(404, expected.status);
        }
    }
}
