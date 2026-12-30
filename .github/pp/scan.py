import glob, os, re, subprocess, time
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
for k,v in (('package_verifier_enable','1'),('verifier_verify_adb_installs','1'),('package_verifier_user_consent','1')): sh('shell','settings','put','global',k,v)
print(sh('shell','dumpsys','package','com.android.vending').split('versionName')[1][:40])
time.sleep(60)
for apk in sorted(glob.glob('apks/*.apk')):
    name=os.path.basename(apk)[:-4]; print('=====',name,flush=True)
    sh('uninstall',PKG); sh('shell','input','keyevent','HOME'); sh('logcat','-c')
    p=subprocess.Popen(['adb','install','-r',apk],stdout=subprocess.PIPE,stderr=subprocess.STDOUT)
    seen=None; end=time.time()+240; i=0; idle=0
    while time.time()<end:
        time.sleep(3); u=ui(); txt=[t for t,_ in u]
        if txt!=seen:
            seen=txt; i+=1; shot(f'{name}-{i}'); print('  ekran:',' | '.join(txt)[:600],flush=True)
        scan=[b for t,b in u if t.lower() in('scan app','scan','send for a security check')]
        if scan: tap(scan[0]); continue
        if any('harmful' in t.lower() or 'blocked' in t.lower() for t in txt):
            ok=[b for t,b in u if t.lower() in('ok','got it',"don't install")]
            if ok: tap(ok[0])
        inst=[b for t,b in u if t.lower()=='install' and any('safe' in x.lower() for x in txt)]
        if inst: tap(inst[0])
        if p.poll() is not None:
            idle+=1
            if idle>3: break
    if p.poll() is None: p.kill()
    print('  adb:',p.stdout.read().decode(errors='replace')[-300:])
    log=sh('logcat','-d'); open(f'out/{name}.log','w').write(log)
    for l in log.splitlines():
        if re.search(r'Finsky|Verif|PlayProtect',l) and re.search(r'verdict|scan resp|Verification (package|id|req)|JIT|threat|Verdict|overallScan|response=',l,re.I): print('  log:',l[:420])
