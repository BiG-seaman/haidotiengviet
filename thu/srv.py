import http.server,re
D=open('thu/s57vn.hdp','rb').read(); C=[1]
class H(http.server.BaseHTTPRequestHandler):
    def do_GET(s):
        print('KHO',s.path,s.headers.get('X-HD-Id'),s.headers.get('Range'),flush=True)
        if s.headers.get('X-HD-Id')!='A11111111111' or s.path!='/vec/get/s57vn.hdp': s.send_response(403); s.end_headers(); return
        m=re.match(r'bytes=(\d+)-',s.headers.get('Range') or ''); o=int(m[1]) if m else 0; d=D[o:]; s.send_response(206 if m else 200); s.send_header('Content-Type','application/octet-stream'); s.send_header('Content-Length',str(len(d))); s.end_headers()
        if C: C.pop(); s.wfile.write(d[:3000]); s.wfile.flush(); s.connection.close(); return
        s.wfile.write(d)
http.server.ThreadingHTTPServer(('0.0.0.0',18777),H).serve_forever()
