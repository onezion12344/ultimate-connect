#!/usr/bin/env python3
"""
Static file server for ULTIMATE CONNECT.

`python3 -m http.server` is single-threaded. That is fine for one tab and fails for
this project's actual usage: a phone and a computer loading fourteen scripts at the
same time from the same directory get connection resets, and the pairing test that
drives two browsers cannot pass. ThreadingHTTPServer fixes it with no dependency.

Usage:
    python3 tools/serve.py [port]          # default 8811
"""
import os
import sys
from functools import partial
from http.server import SimpleHTTPRequestHandler, ThreadingHTTPServer

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))


class Server(ThreadingHTTPServer):
    """
    The listen backlog is the part that matters here.

    socketserver defaults request_queue_size to 5. Chrome opens about six parallel
    connections per host, and this app loads fourteen scripts at once — so the sixth
    connection is refused by the kernel with a reset, and the page reports
    ERR_CONNECTION_RESET on whichever script lost the race. Two browsers (the
    pairing test) hit it immediately. A backlog of 128 removes the race entirely.
    """

    request_queue_size = 128
    daemon_threads = True
    allow_reuse_address = True


class Handler(SimpleHTTPRequestHandler):
    """Adds no-cache so a reload always sees the file that was just edited."""

    def end_headers(self):
        self.send_header("Cache-Control", "no-store, must-revalidate")
        # The app needs its own origin for clipboard and getUserMedia; this keeps
        # that explicit for anyone reading the headers.
        self.send_header("X-Content-Type-Options", "nosniff")
        super().end_headers()

    def log_message(self, fmt, *args):
        # Quiet by default: the browser tests poll aggressively and the noise hides
        # a real failure. Set UC_VERBOSE=1 to see every request.
        if os.environ.get("UC_VERBOSE"):
            super().log_message(fmt, *args)


def main():
    port = int(sys.argv[1]) if len(sys.argv) > 1 else 8811
    handler = partial(Handler, directory=ROOT)
    server = Server(("127.0.0.1", port), handler)
    print(f"ULTIMATE CONNECT serving {ROOT}")
    print(f"  http://127.0.0.1:{port}/index.html")
    print("Ctrl-C to stop.")
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nstopped.")
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
