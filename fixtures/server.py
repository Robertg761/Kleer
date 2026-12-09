"""Deterministic Stremio/Comet HTTP fixtures; Python standard library only.

Only synthetic tokens occur here. /__requests deliberately retains raw synthetic
paths so client tests can assert transport fidelity. Access logs are disabled.
"""
import argparse
import json
from pathlib import Path
import re
import threading
import time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import parse_qs, unquote, urlsplit

ROOT = Path(__file__).resolve().parent
COMET_PREFIXES = {
    "/comet": "Default",
    "/comet/config-one": "Configuration One",
    "/comet/config-two": "Configuration Two",
    "/comet/s/fixture-secret-token": "Protected",
    "/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D": "Protected Configured",
    "/deployment/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D": "Deployment Protected Configured",
    "/comet/config%2Fwith%2Breserved%3D%E9%9B%AA": "Reserved Unicode Configuration",
}
SUBTITLE = b"WEBVTT\n\n00:00:00.000 --> 00:00:05.000\nKleer synthetic subtitle\n\n00:01:30.000 --> 00:01:35.000\nResume check at ninety seconds\n"


class FixtureServer(ThreadingHTTPServer):
    daemon_threads = True

    def __init__(self, host, port, public_base):
        super().__init__((host, port), Handler)
        self.requests = []
        self.request_lock = threading.Lock()
        address = "127.0.0.1" if host == "0.0.0.0" else host
        self.public_base = (public_base or "http://%s:%d" % (address, self.server_port)).rstrip("/")


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass

    def reply(self, status, body=b"", content_type="application/json", headers=None):
        self.send_response(status)
        self.send_header("Content-Type", content_type)
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Cache-Control", "no-store")
        for name, value in (headers or {}).items():
            self.send_header(name, value)
        self.end_headers()
        if self.command != "HEAD":
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass  # Cancellation of a slow fixture is expected.

    def json(self, status, payload):
        self.reply(status, json.dumps(payload, ensure_ascii=False).encode("utf-8"))

    def record(self):
        with self.server.request_lock:
            self.server.requests.append({"method": self.command, "path": self.path,
                                         "range": self.headers.get("Range"),
                                         "fixtureToken": self.headers.get("X-Fixture-Token")})

    def do_HEAD(self):
        self.record()
        self.reply(405, headers={"Allow": "GET"})

    def do_GET(self):
        self.record()
        split = urlsplit(self.path)
        path = split.path  # Do not decode the addon transport prefix.
        query = parse_qs(split.query)
        if path == "/__requests":
            with self.server.request_lock:
                requests = list(self.server.requests)
            return self.json(200, {"requests": requests})
        if path.startswith("/broken/"):
            return self.json(503, {"error": "Synthetic addon unavailable"})
        if path.startswith("/malformed/"):
            return self.reply(200, b'{"synthetic": invalid json')
        if path.startswith("/slow/"):
            try:
                delay_ms = min(5000, max(0, int(query.get("delay_ms", ["500"])[0])))
            except ValueError:
                return self.json(400, {"error": "Invalid delay_ms"})
            time.sleep(delay_ms / 1000)
            path = path[len("/slow"):]
        if path == "/playback/expired":
            return self.json(410, {"error": "Synthetic playback URL expired"})
        if path == "/playback/direct":
            if self.headers.get("X-Fixture-Token") != "fixture-request-secret":
                return self.json(403, {"error": "Missing fixture playback header"})
            return self.reply(302, headers={"Location": self.server.public_base +
                "/media/test-pattern.mp4?token=fixture-playback-secret&opaque=a%2Fb%3D"})
        if path == "/media/bytes.bin":
            return self.media(bytes(range(256)) * 16, "application/octet-stream")
        if path in ("/media/test-pattern.mp4", "/media/status.mp4"):
            asset = ROOT / "media/test-pattern.mp4"
            if not asset.exists():
                return self.json(503, {"error": "Generate original test video; see fixtures/README.md"})
            return self.media(asset.read_bytes(), "video/mp4")
        if path == "/subtitles/en.vtt":
            return self.reply(200, SUBTITLE, "text/vtt; charset=utf-8")
        prefix = next((p for p in sorted(COMET_PREFIXES, key=len, reverse=True)
                       if path.startswith(p + "/")), None)
        if prefix:
            relative = path[len(prefix) + 1:]
            if relative == "manifest.json":
                manifest = json.loads((ROOT / "addons/comet.json").read_text())
                manifest["name"] += " — " + COMET_PREFIXES[prefix]
                return self.json(200, manifest)
            if relative.split("/", 1)[0] not in ("stream", "catalog", "meta", "subtitles"):
                return self.json(404, {"error": "Unknown synthetic addon prefix"})
            return self.resource(relative, comet=True)
        if path.startswith("/catalog-addon/"):
            relative = path[len("/catalog-addon/"):]
            if relative == "manifest.json":
                return self.reply(200, (ROOT / "addons/catalog.json").read_bytes())
            return self.resource(relative, comet=False)
        self.json(404, {"error": "Unknown synthetic fixture route"})

    def media(self, data, content_type):
        size = len(data)
        headers = {"Accept-Ranges": "bytes"}
        value = self.headers.get("Range")
        if value is None:
            return self.reply(200, data, content_type, headers)
        match = re.fullmatch(r"bytes=(\d*)-(\d*)", value)
        try:
            if not match or not any(match.groups()):
                raise ValueError
            first, last = match.groups()
            if first:
                start = int(first)
                end = min(size - 1, int(last)) if last else size - 1
            else:
                length = int(last)
                if length <= 0:
                    raise ValueError
                start, end = max(0, size - length), size - 1
            if start >= size or end < start:
                raise ValueError
        except ValueError:
            return self.reply(416, headers={**headers, "Content-Range": "bytes */%d" % size})
        headers["Content-Range"] = "bytes %d-%d/%d" % (start, end, size)
        self.reply(206, data[start:end + 1], content_type, headers)

    def resource(self, relative, comet):
        match = re.fullmatch(r"(catalog|meta|stream|subtitles)/(movie|series)/([^/]+?)(?:/([^/]+))?\.json", relative)
        if not match:
            return self.json(400, {"error": "Unsupported resource, type or ID"})
        resource, media_type, encoded_id, encoded_extras = match.groups()
        media_id = unquote(encoded_id)
        if comet:
            if resource != "stream" or not media_id.startswith(("tt", "kitsu:")):
                return self.json(400, {"error": "Unsupported stream resource or ID prefix"})
            return self.json(200, {"streams": self.streams(media_id)})
        if resource == "stream":
            return self.json(404, {"error": "Catalog addon has no stream resource"})
        if resource == "subtitles":
            return self.json(200, {"subtitles": [{"id": "fixture-en", "lang": "eng",
                "url": self.server.public_base + "/subtitles/en.vtt"}]})
        if resource == "meta":
            meta = self.meta(media_type, media_id)
            return self.json(200, {"meta": meta})
        extras = parse_qs(encoded_extras or "")
        extras.update(parse_qs(urlsplit(self.path).query))
        if media_id not in ("featured", "search"):
            return self.json(404, {"error": "Unknown fixture catalog"})
        if media_id == "search" and not extras.get("search"):
            return self.json(400, {"error": "search extra is required"})
        try:
            skip = int(extras.get("skip", ["0"])[0])
            if skip < 0:
                raise ValueError
        except ValueError:
            return self.json(400, {"error": "Invalid skip extra"})
        if skip:
            metas = [self.meta(media_type, "tt%d" % (9000000 + skip))] if skip < 200 else []
        elif media_type == "series":
            metas = [self.meta("series", "tt0903747"), self.meta("series", "kitsu:123")]
        else:
            metas = [self.meta("movie", "tt1254207")]
            if media_id == "featured":
                metas += [self.meta("movie", "tt%d" % (9000000 + index)) for index in range(1, 100)]
        if media_id == "search":
            for meta in metas:
                meta["name"] = "Fixture search: " + extras["search"][0]
        self.json(200, {"metas": metas})

    def meta(self, media_type, media_id):
        meta = {"id": media_id, "type": media_type, "name": "Synthetic " + media_id,
                "description": "Fixture metadata; playback is an original 125-second test pattern.",
                "releaseInfo": "2026", "runtime": "2 min"}
        if media_type == "series" and media_id == "tt0000303":
            # Three episodes, for moving from one to the next.
            meta["videos"] = [{"id": "%s:1:%d" % (media_id, episode), "title": "Synthetic episode %d" % episode,
                "season": 1, "episode": episode, "released": "2026-01-0%dT00:00:00.000Z" % episode}
                for episode in (1, 2, 3)]
        elif media_type == "series" and media_id == "tt0000404":
            # Two seasons, a special and an episode not out yet, for marking a whole series.
            meta["videos"] = [{"id": "%s:%d:%d" % (media_id, season, episode), "title": "Synthetic %dx%d" % (season, episode),
                "season": season, "episode": episode, "released": released}
                for season, episode, released in ((0, 1, "2025-12-01T00:00:00.000Z"), (1, 1, "2026-01-01T00:00:00.000Z"),
                    (1, 2, "2026-01-08T00:00:00.000Z"), (2, 1, "2026-02-01T00:00:00.000Z"), (2, 2, "2099-01-01T00:00:00.000Z"))]
        elif media_type == "series":
            kitsu = media_id.startswith("kitsu:")
            meta["videos"] = [{"id": media_id + (":7" if kitsu else ":1:1"),
                "title": "Synthetic episode", "season": 1, "episode": 7 if kitsu else 1,
                "released": "2026-01-01T00:00:00.000Z"}]
        return meta

    def streams(self, media_id):
        base = self.server.public_base
        direct = {"url": base + "/playback/direct",
                  "description": "Synthetic release for " + media_id,
                  "behaviorHints": {"proxyHeaders": {"request": {"X-Fixture-Token": "fixture-request-secret"}}},
                  "subtitles": [{"id": "fixture-en", "lang": "eng", "url": base + "/subtitles/en.vtt"}]}
        return [{**direct, "name": "Fixture Direct A", "title": "Provider A • original H.264/AAC test pattern"},
                {**direct, "name": "Fixture Direct B", "title": "Provider B • distinct provider, same playback URL"},
                {"name": "Fixture Torrent", "title": "Synthetic unavailable torrent reference — never seeded",
                 "infoHash": "0123456789abcdef0123456789abcdef01234567", "fileIdx": 0, "sources": []},
                {"name": "Fixture Notice", "description": "Synthetic provider notice; no playable source"},
                {"name": "Fixture Status", "description": "Synthetic playback status video, not the requested title",
                 "url": base + "/media/status.mp4", "behaviorHints": {"notWebReady": True}}]


def create_server(host="127.0.0.1", port=8765, public_base=None):
    return FixtureServer(host, port, public_base)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    parser.add_argument("--public-base", help="URL reachable by the device, e.g. http://10.0.2.2:8765")
    args = parser.parse_args()
    server = create_server(args.host, args.port, args.public_base)
    print("Fixture server:", server.public_base, flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()


if __name__ == "__main__":
    main()
