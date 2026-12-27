// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import cc.hicore.QApp.QAppUtils;
import com.tencent.qqnt.kernel.nativeinterface.MsgElement;
import com.tencent.qqnt.kernel.nativeinterface.MsgRecord;
import com.tencent.qqnt.kernel.nativeinterface.TextElement;
import io.github.qauxv.bridge.AppRuntimeHelper;
import io.github.qauxv.bridge.kernelcompat.ContactCompat;
import io.github.qauxv.bridge.kernelcompat.KernelMsgServiceCompat;
import io.github.qauxv.bridge.ntapi.ChatTypeConstants;
import io.github.qauxv.bridge.ntapi.MsgConstants;
import io.github.qauxv.bridge.ntapi.MsgServiceHelper;
import io.github.qauxv.bridge.ntapi.RelationNTUinAndUidApi;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import mqq.app.AppRuntime;
import org.json.JSONException;
import org.json.JSONObject;

final class QqMessageBackend implements MessageApi.Backend {
    private static final int MAX_TEXT = 8192;
    private final String owner;

    QqMessageBackend(String owner) {
        this.owner = owner;
    }

    static String currentAccount() {
        AppRuntime runtime = AppRuntimeHelper.getAppRuntime();
        return runtime != null && runtime.isLogin() ? runtime.getAccount() : null;
    }

    @Override
    public String account() {
        return currentAccount();
    }

    private static String uid(String uin) {
        String result = null;
        try {
            result = RelationNTUinAndUidApi.getUidFromUin(uin);
        } catch (RuntimeException | LinkageError ignored) {
            // Some versions only expose the kernel conversion adapter.
        }
        if (result == null || !result.startsWith("u_")) {
            result = QAppUtils.UserUinToPeerID(uin);
        }
        return result != null && result.startsWith("u_") ? result : null;
    }

    private AppRuntime requireRuntime() throws MessageApi.Failure {
        AppRuntime runtime = AppRuntimeHelper.getAppRuntime();
        if (runtime == null || !runtime.isLogin() || !owner.equals(runtime.getAccount())) {
            throw new MessageApi.Failure(403, "account_unavailable");
        }
        return runtime;
    }

    @Override
    public Map<String, Long> recentChats() throws Exception {
        AppRuntime runtime = requireRuntime();
        Map<String, Long> result = QqRecentChats.read(runtime);
        if (runtime != requireRuntime()) {
            throw new MessageApi.Failure(403, "account_unavailable");
        }
        return result;
    }

    @Override
    public MessageApi.History open(String chat) throws Exception {
        AppRuntime runtime = requireRuntime();
        boolean group = chat.startsWith("group:");
        String uin = chat.substring(chat.indexOf(':') + 1);
        String peer = group || uin.startsWith("u_") ? uin : uid(uin);
        if (peer == null) {
            throw new MessageApi.Failure(404, "peer_unavailable");
        }
        int type = group ? ChatTypeConstants.GROUP : ChatTypeConstants.C2C;
        ContactCompat contact = new ContactCompat(type, peer, "");
        KernelMsgServiceCompat service = MsgServiceHelper.getKernelMsgService(runtime);
        if (service == null) {
            throw new MessageApi.Failure(503, "kernel_unavailable");
        }
        String selfUid = uid(owner);
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        return (anchor, count) -> {
            if (System.nanoTime() >= deadline) {
                throw new java.util.concurrent.TimeoutException();
            }
            if (Thread.currentThread().isInterrupted() || runtime != AppRuntimeHelper.getAppRuntime()
                    || !owner.equals(currentAccount())) {
                throw new MessageApi.Failure(403, "account_unavailable");
            }
            CompletableFuture<ArrayList<MsgRecord>> result = new CompletableFuture<>();
            service.getMsgs(contact, anchor, count, true, (code, error, records) ->
                    result.complete(code == 0 ? records : null));
            ArrayList<MsgRecord> records = result.get(deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
            if (records == null) {
                throw new MessageApi.Failure(502, "history_unavailable");
            }
            List<MessageApi.Message> page = new ArrayList<>();
            for (MsgRecord record : records) {
                // Never serialize an unrelated conversation, even if the host returns unexpected records.
                if (record.getChatType() != type || !peer.equals(record.getPeerUid())) {
                    throw new MessageApi.Failure(502, "unexpected_peer");
                }
                page.add(convert(record, owner, selfUid));
            }
            return page;
        };
    }

    static MessageApi.Message convert(MsgRecord record, String owner, String selfUid) throws JSONException {
        String sender = Long.toString(record.getSenderUin());
        boolean self = owner.equals(sender) || (selfUid != null && selfUid.equals(record.getSenderUid()));
        boolean mentionsMe = (record.getAtType() & MsgConstants.AT_TYPE_ME) != 0;
        boolean mentionsAll = (record.getAtType() & MsgConstants.AT_TYPE_ALL) != 0;
        StringBuilder text = new StringBuilder();
        if (record.getElements() != null) {
            for (MsgElement element : record.getElements()) {
                TextElement part = element.getTextElement();
                if (part != null) {
                    mentionsMe |= owner.equals(Long.toString(part.getAtUid()))
                            || (selfUid != null && selfUid.equals(part.getAtNtUid()));
                    mentionsAll |= (part.getAtType() & MsgConstants.AT_TYPE_ALL) != 0;
                    String content = part.getContent();
                    if (content != null && text.length() <= MAX_TEXT) {
                        text.append(content, 0, Math.min(content.length(), MAX_TEXT + 1 - text.length()));
                    }
                } else if (text.length() <= MAX_TEXT) {
                    text.append(placeholder(element.getElementType()));
                }
            }
        }
        boolean truncated = text.length() > MAX_TEXT;
        if (truncated) {
            text.setLength(Character.isHighSurrogate(text.charAt(MAX_TEXT - 1)) ? MAX_TEXT - 1 : MAX_TEXT);
        }
        String name = record.getSendMemberName();
        if (name == null || name.isEmpty()) {
            name = record.getSendNickName();
        }
        JSONObject data = new JSONObject().put("sender_id", record.getSenderUin() > 0 ? sender : record.getSenderUid())
                .put("sender_name", name == null ? "" : name).put("is_self", self)
                .put("mentions_me", mentionsMe).put("mentions_all", mentionsAll)
                .put("msg_type", record.getMsgType()).put("truncated", truncated)
                .put("text", text.length() == 0 ? "[非文本消息]" : text.toString());
        return new MessageApi.Message(record.getMsgId(), record.getMsgTime(), record.getMsgSeq(), data);
    }

    private static String placeholder(int type) {
        switch (type) {
            case MsgConstants.ELEM_TYPE_PIC: return "[图片]";
            case MsgConstants.ELEM_TYPE_FILE: return "[文件]";
            case MsgConstants.ELEM_TYPE_PTT: return "[语音]";
            case MsgConstants.ELEM_TYPE_VIDEO: return "[视频]";
            case MsgConstants.ELEM_TYPE_FACE:
            case MsgConstants.ELEM_TYPE_MARKET_FACE: return "[表情]";
            case MsgConstants.ELEM_TYPE_REPLY: return "[回复]";
            case MsgConstants.ELEM_TYPE_GRAY_TIP: return "[系统提示]";
            case MsgConstants.ELEM_TYPE_MULTI_FORWARD: return "[合并转发]";
            default: return "[非文本消息]";
        }
    }
}
