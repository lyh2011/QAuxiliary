"""Read authorized QQNT conversations locally. Python 3.9+, standard library only."""

import argparse
import getpass
import hashlib
import hmac
import http.client
import json
import os
import re
import secrets
import time
from urllib.parse import urlencode


class MessageClient:
    def __init__(self, key: str):
        if not re.fullmatch(r"[0-9a-f]{64}", key):
            raise ValueError("请使用设置里生成的 64 位小写十六进制密钥")
        self._key = key.encode("ascii")

    def _sign(self, data: bytes) -> str:
        return hmac.new(self._key, data, hashlib.sha256).hexdigest()

    def _get(self, target: str) -> dict:
        timestamp = int(time.time())
        nonce = secrets.token_hex(16)
        signature = self._sign(f"GET\n{target}\n{timestamp}\n{nonce}".encode("ascii"))
        auth = f"QAUX {timestamp}:{nonce}:{signature}"
        # Use a direct socket. Never follow redirects, read proxy settings or send the secret.
        conn = http.client.HTTPConnection("127.0.0.1", 17653, timeout=15)
        try:
            conn.request("GET", target, headers={"Authorization": auth})
            response = conn.getresponse()
            if response.status == 401:
                raise PermissionError("鉴权失败，请检查密钥和两端的系统时间")
            body = response.read(8 * 1024 * 1024 + 1)
            expected = self._sign(f"{nonce}\n{response.status}\n".encode("ascii") + body)
            if not hmac.compare_digest(response.getheader("X-QAux-Signature", ""), expected):
                raise PermissionError("响应签名无效或响应过大，已拒绝使用")
            result = json.loads(body)
            if response.status != 200:
                raise RuntimeError(f"HTTP {response.status} {result['error']}")
            return result
        finally:
            conn.close()

    def chats(self) -> list:
        return self._get("/v1/chats")["chats"]

    def messages(self, chat: str, *, limit=None, nth=None, after=None) -> dict:
        params = {"chat": chat, "limit": limit, "nth": nth, "after": after}
        return self._get("/v1/messages?" + urlencode({k: v for k, v in params.items() if v is not None}))

    def watch(self, interval=5):
        """Start at the current head of each chat. Keep cursors in memory, including for own messages."""
        cursors = {chat: self.messages(chat, limit=1)["cursor"] for chat in self.chats()}
        while True:
            time.sleep(interval)
            for chat, cursor in cursors.items():
                while True:
                    page = self.messages(chat, limit=100, after=cursor)
                    if cursor is None and len(page["messages"]) == 100:
                        raise RuntimeError("空会话首次轮询已满 100 条，请手动核对是否有遗漏")
                    for message in page["messages"]:
                        if not message["is_self"]:
                            yield chat, message
                    cursor = cursors[chat] = page["cursor"]
                    if not page["has_more"]:
                        break


def main():
    parser = argparse.ArgumentParser(description="读取本机 QAuxiliary 已授权的 QQ 消息")
    parser.add_argument("chat", nargs="?", help="private:好友QQ号 或 group:群号，省略时列出已授权会话")
    parser.add_argument("--watch", action="store_true", help="仅输出启动后收到的新消息，排除本人发送")
    count = parser.add_mutually_exclusive_group()
    count.add_argument("--limit", type=int)
    count.add_argument("--nth", type=int)
    parser.add_argument("--after", help="上次成功处理的消息 ID")
    args = parser.parse_args()
    if args.nth is not None and args.after is not None:
        parser.error("--nth 和 --after 不能同时使用")
    if (args.watch and args.chat) or (not args.chat and any(v is not None for v in (args.limit, args.nth, args.after))):
        parser.error("--watch 单独使用，查询参数需指定会话")
    key = os.environ.get("QAUX_MESSAGE_KEY") or getpass.getpass("访问密钥（不回显）: ")
    client = MessageClient(key.strip())
    if args.watch:
        for chat, message in client.watch():
            print(json.dumps({"chat": chat, **message}, ensure_ascii=False), flush=True)
    else:
        result = client.messages(args.chat, limit=args.limit, nth=args.nth, after=args.after) if args.chat else client.chats()
        print(json.dumps(result, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
    except (OSError, RuntimeError, ValueError, http.client.HTTPException) as error:
        raise SystemExit(str(error)) from error
