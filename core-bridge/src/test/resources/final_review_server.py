"""Deterministic local core regressions: embedded/fetched sources and Player metadata gates."""
import json
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

counts = {}
lock = threading.Lock()
gates = {name: threading.Event() for name in ('player-failure', 'player-recovery')}
class Handler(BaseHTTPRequestHandler):
    def log_message(self, *args):
        pass
    def do_GET(self):
        path = self.path
        if path.startswith('/release/'):
            gates[path.removeprefix('/release/')].set()
            return self.reply({})
        if path == '/counts':
            with lock:
                return self.reply(dict(counts))
        with lock:
            counts[path] = count = counts.get(path, 0) + 1
        if path == '/manifest.json':
            return self.reply({'id':'org.kleer.final-review','version':'1.0.0','name':'Both origins','types':['movie'], 'resources':['meta','stream'], 'catalogs':[]})
        if path.startswith('/meta/movie/'):
            if count == 2:
                gates['player-failure'].wait(20)
                return self.reply({}, 503)
            if count == 3:
                gates['player-recovery'].wait(20)
            return self.reply({'meta':{'id':'unsaved:opaque','type':'movie','name':'Unsaved title','videos':[{'id':'unsaved:opaque','title':'Title','released':'2020-01-01T00:00:00.000Z','streams':[{'name':'Embedded','url':'http://127.0.0.1/embedded?token=fixture-private'}]}]}})
        if path.startswith('/stream/movie/'):
            return self.reply({'streams':[{'name':'Fetched','url':'http://127.0.0.1/fetched?token=fixture-private','futureField':42}, {'name':'Fetched duplicate','url':'http://127.0.0.1/fetched?token=fixture-private'}]})
        self.reply({}, 404)
    def reply(self, body, status=200):
        data=json.dumps(body).encode()
        self.send_response(status)
        self.send_header('Content-Type','application/json')
        self.send_header('Content-Length',str(len(data)))
        self.end_headers()
        self.wfile.write(data)
server=ThreadingHTTPServer(('127.0.0.1',0),Handler)
print(f'http://127.0.0.1:{server.server_port}',flush=True)
server.serve_forever()
