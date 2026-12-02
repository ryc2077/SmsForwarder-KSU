#!/usr/bin/env python3
"""Wait for and assert the exact POST sequence the daemon should have sent.

Usage:
  check_posts.py --log <capture.log> --expect "10086:123456,10086:654321" --wait 150

- Waits up to --wait seconds for the capture log to contain exactly the expected
  POSTs to /sms, in order: `from` matches, `content` contains the code,
  `timestamp` is numeric.
- Exits 0 only on an exact match; exits 1 on timeout or mismatch
  (e.g. a duplicate POST makes the count wrong, so duplicates fail the check).
"""
import argparse
import json
import sys
import time
from urllib.parse import parse_qs


def load_posts(log_path):
    posts = []
    try:
        with open(log_path, encoding="utf-8") as f:
            for line in f:
                line = line.strip()
                if not line:
                    continue
                try:
                    rec = json.loads(line)
                except ValueError:
                    continue
                if rec.get("method") == "POST" and rec.get("path") == "/sms":
                    posts.append(rec)
    except FileNotFoundError:
        return []
    return posts


def fields(post):
    q = parse_qs(post.get("body", ""), keep_blank_values=True)
    return {k: v[0] for k, v in q.items()}


def describe(posts):
    out = []
    for p in posts:
        f = fields(p)
        out.append((f.get("from", ""), f.get("content", "")[:40], f.get("timestamp", "")))
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--log", required=True)
    ap.add_argument("--expect", required=True, help="comma list of from:code")
    ap.add_argument("--wait", type=int, default=60)
    args = ap.parse_args()
    want = [tuple(x.split(":", 1)) for x in args.expect.split(",") if x]
    deadline = time.time() + args.wait
    while True:
        posts = load_posts(args.log)
        if len(posts) == len(want):
            ok = True
            for i, (frm, code) in enumerate(want):
                f = fields(posts[i])
                if f.get("from") != frm or code not in f.get("content", ""):
                    ok = False
                    break
                if not f.get("timestamp", "").isdigit():
                    ok = False
                    break
            if ok:
                print("OK: got expected %d POST(s): %s" % (len(posts), describe(posts)))
                return 0
        if time.time() >= deadline:
            print("FAIL: expected %s, got %s" % (want, describe(posts)))
            return 1
        time.sleep(2)


if __name__ == "__main__":
    sys.exit(main())
