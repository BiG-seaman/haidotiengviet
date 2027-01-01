# chuẩn bị bản thử: kho giả ở máy chạy, chìa khoá giả, một ô S-57 mẫu của GDAL
import base64,os,re,subprocess,sys,json,zipfile
sys.path.insert(0,'tools'); import s57_pack
key=os.urandom(32); open('thu/key','w').write(base64.b64encode(key).decode())
with zipfile.ZipFile('thu/mau.zip','w') as z: z.write('thu/1B5X02NE.000','ENC_ROOT/1B5X02NE.000')
s57_pack.pack(open('thu/mau.zip','rb').read(),key,1,'thu/s57vn.hdp')
L='https://haido-license.cong0586568569.workers.dev'; T='http://10.0.2.2:18777'
p='app/src/main/assets/index.html'; s=open(p,encoding='utf8').read().replace(L,T)
J=open('thu/test.js',encoding='utf8').read().replace('@KEY@',base64.b64encode(key).decode())
s=s.replace('</body>','<script>'+J+'</script></body>') if '</body>' in s else s+'<script>'+J+'</script>'
open(p,'w',encoding='utf8').write(s)
p='app/src/main/java/vn/haido/mo/MainActivity.java'; s=open(p,encoding='utf8').read(); assert '"https://haido-license."' in s; s=s.replace('"https://haido-license."','"http://10.0.2.2"')
s=s.replace('web.loadUrl("https://" + HOST + "/index.html");','WebView.setWebContentsDebuggingEnabled(true); web.loadUrl("https://" + HOST + "/index.html");'); open(p,'w',encoding='utf8').write(s)
for p in ('app/src/main/AndroidManifest.xml',): s=open(p,encoding='utf8').read(); s=re.sub(r'android:usesCleartextTraffic="\w+"','',s); s=s.replace('<application','<application android:usesCleartextTraffic="true"',1); open(p,'w',encoding='utf8').write(s)
