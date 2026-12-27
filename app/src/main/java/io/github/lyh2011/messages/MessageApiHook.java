// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import android.app.Activity;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.PersistableBundle;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import androidx.annotation.NonNull;
import androidx.appcompat.app.AlertDialog;
import cc.hicore.QApp.QAppUtils;
import cc.ioctl.util.HostInfo;
import io.github.qauxv.base.IUiItemAgent;
import io.github.qauxv.base.annotation.FunctionHookEntry;
import io.github.qauxv.base.annotation.UiItemAgentEntry;
import io.github.qauxv.dsl.FunctionEntryRouter.Locations.Auxiliary;
import io.github.qauxv.hook.CommonConfigFunctionHook;
import io.github.qauxv.util.SyncUtils;
import io.github.qauxv.util.Toasts;
import java.io.IOException;
import java.util.Set;
import kotlin.Unit;
import kotlin.jvm.functions.Function3;
import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.coroutines.flow.StateFlowKt;

@FunctionHookEntry
@UiItemAgentEntry
public final class MessageApiHook extends CommonConfigFunctionHook {
    public static final MessageApiHook INSTANCE = new MessageApiHook();
    private final MutableStateFlow<String> state = StateFlowKt.MutableStateFlow("未开启");
    private LocalMessageServer server;

    private MessageApiHook() {
        super("LocalMessageApi");
    }

    // Keep credentials out of QAuxiliary's exportable MMKV configuration.
    private static SharedPreferences config() {
        return HostInfo.getApplication().getSharedPreferences("qauxv_message_api_v1", Context.MODE_PRIVATE);
    }

    @Override
    public boolean isAvailable() {
        return HostInfo.isInHostProcess() && QAppUtils.isQQnt();
    }

    @Override
    public boolean isEnabled() {
        // Debug "enable all hooks" must never grant access to history.
        return isAvailable() && config().contains("secret");
    }

    @Override
    public synchronized void setEnabled(boolean enabled) {
        if (!enabled) {
            config().edit().remove("secret").apply();
            stopServer();
            state.setValue("未开启");
        }
        // Only the settings dialog can grant a new authorization.
    }

    @Override
    protected boolean initOnce() {
        if (isEnabled() && SyncUtils.isMainProcess()) {
            SyncUtils.async(this::startServer);
        }
        return true;
    }

    private void stopServer() {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    private synchronized void startServer() {
        if (!isEnabled() || !SyncUtils.isMainProcess() || (server != null && server.isRunning())) {
            return;
        }
        SharedPreferences prefs = config();
        String owner = prefs.getString("owner", "");
        try {
            Set<String> chats = MessageApi.parseChats(prefs.getString("chats", ""));
            MessageApi api = new MessageApi(new QqMessageBackend(owner), owner, chats);
            server = new LocalMessageServer(LocalMessageServer.PORT, prefs.getString("secret", ""), api);
            state.setValue("监听中");
        } catch (IOException | RuntimeException | LinkageError e) {
            state.setValue("启动失败");
            Toasts.error(HostInfo.getApplication(), "消息 API 启动失败，请检查端口或重新授权");
        }
    }

    private synchronized void grant(String owner, Set<String> chats) {
        stopServer();
        config().edit().putString("owner", owner).putString("chats", android.text.TextUtils.join("\n", chats))
                .putString("secret", RequestAuth.generateKey()).apply();
        state.setValue("正在启动");
        SyncUtils.async(this::startServer);
    }

    @Override
    @NonNull
    public String getName() {
        return "本地消息 API";
    }

    @Override
    public String getDescription() {
        return "仅允许本机应用凭密钥读取指定好友和群聊的消息";
    }

    @Override
    @NonNull
    public String[] getUiItemLocation() {
        return Auxiliary.MESSAGE_CATEGORY;
    }

    @Override
    @NonNull
    public MutableStateFlow<String> getValueState() {
        return state;
    }

    @Override
    @NonNull
    public Function3<IUiItemAgent, Activity, View, Unit> getOnUiItemClickListener() {
        return (agent, activity, view) -> {
            if (isAvailable() && SyncUtils.isMainProcess()) {
                showSettings(activity);
            } else {
                Toasts.error(activity, "请在 QQNT 主进程内设置");
            }
            return Unit.INSTANCE;
        };
    }

    private void showSettings(Activity activity) {
        SharedPreferences prefs = config();
        String account = QqMessageBackend.currentAccount();
        boolean own = account != null && account.equals(prefs.getString("owner", ""));
        boolean enabled = isEnabled();
        LinearLayout content = new LinearLayout(activity);
        content.setOrientation(LinearLayout.VERTICAL);
        int padding = Math.round(22 * activity.getResources().getDisplayMetrics().density);
        content.setPadding(padding, 0, padding, 0);
        EditText chats = new EditText(activity);
        chats.setHint("private:12345678\ngroup:87654321");
        chats.setMinLines(2);
        chats.setMaxLines(6);
        chats.setSaveEnabled(false);
        if (own) {
            chats.setText(prefs.getString("chats", ""));
        }
        content.addView(chats);
        if (enabled && own) {
            Button copy = new Button(activity);
            copy.setText("复制访问密钥");
            copy.setOnClickListener(v -> copySecret(activity));
            content.addView(copy);
        }
        ScrollView scroll = new ScrollView(activity);
        scroll.addView(content);
        String warning = enabled && !own ? "其他账号已授权，当前账号无法读取。重新授权将撤销旧密钥。\n" : "";
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(getName())
                .setMessage(warning + "127.0.0.1:" + LocalMessageServer.PORT + " · 只读\n"
                        + "每行填写 private:好友QQ号 或 group:群号。持有密钥的本机应用可以读取这些会话的历史消息，请勿分享密钥。"
                        + "开启后随 QQ 启动，关闭或重新授权会撤销旧密钥。")
                .setView(scroll)
                .setNegativeButton("取消", null)
                .setPositiveButton(enabled ? "重新授权并换密钥" : "开启", null);
        if (enabled) {
            builder.setNeutralButton("关闭并撤销", (dialog, which) -> setEnabled(false));
        }
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (account == null || !account.matches("[1-9][0-9]{4,11}") || !account.equals(QqMessageBackend.currentAccount())) {
                Toasts.error(activity, "请登录后重新打开设置");
                return;
            }
            try {
                grant(account, MessageApi.parseChats(chats.getText().toString()));
            } catch (IllegalArgumentException invalid) {
                chats.setError("请至少填写一条会话，例如 group:12345678");
                return;
            }
            dialog.dismiss();
            new AlertDialog.Builder(activity).setTitle("已生成新密钥")
                    .setMessage("仅复制给你信任的本地工具。请及时清除剪贴板，注意跨设备剪贴板同步。")
                    .setPositiveButton("复制密钥", (d, which) -> copySecret(activity))
                    .setNegativeButton("稍后复制", null).show();
        });
    }

    private static void copySecret(Activity activity) {
        SharedPreferences prefs = config();
        String secret = prefs.getString("secret", null);
        if (secret == null || !prefs.getString("owner", "").equals(QqMessageBackend.currentAccount())) {
            Toasts.error(activity, "当前账号未授权");
            return;
        }
        ClipData clip = ClipData.newPlainText("QAuxiliary", secret);
        PersistableBundle extras = new PersistableBundle();
        extras.putBoolean("android.content.extra.IS_SENSITIVE", true);
        clip.getDescription().setExtras(extras);
        activity.getSystemService(ClipboardManager.class).setPrimaryClip(clip);
        Toasts.info(activity, "密钥已复制，请妥善保管");
    }
}
