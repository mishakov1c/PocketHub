"""Disposable CI-only HTTPS test double for the approved PW-010 PC wire contract."""
import argparse, http.server, json, ssl
p=argparse.ArgumentParser();p.add_argument("--cert",required=True);p.add_argument("--key",required=True);args=p.parse_args()
PC="11111111-1111-4111-8111-111111111111"
INSTANCE="44444444-4444-4444-8444-444444444444"
SESSION="55555555-5555-4555-8555-555555555555"
TOKEN="A"*43
class Server(http.server.BaseHTTPRequestHandler):
    credentials={}
    playing=False
    def log_message(self,*args): pass
    def reply(self,code,data):
        raw=json.dumps(data,ensure_ascii=False,separators=(",",":")).encode()
        self.send_response(code);self.send_header("Content-Type","application/json; charset=utf-8")
        self.send_header("Content-Length",str(len(raw)));self.end_headers();self.wfile.write(raw)
    def state(self):
        return dict(pcId=PC,pcName="Синтетический ПК",instanceId=INSTANCE,available=True,sessionId=SESSION,revision="1",stateToken=TOKEN,
                    playing=Server.playing,title="Синтетический трек",artist="Автор",capabilities=dict(playPause=True,previous=True,next=True),status="ready")
    def auth(self):
        cid=self.headers.get("X-PW010-Client-Id")
        return cid in Server.credentials and self.headers.get("Authorization")=="Bearer "+Server.credentials[cid]
    def do_GET(self):
        if not self.auth(): return self.reply(401,dict(error="unauthorized"))
        if self.path=="/pw010/v1/pair/status":return self.reply(200,dict(status="accepted",pcId=PC,pcName="Синтетический ПК"))
        if self.path=="/pw010/v1/state":return self.reply(200,self.state())
        return self.reply(400,dict(error="invalid"))
    def do_POST(self):
        try:
            n=int(self.headers["Content-Length"]);assert 0<n<=4096
            body=json.loads(self.rfile.read(n))
        except Exception: return self.reply(400,dict(error="invalid"))
        if self.path=="/pw010/v1/pair/start":
            if body.get("proof")!=TOKEN:return self.reply(401,dict(error="unauthorized"))
            assert set(body)=={"proof","clientId","clientName","credential"}
            Server.credentials[body["clientId"]]=body["credential"]
            return self.reply(200,dict(status="pending",pcId=PC,pcName="Синтетический ПК"))
        if not self.auth():return self.reply(401,dict(error="unauthorized"))
        if self.path=="/pw010/v1/command":
            assert body["pcId"]==PC and body["instanceId"]==INSTANCE and body["sessionId"]==SESSION and body["stateToken"]==TOKEN and body["revision"]=="1"
            if body["action"]=="setPlaying":
                Server.playing=body["playing"]
            return self.reply(200,dict(result="accepted",state=self.state()))
        return self.reply(400,dict(error="invalid"))
server=http.server.ThreadingHTTPServer(("127.0.0.1",47610),Server)
ctx=ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER);ctx.minimum_version=ssl.TLSVersion.TLSv1_2;ctx.load_cert_chain(args.cert,args.key)
server.socket=ctx.wrap_socket(server.socket,server_side=True);server.serve_forever()
