#!/usr/bin/env python3
"""Lets the shop owner grant the backend access to a Google Drive for automatic backups, checks that it works and can
store the three values on Heroku.

Before running: in Google Cloud, enable the Google Drive API, publish the OAuth consent screen ("In production") and
create an OAuth client of type "Desktop app" (see docs/deploy-heroku-mongodb-r2.md).
Usage:          python3 scripts/google-drive-setup.py [--app <heroku-app>]

The backend only gets the drive.file scope: it sees the files and folders it creates itself, nothing else in the Drive.
The client secret is typed hidden; neither it nor the refresh token is printed or written to a file. The prompts are
Vietnamese for the shop owner.
"""
import argparse
import base64
import getpass
import hashlib
import http.server
import json
import os
import secrets
import subprocess
import sys
import urllib.error
import urllib.parse
import urllib.request
import webbrowser

AUTH_URL = "https://accounts.google.com/o/oauth2/v2/auth"
TOKEN_URL = os.environ.get("GOOGLE_TOKEN_URL", "https://oauth2.googleapis.com/token")
API = os.environ.get("GOOGLE_API_BASE_URL", "https://www.googleapis.com").rstrip("/")
SCOPE = "https://www.googleapis.com/auth/drive.file"
FOLDER_TYPE = "application/vnd.google-apps.folder"
# Keep in line with app.backup.drive.folder-name: the backend looks for this folder by name.
FOLDER_NAME = os.environ.get("GOOGLE_DRIVE_BACKUP_FOLDER", "The Pocket Shoes - Sao luu")
WAIT_SECONDS = 300


def post_form(url, fields):
    request = urllib.request.Request(url, data=urllib.parse.urlencode(fields).encode(),
                                     headers={"Content-Type": "application/x-www-form-urlencoded"})
    return read(request)


def drive(token, method, path, payload=None):
    request = urllib.request.Request(API + path, method=method,
                                     data=None if payload is None else json.dumps(payload).encode(),
                                     headers={"Authorization": f"Bearer {token}", "Content-Type": "application/json"})
    return read(request)


def read(request):
    """The JSON answer; errors come back as {"error": ...} like Google sends them."""
    try:
        with urllib.request.urlopen(request, timeout=30) as response:
            return json.load(response)
    except urllib.error.HTTPError as error:
        try:
            return json.load(error)
        except ValueError:
            return {"error": f"HTTP {error.code}"}
    except urllib.error.URLError as error:
        sys.exit(f"Không kết nối được tới Google: {error.reason}")


def error_text(answer):
    error = answer.get("error")
    if isinstance(error, dict):
        return error.get("message") or str(error.get("code"))
    return f"{error}: {answer.get('error_description', '')}".strip(": ")


def wait_for_code(server, state):
    """Serves the one redirect Google sends back to this computer and returns its authorization code."""
    result = {}

    class Handler(http.server.BaseHTTPRequestHandler):
        def do_GET(self):
            query = urllib.parse.parse_qs(urllib.parse.urlparse(self.path).query)
            if "state" not in query and "error" not in query:
                self.send_error(404)
                return
            result.update({key: values[0] for key, values in query.items()})
            ok = query.get("state", [""])[0] == state and "code" in query
            text = ("Đã cấp quyền xong. Bạn có thể đóng tab này và quay lại cửa sổ dòng lệnh." if ok
                    else "Chưa cấp được quyền. Hãy quay lại cửa sổ dòng lệnh để xem lý do.")
            body = f"<!doctype html><meta charset=utf-8><title>Google Drive</title><p>{text}</p>".encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)

        def log_message(self, *args):
            pass

    server.RequestHandlerClass = Handler
    server.timeout = WAIT_SECONDS
    while not result:
        server.handle_request()
        if not result and getattr(server, "timed_out", False):
            break
    if result.get("error"):
        sys.exit(f"Google từ chối cấp quyền: {result['error']}")
    if result.get("state") != state or "code" not in result:
        sys.exit("Không nhận được mã cấp quyền (hết thời gian chờ hoặc phản hồi không hợp lệ). Hãy chạy lại lệnh.")
    return result["code"]


class OneShotServer(http.server.HTTPServer):
    timed_out = False

    def handle_timeout(self):
        self.timed_out = True


def ask(prompt):
    try:
        return input(prompt).strip()
    except EOFError:
        return ""


