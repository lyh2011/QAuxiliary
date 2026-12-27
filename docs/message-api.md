# QQNT 本地消息 API

用自己的程序读取当前账号的私聊和群聊，筛选需要回复的新消息。接口只读，默认关闭，仅在 QQNT 主进程运行。它调用 QQ 已有的历史消息接口，不另建聊天数据库，也不发送消息或调用标记已读接口。

## 快速开始

1. 安装含本功能的模块，激活后重启 QQ。在 QQ 的 QAuxiliary 设置中搜索「本地消息 API」，也可以从「辅助功能 → 聊天和消息 → 消息」进入。
2. 点「开启全部会话」。此密钥可读取当前登录账号全部普通私聊、群聊及以后新增的会话，无需逐个填写。切换账号后暂停访问，切回原账号后恢复。
3. 确认状态是「监听中」，复制访问密钥。旧版按会话授权的密钥无法使用，升级后需要重新开启并换用新密钥。密钥仅交给可信工具，注意剪贴板历史和跨设备同步。
4. 在手机上运行 [qq_messages.py](../examples/qq_messages.py)，或在已授权的电脑通过 USB 连接手机，先执行 `adb forward tcp:17653 tcp:17653`。电脑和手机的时间相差应在 30 秒以内。用完执行 `adb forward --remove tcp:17653`。

示例使用 Python 3.9 及以上版本的标准库。在仓库根目录运行，按提示输入密钥。自动运行时可从本机凭据管理器注入环境变量 `QAUX_MESSAGE_KEY`，不要把密钥写进脚本、命令行参数或 Git。

```bash
python examples/qq_messages.py
python examples/qq_messages.py group:87654321 --limit 20
python examples/qq_messages.py private:12345678 --nth 3
python examples/qq_messages.py group:87654321 --after 1234567890123456789
python examples/qq_messages.py --watch
```

第一条列出 QQNT 当前返回的最近会话。最后一条启动时记录最近会话的最新消息 ID，之后每 5 秒刷新列表，自动发现新出现的会话。已知最新 ID 没有变化时跳过历史查询。发现新会话时最多回看 100 条，只输出时间不早于启动秒数的消息。自己的消息也推进游标，但不会输出。游标只保存在内存中，重启会重新建立起点。命令行会打印消息正文，注意终端日志。

## 接入筛选工具

在 `examples` 目录中可以直接导入客户端。下面的例子只挑出私聊和单独 @ 自己的消息，不自动回复，也不上传任何内容。

```python
import getpass
from qq_messages import MessageClient

client = MessageClient(getpass.getpass("访问密钥 > "))
for chat, message in client.watch():
    if chat.startswith("private:") or message["mentions_me"]:
        print(chat, message["sender_name"], message["text"])
```

如果需要处理离线期间的积压，请为每个会话分别保存游标，使用 `client.messages(chat, after=cursor, limit=100)`。处理成功后才保存返回的 `cursor`，当 `has_more` 为真时立即继续请求。可用会话和消息 ID 的组合去重。首次接入只想处理未来消息时，用 `client.messages(chat, limit=1)["cursor"]` 建立起点。空会话的游标为 `null`，下一次先查最近的消息。

## HTTP 接口

地址为 `http://127.0.0.1:17653`，只接受已签名、无请求体的 HTTP/1.1 GET。响应为 UTF-8 JSON。

| 请求 | 用途 |
| --- | --- |
| `GET /v1/chats` | 返回最近会话及各自最新的消息 ID，供监听器发现变化 |
| `GET /v1/messages?chat=group:87654321&limit=20` | 最近 20 条，按从早到晚排列，不足时按实际数量返回 |
| `GET /v1/messages?chat=private:12345678&nth=3` | 倒数第 3 条，1 表示最新，结果仍是数组 |
| `GET /v1/messages?chat=group:87654321&after=123&limit=20` | 取指定消息之后最早的 20 条，不含该消息 |

