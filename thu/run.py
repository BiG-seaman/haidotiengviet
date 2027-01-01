import subprocess,time,re,sys
A=lambda *a,**k:subprocess.run(['adb',*a],capture_output=True,text=True,**k).stdout
def tap(pat,n=40):
    for _ in range(n):
        A('shell','uiautomator','dump','/sdcard/u.xml'); x=A('shell','cat','/sdcard/u.xml')
        for m in re.finditer(r'<node [^>]*>',x):
            t=m[0]
            if re.search(r'(text|content-desc)="(%s)"'%pat,t):
                b=list(map(int,re.findall(r'\d+',re.search(r'bounds="([^"]+)"',t)[1]))); A('shell','input','tap',str((b[0]+b[2])//2),str((b[1]+b[3])//2)); print('bấm',pat,flush=True); time.sleep(2); return True
        time.sleep(1)
    print('KHÔNG THẤY',pat,re.findall(r'(?:text|content-desc)="([^"]+)"',x)[:40],flush=True); return False
def shot(n): open('thu/%s.png'%n,'wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
srv=subprocess.Popen([sys.executable,'thu/srv.py'])
A('shell','mkdir','-p','/sdcard/Download/HaiDo'); A('push','thu/mau.zip','/sdcard/Download/mau.zip'); A('push','thu/mau.zip','/sdcard/Download/HaiDo/mau.zip'); A('shell','am','broadcast','-a','android.intent.action.MEDIA_SCANNER_SCAN_FILE','-d','file:///sdcard/Download/mau.zip')
print(A('install','-r','-g','app/build/outputs/apk/debug/app-debug.apk')); A('logcat','-c'); A('shell','am','start','-n','vn.haido.mo/.MainActivity')
seen=0; t0=time.time(); done=False; bad=0
while time.time()-t0<600 and not done:
    time.sleep(1); L=[l for l in A('logcat','-d').splitlines() if 'THU ' in l or 'FATAL EXCEPTION' in l or ('AndroidRuntime' in l and ' E ' in l)]
    for l in L[seen:]:
        m=l[l.find('THU '):] if 'THU ' in l else l; print(m[:400],flush=True); bad+='THU HONG' in l or 'FATAL' in l
        if 'CHUP' in l: shot(re.search(r'CHUP\d',l)[0])
        if 'THU CHONTM' in l:
            time.sleep(4); shot('tm0')
            if not tap('HaiDo',6): tap('Show roots',5); tap('Downloads|sdk_gphone.*|Android SDK.*',5); tap('Download',5); tap('HaiDo',8)
            tap('(?i)use this folder',8); tap('(?i)allow',8); shot('tm1')
        elif 'THU CHON ' in l+' ' and 'CHONTM' not in l:
            time.sleep(4); shot('c0')
            if not tap(r'mau\.zip',5): tap('Show roots',5); tap('Downloads',5); tap(r'mau\.zip',10)
            shot('c1')
        if 'THU XONG' in l: done=True
    seen=len(L)
srv.kill(); print('KẾT QUẢ', 'hỏng %d'%bad if bad or not done else 'đạt hết'); sys.exit(bool(bad) or not done)
