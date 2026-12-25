#!/usr/bin/env python3
"""Finds the chat id of the Telegram group that receives notifications, sends a test message there and can store the
bot token and the chat id on Heroku.

Before running: create a bot with @BotFather and add it to the group.
Usage:          python3 scripts/telegram-setup.py [--app <heroku-app>]

The token is typed hidden and is never printed or written to a file. The prompts are Vietnamese for the shop owner.
"""
import argparse
import getpass
import json
import os
import subprocess
import sys
import urllib.error
import urllib.request

API = os.environ.get("TELEGRAM_API_BASE_URL", "https://api.telegram.org").rstrip("/")
TEST_MESSAGE = "✅ Kết nối thành công. Nhóm này sẽ nhận thông báo đơn hàng mới và lỗi hệ thống của The Pocket Shoes."


def call(token, method, payload=None):
    request = urllib.request.Request(f"{API}/bot{token}/{method}", data=json.dumps(payload or {}).encode(),
                                     headers={"Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(request, timeout=20) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        try:
            return json.load(error)
        except ValueError:
            return {"ok": False, "error_code": error.code, "description": str(error.reason)}
    except urllib.error.URLError as error:
        sys.exit(f"Không kết nối được tới Telegram: {error.reason}")


def group_chats(updates):
    """Groups and channels the bot is in, from the bot's recent updates (oldest first, so the latest state wins)."""
    chats = {}
    for update in updates:
        membership = update.get("my_chat_member") or {}
        for field in ("message", "edited_message", "channel_post", "my_chat_member"):
            chat = (update.get(field) or {}).get("chat")
            if chat and chat.get("type") in ("group", "supergroup", "channel"):
                chats[chat["id"]] = chat
        if (membership.get("new_chat_member") or {}).get("status") in ("left", "kicked"):
            chats.pop(membership["chat"]["id"], None)
        message = update.get("message") or {}
        # A group gets a new id when Telegram turns it into a supergroup; the old id stops working.
        if "migrate_to_chat_id" in message:
            old = chats.pop(message["chat"]["id"], {})
            chats[message["migrate_to_chat_id"]] = {**old, "id": message["migrate_to_chat_id"], "type": "supergroup"}
        if "migrate_from_chat_id" in message:
            chats.pop(message["migrate_from_chat_id"], None)
    return list(chats.values())


def ask(prompt):
    try:
        return input(prompt).strip()
    except EOFError:
        return ""


def main():
    parser = argparse.ArgumentParser(description="Thiết lập thông báo Telegram cho backend.")
    parser.add_argument("--app", default="thepocketshoes", help="tên app Heroku (mặc định: thepocketshoes)")
    app = parser.parse_args().app

    token = (os.environ.get("TELEGRAM_BOT_TOKEN")
             or getpass.getpass("Dán token của bot (màn hình không hiện gì) rồi bấm Enter: ")).strip()
    me = call(token, "getMe")
    if not me.get("ok"):
        sys.exit(f"Token không dùng được ({me.get('description')}). Lấy lại token ở @BotFather bằng lệnh /token.")
    bot = me["result"]["username"]
    print(f"Bot: @{bot}")

    updates = call(token, "getUpdates")
    if not updates.get("ok"):
        if updates.get("error_code") == 409:
            sys.exit("Bot này đang được một chương trình khác sử dụng. Hãy tạo một bot riêng cho việc thông báo.")
        sys.exit(f"Telegram trả lỗi: {updates.get('description')}")
    chats = group_chats(updates["result"])
    if not chats:
        sys.exit(f"Chưa thấy nhóm nào. Thêm @{bot} vào nhóm, gửi trong nhóm tin nhắn  /start@{bot}  rồi chạy lại lệnh này.")

    chat = chats[0]
    if len(chats) > 1:
        for index, candidate in enumerate(chats, 1):
            print(f"  {index}. {candidate.get('title', '(không tên)')}")
        choice = ask("Chọn số thứ tự của nhóm nhận thông báo: ")
        if not choice.isdigit() or not 1 <= int(choice) <= len(chats):
            sys.exit("Lựa chọn không hợp lệ.")
        chat = chats[int(choice) - 1]

    chat_id = chat["id"]
    sent = call(token, "sendMessage", {"chat_id": chat_id, "text": TEST_MESSAGE})
    migrated = (sent.get("parameters") or {}).get("migrate_to_chat_id")
    if migrated:
        chat_id = migrated
        sent = call(token, "sendMessage", {"chat_id": chat_id, "text": TEST_MESSAGE})
    if not sent.get("ok"):
        sys.exit(f"Không gửi được tin thử vào nhóm: {sent.get('description')}")
    print(f"Đã gửi một tin thử vào nhóm \"{chat.get('title', '')}\". Mã nhóm (TELEGRAM_CHAT_ID): {chat_id}")

    answer = ask(f"Lưu token và mã nhóm lên Heroku app \"{app}\"? Backend sẽ khởi động lại một lần. [y/N]: ")
    if answer.lower() not in ("y", "yes", "c", "co", "có"):
        print(f"Chưa lưu. Khi cần, chạy:\n  heroku config:set TELEGRAM_CHAT_ID={chat_id} TELEGRAM_BOT_TOKEN=<token> -a {app}")
        return
    # stdout is discarded because the Heroku CLI echoes the values it sets.
    try:
        result = subprocess.run(["heroku", "config:set", f"TELEGRAM_BOT_TOKEN={token}", f"TELEGRAM_CHAT_ID={chat_id}", "-a", app],
                                stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    except FileNotFoundError:
        sys.exit("Không tìm thấy lệnh heroku trên máy này.")
    if result.returncode != 0:
        sys.exit("Heroku báo lỗi:\n" + result.stderr.replace(token, "***"))
    print("Đã lưu lên Heroku. Thông báo hoạt động sau khi backend bản mới được deploy.")


if __name__ == "__main__":
    main()
