"""Validate release inputs on an ephemeral GitHub-hosted runner without printing secrets."""
import base64
import hashlib
import http.client
import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET

from check_public_tree import REPORT_TOKEN, approved_identity, check_content
from verify_release_apk import CERT


def required(name):
    value = os.environ.get(name, "")
    if not value.strip():
        raise ValueError(f"缺少 {name}")
    return value


def prepare_signing(directory):
    identity = base64.b64decode(required("CARO_IDENTITY_B64"), validate=True)
    if not approved_identity(identity):
        raise ValueError("身份文件与项目要求不符")
    store = directory / "release.p12"
    store.write_bytes(base64.b64decode(required("CARO_RELEASE_KEYSTORE_B64"), validate=True))
    password = required("CARO_RELEASE_KEY_PASSWORD")
    if any(c in password for c in "\r\n\\") or password != password.strip():
        raise ValueError("签名密码不能直接写入 Java Properties")
    cert = subprocess.run(
        ["keytool", "-exportcert", "-alias", "caro", "-keystore", str(store),
         "-storetype", "PKCS12", "-storepass:env", "CARO_RELEASE_KEY_PASSWORD"],
        capture_output=True, check=False,
    )
    if cert.returncode or hashlib.sha256(cert.stdout).hexdigest() != CERT:
        raise ValueError("签名库、密码、别名或证书指纹不匹配")
    (directory / "identity.json").write_bytes(identity)
    (directory / "signing.properties").write_text(
        f"storeFile={store}\nstorePassword={password}\nkeyAlias=caro\nkeyPassword={password}\n"
    )
    print("身份、签名密码与证书指纹检查通过")


def check_gitee():
    token = required("GITEE_TOKEN")
    if token == required("CARO_REPORT_TOKEN") or token.encode() == REPORT_TOKEN:
        raise ValueError("发布令牌与诊断令牌重复，请设置独立的 GITEE_TOKEN")
    # Only request the Git receive-pack advertisement. No POST, refs or Git objects are sent.
    auth = base64.b64encode(f"Car_O:{token}".encode()).decode()
    conn = http.client.HTTPSConnection("gitee.com", timeout=30)
    try:
        conn.request("GET", "/Car_O/CarO.git/info/refs?service=git-receive-pack",
                     headers={"Authorization": "Basic " + auth, "User-Agent": "git/2.43.0"})
        reply = conn.getresponse()
        if (reply.status != 200 or reply.headers.get_content_type() !=
                "application/x-git-receive-pack-advertisement" or b"refs/heads/master" not in reply.read()):
            raise ValueError(f"Gitee 推送端点检查失败，HTTP {reply.status}")
    finally:
        conn.close()
    print("Gitee 发布凭据独立，推送端点检查通过（未写入）")


def check_tests(root):
    # After a module split, the app task alone can succeed with NO-SOURCE.
    total = 0
    for report in root.glob("**/build/test-results/testReleaseUnitTest/TEST-*.xml"):
        suite = ET.parse(report).getroot()
        if int(suite.get("failures", 0)) or int(suite.get("errors", 0)):
            raise ValueError("Release 单测存在失败用例")
        total += int(suite.get("tests", 0)) - int(suite.get("skipped", 0))
    if total < 1:
        raise ValueError("未执行 Release 单测，禁止发布")
    print(f"Release 单测通过 {total} 项")


def main():
    task = sys.argv[1]
    if task == "gitee":
        check_gitee()
    elif task == "signing":
        os.umask(0o077)
        directory = Path(required("RUNNER_TEMP")) / "caro-signing"
        directory.mkdir(mode=0o700)
        prepare_signing(directory)
    elif task == "tests":
        check_tests(Path.cwd())
    elif task == "notes":
        notes = required("RELEASE_NOTES").replace("；", "\n").strip()
        check_content(notes.encode(), "更新日志")
        (Path(required("RUNNER_TEMP")) / "notes.md").write_text(notes + "\n", encoding="utf-8")
    else:
        raise ValueError("未知检查类型")


if __name__ == "__main__":
    main()