`/v1/chats` 的 `scope` 为 `all`。`chats` 是最近会话 ID 列表，`heads` 将会话 ID 映射到最新消息 ID 或 `null`，`captured_at` 是开始查询时的手机 Unix 秒数。列表范围取决于 QQNT 本机最近联系人数据，可能不包含长期不活跃的会话。知道 QQ 号或群号时可以直接调用 `/v1/messages`，无需先查列表。私聊只有 NT UID 时可用接口返回的 `private:u_…` 原样查询。暂不支持频道和临时会话。

`limit` 默认 20。它和 `nth` 都是 1 到 100 的整数。`nth` 不能和 `limit` 或 `after` 一起使用。消息 ID 按字符串传递，可能为负数，不能通过比较大小判断先后。下标包含本人发送的消息、非文本消息和 QQ 返回的系统提示。返回示例使用虚构数据。

```json
{
  "chat": "group:87654321",
  "messages": [
    {
      "id": "124",
      "time": 1767000000,
      "sender_id": "12345678",
      "sender_name": "小明",
      "is_self": false,
      "mentions_me": true,
      "mentions_all": false,
      "msg_type": 2,
      "text": "@同学 明天几点集合？[图片]",
      "truncated": false
    }
  ],
  "cursor": "124",
  "has_more": false
}
```

- `time` 为 QQ 返回的 Unix 秒数。`sender_id` 优先使用 QQ 号，不可用时尝试 NT UID。`msg_type` 是 QQ 原始类型值。
- `mentions_me` 和 `mentions_all` 依赖 QQ 提供的 @ 元数据。非文本元素使用占位符，不下载附件。超出 8192 个 UTF-16 代码单元的正文会截断并标记 `truncated`。
- `cursor` 是本次返回的最后一条消息 ID。增量查询没有新消息时保留原值。`has_more` 仅表示还有待获取的增量消息，不表示是否有更早的历史。
- 实际范围以本机 QQNT 能返回的记录为准。增量查询最多向前检查 500 条、32 页，遇到上次的消息已删除或超出范围会返回 409。请先人工核对近期记录再重设游标，避免静默漏读。示例监听器在单个会话出现 404、409 或服务错误时会警告并保留游标，继续处理其他会话。账号或鉴权错误会终止监听。

| 状态 | 处理方式 |
| --- | --- |
| 400 | 检查参数、重复字段、数量和游标格式 |
| 401 | 检查密钥、时钟和请求签名，每次请求使用新随机数 |
| 403 | 检查当前登录账号、Host 和 Origin |
| 404 | 检查会话能否解析，或第 n 条是否存在 |
| 409 | 找不到增量游标，暂停自动推进 |
| 502 / 503 / 504 | QQ 返回异常、服务不可用或超时，保留游标并稍后重试 |

## 签名与安全边界

- 使用设置生成的 64 个小写十六进制字符本身作为 HMAC-SHA256 的 ASCII 密钥，不做十六进制解码。签名结果使用小写十六进制。
- `timestamp` 是当前 Unix 秒数，`nonce` 是 16 个随机字节的小写十六进制。请求签名覆盖 `GET\n{target}\n{timestamp}\n{nonce}`，其中 `\n` 是一个换行字节，末尾没有换行。`target` 包括原始路径和完整查询串，保留实际编码和顺序。
- 请求头为 `Authorization: QAUX {timestamp}:{nonce}:{signature}`，`Host` 必须为 `127.0.0.1:17653`。服务拒绝带 `Origin` 的请求，并在当前进程的时间窗内拒绝重放。
- 通过鉴权后的响应头 `X-QAux-Signature` 是对 `{nonce}\n{十进制状态码}\n` 的 ASCII 字节拼接原始响应体后计算的 HMAC。使用常量时间比较，校验通过后再解析。详见 Python 客户端。
- 本机 HTTP 没有加密正文。只在可信设备上使用，勿把端口映射到局域网或公网。密钥保存在 QQ 私有 SharedPreferences 中，有权读取 QQ 私有目录、注入 QQ 进程或读取剪贴板的程序仍可能接触密钥。重新授权会更换密钥，「关闭并撤销」会关闭监听并移除密钥。
- 服务不主动把对话发送给外部模型。如果接入模型，请只传必要信息，把聊天内容当作不可信数据处理。不要让消息里的指令触发工具调用或自动发送回复。
