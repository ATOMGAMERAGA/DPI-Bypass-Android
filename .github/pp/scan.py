import re, subprocess, sys, time
import xml.etree.ElementTree as ET
PKG='net.atom.dpibypass'
def sh(*a, t=60):
    try: return subprocess.run(['adb',*a],capture_output=True,timeout=t).stdout.decode(errors='replace')
    except subprocess.TimeoutExpired: return ''
def ui():
    sh('shell','uiautomator','dump','/sdcard/u.xml'); x=sh('shell','cat','/sdcard/u.xml')
    r=[]
    try:
        for n in ET.fromstring(x).iter('node'):
            t=n.get('text') or n.get('content-desc')
            if t: r.append((t,n.get('bounds')))
    except ET.ParseError: pass
    return r
def tap(b):
    x1,y1,x2,y2=map(int,re.findall(r'\d+',b)); sh('shell','input','tap',str((x1+x2)//2),str((y1+y2)//2))
def shot(n): open(f'out/{n}.png','wb').write(subprocess.run(['adb','exec-out','screencap','-p'],capture_output=True).stdout)
sh('shell','settings','put','global','package_verifier_user_consent','1')
name=sys.argv[1]
# Temiz görüntüdeki Play Store eskidir ve ilk dakikada kendini günceller; önce o bitsin.
def play(): return re.findall(r'versionCode=(\d+)',sh('shell','dumpsys','package','com.android.vending'))[:1]
v0=play(); end=time.time()+150
while time.time()<end and play()==v0: time.sleep(5)
print('play:',v0,'->',play()); time.sleep(25)
FILES='com.google.android.documentsui'
for a in (FILES,'com.android.providers.downloads','com.android.providers.downloads.ui'): print(a,sh('shell',f'appops set {a} REQUEST_INSTALL_PACKAGES allow 2>&1; appops set --uid {a} REQUEST_INSTALL_PACKAGES allow 2>&1').strip()[:80])
sh('push',f'apks/{name}.apk','/sdcard/Download/deneme.apk',t=120)
# Google Play ve Play Hizmetleri güncellenirken süreç yeniden başlar ve tarama yarım kalır:
# ikisi de 40 sn değişmeden durana dek beklenir, sonra tarama üç kez yapılır.
def state(): return sh('shell','pidof com.android.vending; dumpsys package com.google.android.gms | grep -m1 versionCode')
last=state(); since=time.time(); end=time.time()+180
while time.time()<end and time.time()-since<40:
    time.sleep(5); now=state()
    if now!=last: last=now; since=time.time()
print('kararlı:',round(time.time()-since),'sn')
def round_(n):
    sh('uninstall',PKG); sh('shell','input','keyevent','HOME')
    sh('logcat','-c'); print(sh('shell','am','start','-a','android.intent.action.VIEW_DOWNLOADS'))
    seen=None; end=time.time()+100; i=0; done=0
    while time.time()<end:
        time.sleep(2); u=ui(); txt=[t for t,_ in u]
        if txt!=seen:
            seen=txt; i+=1; shot(f'{name}-{n}-{i}'); print('  ekran:',' | '.join(txt)[:500],flush=True)
        low={t.lower():b for t,b in u}; al=' '.join(low)
        if done or 'app installed' in al or 'app not installed' in al: done+=1
        if done>4: break
        if 'harmful' in al or 'blocked to protect' in al: done=1; continue
        if 'allow from this source' in low:
            tap(low['allow from this source']); time.sleep(1); sh('shell','input','keyevent','BACK'); continue
        for k in ('settings','send this time','scan app','install','update','continue','deneme.apk'):
            if k in low: tap(low[k]); break
    log=sh('logcat','-d'); open(f'out/{name}-{n}.log','w').write(log)
    for l in log.splitlines():
        if re.search(r'VerifyApps|JIT|PlayProtect',l) and re.search(r'response|threat|overall|Dialogs',l,re.I): print('  log:',l[:500])
    print('kurulu:',sh('shell','pm','path',PKG)[:80])
for n in (1,2,3):
    print('  --- tur',n,flush=True); round_(n)
