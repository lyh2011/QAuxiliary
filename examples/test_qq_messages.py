"""Run with python -m unittest discover -s examples."""

import unittest
from unittest.mock import Mock, patch

from qq_messages import MessageClient, MessageError


def snapshot(heads):
    return {"scope": "all", "captured_at": 100, "heads": heads}


def page(*ids, more=False):
    messages = [{"id": str(i), "time": i, "is_self": i == 103} for i in ids]
    return {"messages": messages, "cursor": messages[-1]["id"], "has_more": more}


@patch("qq_messages.time.sleep")
class WatchTest(unittest.TestCase):
    def test_new_chats_without_polling_idle_history(self, sleep):
        client = MessageClient("0" * 64)
        client.snapshot = Mock(side_effect=[
            snapshot({"group:12345": "99"}),
            snapshot({"group:12345": "99", "private:10001": "101"}),
            snapshot({"group:12345": "104", "private:10001": "101"}),
        ])
        client.messages = Mock(side_effect=[page(90, 101), page(102, 103, more=True), page(104)])
        watch = client.watch()
        self.assertEqual([next(watch)[1]["id"] for _ in range(3)], ["101", "102", "104"])
        self.assertEqual([c.kwargs["after"] for c in client.messages.call_args_list], [None, "99", "103"])

    def test_missing_anchor_does_not_block_other_chats(self, sleep):
        client = MessageClient("0" * 64)
        client.snapshot = Mock(side_effect=[
            snapshot({"group:12345": "89"}),
            snapshot({"group:12345": "102", "private:10001": "101"}),
        ])
        client.messages = Mock(side_effect=[MessageError(409, "cursor_not_found"), page(101)])
        with self.assertWarnsRegex(UserWarning, "cursor_not_found"):
            self.assertEqual(next(client.watch())[0], "private:10001")
