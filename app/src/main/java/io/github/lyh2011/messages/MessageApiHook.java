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
import kotlin.Unit;
import kotlin.jvm.functions.Function3;
import kotlinx.coroutines.flow.MutableStateFlow;
import kotlinx.coroutines.flow.StateFlowKt;

@FunctionHookEntry
@UiItemAgentEntry
public final class MessageApiHook extends CommonConfigFunctionHook {
    public static final MessageApiHook INSTANCE = new MessageApiHook();
    // Do not promote a credential issued for a list of chats to account-wide access.
    private static final String ALL_CHATS_KEY = "all_chats_secret";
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
        return isAvailable() && config().contains(ALL_CHATS_KEY);
    }

    @Override
    public synchronized void setEnabled(boolean enabled) {
        if (!enabled) {
            config().edit().clear().apply();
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
            MessageApi api = new MessageApi(new QqMessageBackend(owner), owner);
            server = new LocalMessageServer(LocalMessageServer.PORT, prefs.getString(ALL_CHATS_KEY, ""), api);
            state.setValue("监听中");
        } catch (IOException | RuntimeException | LinkageError e) {
            state.setValue("启动失败");
            Toasts.error(HostInfo.getApplication(), "消息 API 启动失败，请检查端口或重新授权");
        }
    }

    private synchronized void grant(String owner) {
        stopServer();
        config().edit().clear().putString("owner", owner)
                .putString(ALL_CHATS_KEY, RequestAuth.generateKey()).apply();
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
        return "本机凭密钥可只读访问当前账号的全部私聊和群聊";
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
        String warning = enabled && !own ? "其他账号已授权，重新授权将撤销旧密钥。\n" : "";
        if (prefs.contains("secret")) {
            warning = "旧版密钥已停用。请重新开启并复制新密钥。\n";
        }
        AlertDialog.Builder builder = new AlertDialog.Builder(activity)
                .setTitle(getName())
                .setMessage(warning + "127.0.0.1:" + LocalMessageServer.PORT + " · 只读\n\n"
                        + "持有密钥的本机应用可以读取当前账号全部私聊和群聊的历史消息，包括以后新增的会话。请只授权可信工具。\n\n"
                        + "开启后随 QQ 启动，切换账号后暂停访问。关闭或重新授权会撤销旧密钥。")
                .setNegativeButton("取消", null)
                .setPositiveButton(enabled ? "重新授权并换密钥" : "开启全部会话", null);
        if (enabled && own) {
            Button copy = new Button(activity);
            copy.setText("复制访问密钥");
            copy.setOnClickListener(v -> copySecret(activity));
            builder.setView(copy);
        }
        if (enabled) {
            builder.setNeutralButton("关闭并撤销", (dialog, which) -> setEnabled(false));
        }
        AlertDialog dialog = builder.show();
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(v -> {
            if (account == null || !account.matches("[1-9][0-9]{4,11}") || !account.equals(QqMessageBackend.currentAccount())) {
                Toasts.error(activity, "请登录后重新打开设置");
                return;
            }
            grant(account);
            dialog.dismiss();
            new AlertDialog.Builder(activity).setTitle("已生成新密钥")
                    .setMessage("仅复制给你信任的本地工具。请及时清除剪贴板，注意跨设备剪贴板同步。")
                    .setPositiveButton("复制密钥", (d, which) -> copySecret(activity))
                    .setNegativeButton("稍后复制", null).show();
        });
    }

    private static void copySecret(Activity activity) {
        SharedPreferences prefs = config();
        String secret = prefs.getString(ALL_CHATS_KEY, null);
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
