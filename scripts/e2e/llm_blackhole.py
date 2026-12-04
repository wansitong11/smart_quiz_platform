"""本地黑洞端口：接受 TCP 连接后永不返回响应。

用途：让应用的模型调用真实地挂起，从而可以确定性地在任务执行过程中
kill -9 掉应用进程，构造出"worker 在途被杀"的真实场景。
进程被杀掉之后端口不再监听，后续调用立即连接失败，任务可以快速收敛。
"""

import socket
import sys
import threading


def hold(conn: socket.socket) -> None:
    try:
        conn.settimeout(5)
        try:
            conn.recv(65536)
        except OSError:
            pass
        # 收到请求后不写任何响应，客户端一直等到自己的读超时。
        threading.Event().wait(600)
    finally:
        try:
            conn.close()
        except OSError:
            pass


def main() -> None:
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 18999
    server = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    server.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    server.bind(("127.0.0.1", port))
    server.listen(128)
    print(f"[blackhole] listening on 127.0.0.1:{port}", flush=True)
    while True:
        conn, _ = server.accept()
        threading.Thread(target=hold, args=(conn,), daemon=True).start()


if __name__ == "__main__":
    main()
