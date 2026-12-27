// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import com.tencent.qqnt.kernel.nativeinterface.CompleteRecentContactInfo;
import com.tencent.qqnt.kernel.nativeinterface.IKernelRecentContactService;
import com.tencent.qqnt.kernel.nativeinterface.RecentContactInfo;
import io.github.qauxv.bridge.ntapi.ChatTypeConstants;
import io.github.qauxv.util.Initiator;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import mqq.app.AppRuntime;
import mqq.app.api.IRuntimeService;

/** Read the conversation index once per poll, without opening the history of every chat. */
final class QqRecentChats {
    private QqRecentChats() {
    }

    static Map<String, Long> read(AppRuntime runtime) throws Exception {
        IKernelRecentContactService service = getService(runtime);
        List<RecentContactInfo> contacts = null;
        try {
            CompleteRecentContactInfo snapshot = service.getRecentContactListSync();
            if (snapshot != null && snapshot.getErrCode() == 0) {
                contacts = snapshot.getChangedList();
            }
        } catch (NoSuchMethodError | AbstractMethodError ignored) {
            // Some kernels only provide the asynchronous query.
        }
        if (contacts == null || contacts.isEmpty()) {
            try {
                CompletableFuture<ArrayList<RecentContactInfo>> result = new CompletableFuture<>();
                service.getRecentContactInfos((code, error, list) -> result.complete(code == 0 ? list : null));
                contacts = result.get(6, TimeUnit.SECONDS);
            } catch (NoSuchMethodError | AbstractMethodError ignored) {
                // A successful empty synchronous result is still usable.
            }
        }
        if (contacts == null) {
            throw new MessageApi.Failure(503, "recent_chats_unavailable");
        }
        return collect(contacts);
    }

    private static IKernelRecentContactService getService(AppRuntime runtime) throws Exception {
        Class<? extends IRuntimeService> type = Initiator.loadClass("com.tencent.qqnt.kernel.api.IKernelService")
                .asSubclass(IRuntimeService.class);
        IRuntimeService kernel = runtime.getRuntimeService(type, "");
        if (kernel == null) {
            throw new MessageApi.Failure(503, "kernel_unavailable");
        }
        try {
            Object session = type.getMethod("getWrapperSession").invoke(kernel);
            if (session != null) {
                return (IKernelRecentContactService) session.getClass().getMethod("getRecentContactService").invoke(session);
            }
        } catch (NoSuchMethodException ignored) {
            // Fall through to the runtime service wrapper.
        }
        Object wrapper = kernel.getClass().getMethod("getRecentContactService").invoke(kernel);
        if (wrapper instanceof IKernelRecentContactService) {
            return (IKernelRecentContactService) wrapper;
        }
        return (IKernelRecentContactService) wrapper.getClass().getMethod("getService").invoke(wrapper);
    }

    static Map<String, Long> collect(List<RecentContactInfo> contacts) {
        Map<String, Long> heads = new LinkedHashMap<>();
        for (RecentContactInfo item : contacts) {
            if (item == null) {
                continue;
            }
            add(heads, item);
            // A collapsed group folder may carry its individual chats in the nested list.
            try {
                List<RecentContactInfo> nested = item.getNestedChangedList();
                if (nested != null) {
                    for (RecentContactInfo child : nested) {
                        if (child != null) {
                            add(heads, child);
                        }
                    }
                }
            } catch (NoSuchMethodError ignored) {
                // No nested contact data in this version.
            }
        }
        return heads;
    }

    private static void add(Map<String, Long> heads, RecentContactInfo item) {
        int type = item.getChatType();
        if (type != ChatTypeConstants.C2C && type != ChatTypeConstants.GROUP) {
            return;
        }
        String prefix = type == ChatTypeConstants.GROUP ? "group:" : "private:";
        String chat = prefix + item.getPeerUin();
        if (!MessageApi.isChat(chat)) {
            chat = prefix + item.getPeerUid();
        }
        if (MessageApi.isChat(chat)) {
            heads.putIfAbsent(chat, item.getMsgId());
        }
    }
}
