"""Real HTTP assertions: run with python3 -m unittest discover -s fixtures/tests -v."""
import http.client
import json
import threading
import time
import unittest
from concurrent.futures import ThreadPoolExecutor
from urllib.parse import urlsplit

from fixtures.server import create_server


class FixtureHttpTest(unittest.TestCase):
    def setUp(self):
        self.server = create_server(port=0)
        self.thread = threading.Thread(target=self.server.serve_forever, daemon=True)
        self.thread.start()
        self.base = "http://127.0.0.1:%d" % self.server.server_port

    def tearDown(self):
        self.server.shutdown()
        self.server.server_close()
        self.thread.join()

    def get(self, path, headers=None, method="GET"):
        connection = http.client.HTTPConnection("127.0.0.1", self.server.server_port, timeout=3)
        connection.request(method, path, headers=headers or {})
        response = connection.getresponse()
        result = response.status, dict(response.getheaders()), response.read()
        connection.close()
        return result

    def payload(self, path):
        status, _, body = self.get(path)
        self.assertEqual(200, status)
        return json.loads(body)

    def test_configurations_keep_same_manifest_id_with_distinct_transport_routes(self):
        prefixes = ["/comet", "/comet/config-one", "/comet/config-two",
                    "/comet/s/fixture-secret-token",
                    "/comet/config%2Fwith%2Breserved%3D%E9%9B%AA",
                    "/deployment/comet/s/fixture-secret-token/eyJrZXkiOiJhL2I9In0%3D"]
        for prefix in prefixes:
            manifest = self.payload(prefix + "/manifest.json")
            self.assertEqual("org.kleer.fixture.comet", manifest["id"])
            streams = self.payload(prefix + "/stream/series/kitsu:123:7.json")["streams"]
            self.assertTrue(streams)
        names = [self.payload(p + "/manifest.json")["name"] for p in prefixes[1:3]]
        self.assertNotEqual(*names)
        paths = [request["path"] for request in self.server.requests]
        for prefix in prefixes:
            self.assertIn(prefix + "/stream/series/kitsu:123:7.json", paths)
        self.assertEqual(404, self.get("/comet/s/wrong-token/manifest.json")[0])

    def test_catalog_search_pagination_and_episode_identity(self):
        manifest = self.payload("/catalog-addon/manifest.json")
        search = next(c for c in manifest["catalogs"] if c["id"] == "search")
        self.assertTrue(search["extra"][0]["isRequired"])
        self.assertEqual(400, self.get("/catalog-addon/catalog/movie/search.json")[0])
        first = self.payload("/catalog-addon/catalog/movie/featured.json")["metas"]
        self.assertEqual(100, len(first))
        self.assertEqual("tt1254207", first[0]["id"])
        self.assertEqual(100, len({item["id"] for item in first}))
        page = self.payload("/catalog-addon/catalog/movie/featured/skip=100.json")
        self.assertEqual("tt9000100", page["metas"][0]["id"])
        result = self.payload("/catalog-addon/catalog/movie/search/search=caf%C3%A9%20%26%20tea.json")
        self.assertIn("café & tea", result["metas"][0]["name"])
        for media_id, video_id in [("tt0903747", "tt0903747:1:1"), ("kitsu:123", "kitsu:123:7")]:
            meta = self.payload("/catalog-addon/meta/series/" + media_id + ".json")["meta"]
            self.assertIn(video_id, [video["id"] for video in meta["videos"]])
            streams = self.payload("/comet/stream/series/" + video_id + ".json")["streams"]
            self.assertIn(video_id, streams[0]["description"])
        self.assertTrue(self.payload("/comet/stream/movie/tt1254207.json")["streams"])
        self.assertEqual(400, self.get("/comet/stream/anime/kitsu:123:7.json")[0])

    def test_stream_order_notices_subtitles_and_no_media_prefetch(self):
        streams = self.payload("/comet/stream/movie/tt1254207.json")["streams"]
        self.assertEqual(["Fixture Direct A", "Fixture Direct B", "Fixture Torrent", "Fixture Notice", "Fixture Status"],
                         [s["name"] for s in streams])
        self.assertEqual(streams[0]["url"], streams[1]["url"])
        self.assertIn("infoHash", streams[2])
        self.assertNotIn("url", streams[3])
        self.assertEqual("Fixture Status", streams[4]["name"])
        self.assertEqual(1, len(self.server.requests))
        subs = self.payload("/catalog-addon/subtitles/series/kitsu:123:7.json")["subtitles"]
        status, headers, body = self.get(urlsplit(subs[0]["url"]).path)
        self.assertEqual(200, status)
        self.assertIn("text/vtt", headers["Content-Type"])
        self.assertTrue(body.startswith(b"WEBVTT"))

    def test_direct_playback_redirect_range_eof_and_no_head_requirement(self):
        stream = self.payload("/comet/stream/movie/tt1254207.json")["streams"][0]
        path = urlsplit(stream["url"]).path
        request_headers = stream["behaviorHints"]["proxyHeaders"]["request"]
        self.assertEqual(403, self.get(path)[0])
        status, headers, _ = self.get(path, request_headers)
        self.assertEqual(302, status)
        target = urlsplit(headers["Location"])
        self.assertEqual("token=fixture-playback-secret&opaque=a%2Fb%3D", target.query)
        status, headers, body = self.get(target.path + "?" + target.query, {**request_headers, "Range": "bytes=0-31"})
        self.assertEqual(206, status)
        self.assertEqual(32, len(body))
        self.assertIn(b"ftyp", body)
        length = int(headers["Content-Range"].split("/")[1])
        self.assertEqual("bytes 0-31/" + str(length), headers["Content-Range"])
        self.assertEqual(416, self.get(target.path, {"Range": "bytes=%d-" % length})[0])
        self.assertTrue(all(r["method"] == "GET" for r in self.server.requests))
        self.assertEqual(405, self.get(target.path, method="HEAD")[0])

    def test_deterministic_bytes_support_full_open_suffix_and_invalid_ranges(self):
        status, headers, body = self.get("/media/bytes.bin")
        self.assertEqual(200, status)
        self.assertEqual(bytes(range(256)) * 16, body)
        for value, expected, content_range in [
            ("bytes=1-3", b"\x01\x02\x03", "bytes 1-3/4096"),
            ("bytes=4093-", b"\xfd\xfe\xff", "bytes 4093-4095/4096"),
            ("bytes=-2", b"\xfe\xff", "bytes 4094-4095/4096"),
            ("bytes=4095-9999", b"\xff", "bytes 4095-4095/4096")]:
            status, headers, body = self.get("/media/bytes.bin", {"Range": value})
            self.assertEqual(206, status)
            self.assertEqual(expected, body)
            self.assertEqual(content_range, headers["Content-Range"])
        for value in ["bytes=4096-", "bytes=-0", "bytes=9-3", "bytes=0-2,4-6", "garbage"]:
            status, headers, _ = self.get("/media/bytes.bin", {"Range": value})
            self.assertEqual(416, status)
            self.assertEqual("bytes */4096", headers["Content-Range"])

    def test_broken_and_delayed_addons_leave_healthy_requests_responsive(self):
        self.assertEqual(503, self.get("/broken/manifest.json")[0])
        status, _, body = self.get("/malformed/manifest.json")
        self.assertEqual(200, status)
        with self.assertRaises(json.JSONDecodeError):
            json.loads(body)
        with ThreadPoolExecutor(max_workers=2) as pool:
            slow = pool.submit(self.get, "/slow/comet/stream/movie/tt1254207.json?delay_ms=400")
            time.sleep(.05)
            start = time.monotonic()
            self.assertEqual(200, self.get("/catalog-addon/manifest.json")[0])
            self.assertLess(time.monotonic() - start, .3)
            self.assertEqual(200, slow.result()[0])
        self.assertEqual(410, self.get("/playback/expired")[0])
        recorded = self.payload("/__requests")["requests"]
        self.assertIn("/slow/comet/stream/movie/tt1254207.json?delay_ms=400", [r["path"] for r in recorded])


if __name__ == "__main__":
    unittest.main()
