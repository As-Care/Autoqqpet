"""通过 USB 观察一次宠物分享操作。Ctrl-C 提前结束；仅输出诊断包的专用日志。"""
import argparse
import os
import secrets
import selectors
import subprocess
import time


def control(op, session):
    subprocess.run([
        "adb", "-d", "shell", "am", "broadcast", "--user", "current",
        "-a", "io.github.ascare.autoqqpet.SHARE_TRACE", "-p", "com.tencent.mobileqq",
        "--es", "op", op, "--ei", "session", str(session),
    ], check=True, stdout=subprocess.DEVNULL, timeout=10)


def record(seconds):
    session = secrets.randbelow(2**30) + 1
    marker = f"armed session={session} layers="
    ready = False
    since = subprocess.check_output(["adb", "-d", "shell", "date '+%m-%d %T.000'"],
                                    text=True, timeout=5).strip()
    started = time.monotonic()
    with subprocess.Popen(["adb", "-d", "logcat", "-v", "threadtime", "-T", since,
                           "AQPShareTrace:I", "*:S"], stdout=subprocess.PIPE) as logs:
        try:
            control("start", session)
            with selectors.DefaultSelector() as selector:
                selector.register(logs.stdout, selectors.EVENT_READ)
                pending = b""
                while time.monotonic() - started < seconds:
                    if not ready and time.monotonic() - started >= 10:
                        raise SystemExit("未收到已挂接入口的就绪记录，请先核对版本、QQ 作用域及进程。")
                    if not selector.select(timeout=0.3):
                        continue
                    chunk = os.read(logs.stdout.fileno(), 8192)
                    if not chunk:
                        raise SystemExit("ADB 日志连接已断开。")
                    *lines, pending = (pending + chunk).split(b"\n")
                    for raw in lines:
                        line = raw.decode(errors="replace")
                        if marker in line and "layers= " not in line:
                            if not ready:
                                print("已开始记录，可以操作。", flush=True)
                            ready = True
                        if ready or marker in line:
                            print(line, flush=True)
                if not ready:
                    raise SystemExit("未确认记录已开启。")
        finally:
            logs.terminate()
            try:
                control("stop", session)
            except (subprocess.SubprocessError, OSError):
                print("未收到停止确认，手机端的三分钟记录窗口将自动到期。", flush=True)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--seconds", type=int, choices=range(1, 181), metavar="1-180", default=180)
    try:
        record(parser.parse_args().seconds)
    except KeyboardInterrupt:
        pass
