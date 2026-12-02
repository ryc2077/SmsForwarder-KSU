#!/usr/bin/env python3
"""Tiny capture HTTP server for the daemon E2E test.

Logs every request as one JSON line:
  {"ts", "method", "path", "query", "body"}
Answers {"ok":true,"code":200,"msg":"success"} to everything, like the real server.

Usage: capture_server.py <port> <logfile>
"""
import json
import sys
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse


def main():
    port = int(sys.argv[1])
    log_path = sys.argv[2]

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def _handle(self):
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                length = 0
            body = self.rfile.read(length).decode("utf-8", "replace") if length else ""
            rec = {
                "ts": time.time(),
                "method": self.command,
                "path": urlparse(self.path).path,
                "query": urlparse(self.path).query,
                "body": body,
            }
            with open(log_path, "a", encoding="utf-8") as f:
                f.write(json.dumps(rec, ensure_ascii=False) + "\n")
            data = b'{"ok":true,"code":200,"msg":"success"}'
            self.send_response(200)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(data)))
            self.end_headers()
            self.wfile.write(data)

        do_POST = _handle
        do_GET = _handle

    ThreadingHTTPServer(("0.0.0.0", port), Handler).serve_forever()


if __name__ == "__main__":
    main()