def main():
    parser = argparse.ArgumentParser(description="Kết nối Google Drive để backend tự sao lưu.")
    parser.add_argument("--app", default="thepocketshoes", help="tên app Heroku (mặc định: thepocketshoes)")
    app = parser.parse_args().app

    client_id = (os.environ.get("GOOGLE_DRIVE_CLIENT_ID") or ask("Dán Client ID rồi bấm Enter: ")).strip()
    client_secret = (os.environ.get("GOOGLE_DRIVE_CLIENT_SECRET")
                     or getpass.getpass("Dán Client secret (màn hình không hiện gì) rồi bấm Enter: ")).strip()
    if not client_id.endswith(".apps.googleusercontent.com") or not client_secret:
        sys.exit("Client ID phải có dạng ...apps.googleusercontent.com và Client secret không được để trống.")

    server = OneShotServer(("127.0.0.1", 0), http.server.BaseHTTPRequestHandler)
    redirect_uri = f"http://127.0.0.1:{server.server_address[1]}"
    state = secrets.token_urlsafe(24)
    verifier = secrets.token_urlsafe(64)
    challenge = base64.urlsafe_b64encode(hashlib.sha256(verifier.encode()).digest()).rstrip(b"=").decode()
    url = AUTH_URL + "?" + urllib.parse.urlencode({
        "client_id": client_id, "redirect_uri": redirect_uri, "response_type": "code", "scope": SCOPE,
        # offline + consent: Google only hands out a refresh token when the consent screen is shown.
        "access_type": "offline", "prompt": "consent", "state": state,
        "code_challenge": challenge, "code_challenge_method": "S256"})
    print("Mở trang sau bằng trình duyệt, đăng nhập tài khoản Google sẽ chứa bản sao lưu và bấm Cho phép:\n")
    print(f"  {url}\n")
    webbrowser.open(url)
    print(f"Đang chờ bạn cấp quyền (tối đa {WAIT_SECONDS // 60} phút)...")
    code = wait_for_code(server, state)
    server.server_close()

    tokens = post_form(TOKEN_URL, {"grant_type": "authorization_code", "code": code, "client_id": client_id,
                                   "client_secret": client_secret, "redirect_uri": redirect_uri, "code_verifier": verifier})
    refresh_token = tokens.get("refresh_token")
    if not refresh_token:
        sys.exit(f"Google không trả mã làm mới ({error_text(tokens) if 'error' in tokens else 'thiếu refresh_token'}). "
                 "Kiểm tra lại Client ID, Client secret rồi chạy lại.")
    if SCOPE not in tokens.get("scope", SCOPE).split():
        sys.exit("Bạn chưa tick quyền truy cập Google Drive ở màn hình cấp quyền. Hãy chạy lại và cho phép quyền đó.")

    access_token = tokens["access_token"]
    query = f"name = '{FOLDER_NAME}' and mimeType = '{FOLDER_TYPE}' and 'root' in parents and trashed = false"
    found = drive(access_token, "GET", "/drive/v3/files?spaces=drive&fields=files(id)&q=" + urllib.parse.quote(query))
    if "error" in found:
        sys.exit(f"Google Drive trả lỗi: {error_text(found)}. Kiểm tra Google Drive API đã được bật cho project chưa.")
    if found.get("files"):
        folder_id = found["files"][0]["id"]
    else:
        created = drive(access_token, "POST", "/drive/v3/files?fields=id",
                        {"name": FOLDER_NAME, "mimeType": FOLDER_TYPE, "parents": ["root"]})
        if "error" in created:
            sys.exit(f"Không tạo được thư mục trên Drive: {error_text(created)}")
        folder_id = created["id"]
    print(f"Kết nối thành công. Thư mục sao lưu: https://drive.google.com/drive/folders/{folder_id}")

    # Google only reports an expiry for refresh tokens of apps whose consent screen is still in "Testing".
    if tokens.get("refresh_token_expires_in"):
        days = max(1, round(int(tokens["refresh_token_expires_in"]) / 86400))
        print(f"\nCẢNH BÁO: quyền vừa cấp sẽ hết hạn sau khoảng {days} ngày, vì màn hình đồng ý OAuth còn ở trạng thái "
              "\"Testing\".\nVào Google Cloud > Google Auth Platform > Audience, bấm \"Publish app\", rồi chạy lại lệnh này.")
        if ask("Vẫn lưu quyền tạm thời này? [y/N]: ").lower() not in ("y", "yes", "c", "co", "có"):
            return

    answer = ask(f"\nLưu kết nối lên Heroku app \"{app}\"? Backend sẽ khởi động lại một lần. [y/N]: ")
    if answer.lower() not in ("y", "yes", "c", "co", "có"):
        print("Chưa lưu. Chạy lại lệnh này khi bạn muốn lưu (mã làm mới không được in ra màn hình).")
        return
    # stdout is discarded because the Heroku CLI echoes the values it sets.
    try:
        result = subprocess.run(["heroku", "config:set", f"GOOGLE_DRIVE_CLIENT_ID={client_id}",
                                 f"GOOGLE_DRIVE_CLIENT_SECRET={client_secret}", f"GOOGLE_DRIVE_REFRESH_TOKEN={refresh_token}",
                                 "-a", app], stdout=subprocess.DEVNULL, stderr=subprocess.PIPE, text=True)
    except FileNotFoundError:
        sys.exit("Không tìm thấy lệnh heroku trên máy này.")
    if result.returncode != 0:
        sys.exit("Heroku báo lỗi:\n" + result.stderr.replace(client_secret, "***").replace(refresh_token, "***"))
    print("Đã lưu lên Heroku. Vào trang quản trị > Sao lưu dữ liệu và bấm \"Sao lưu lên Drive ngay\" để chạy lần đầu.")


if __name__ == "__main__":
    main()
