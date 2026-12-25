#!/usr/bin/env python3
"""Process-cold display, page ready and PSS; restores this run's startup prefs and reverse.

Requires a rooted dedicated emulator. Launcher samples temporarily use navigation home without
session restore, then the original preferences are restored byte-for-byte.
"""
import argparse,importlib.util,json,re,statistics,subprocess,sys,tempfile,time,urllib.request
from pathlib import Path
import xml.etree.ElementTree as ET
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('ux',ROOT/'tools/emulator-ux.py')
ux=importlib.util.module_from_spec(spec);spec.loader.exec_module(ux)
ADB=[]
PACKAGE='com.purebrowser'


def require_dedicated_emulator(serial, adb):
    assert serial.startswith('emulator-'), 'Use a dedicated emulator'
    assert adb('shell','getprop','ro.kernel.qemu').strip() == '1', 'Use a dedicated emulator'


def benchmark_preferences(raw):
    root=ET.fromstring(b'<map/>' if raw is None else raw)
    assert root.tag == 'map', 'Invalid original browser preferences'
    for name in ('homepage_mode','restore_last_session'):
        for item in list(root):
            if item.get('name') == name:root.remove(item)
    ET.SubElement(root,'string',name='homepage_mode').text='NAVIGATION'
    ET.SubElement(root,'boolean',name='restore_last_session',value='false')
    return ET.tostring(root,encoding='utf-8',xml_declaration=True)


class StartupEnvironment:
    def __init__(self,helpers,package):
        self.ux=helpers;self.package=package
        self.data='/data/data/'+package
        self.preferences=self.data+'/shared_prefs/browser_settings.xml'
        self.original=None;self.owner=None;self.updated=None
        self.reverse_created=False;self.touched=False

    def write(self,raw):
        self.ux.adb('shell','mkdir','-p',self.data+'/shared_prefs')
        self.ux.adb('shell','chown',self.owner,self.data+'/shared_prefs')
        with tempfile.TemporaryDirectory() as directory:
            local=Path(directory)/'browser_settings.xml';local.write_bytes(raw)
            self.ux.adb('push',str(local),self.preferences)
        self.ux.adb('shell','chown',self.owner,self.preferences)
        self.ux.adb('shell','chmod','600',self.preferences)
        self.ux.adb('shell','restorecon',self.preferences)

    def start(self):
        assert self.ux.adb('shell','id','-u') == '0', 'This benchmark requires a rooted dedicated emulator (adb root)'
        self.original=self.ux.snapshot_device_file(self.preferences,accessible_root=self.data)
        self.owner=self.ux.adb('shell','stat','-c','%u:%g',self.data)
        self.updated=benchmark_preferences(self.original.data)
        self.reverse_created=self.ux.acquire_reverse(8875)
        self.ux.adb('shell','am','force-stop',self.package)
        self.touched=True
        self.write(self.updated)

    def restore(self):
        steps=[]
        if self.touched:
            steps.extend([('stop',lambda:self.ux.adb('shell','am','force-stop',self.package)),
                ('preferences',lambda:self.ux.restore_device_file(self.original,self.write,
                    lambda:self.ux.adb('shell','rm','-f',self.preferences)))])
        if self.reverse_created:
            steps.append(('reverse',lambda:self.ux.adb('reverse','--remove','tcp:8875')))
        return self.ux.run_cleanup(steps)


def run(*cmd):return subprocess.check_output(ADB+list(cmd),text=True, encoding="utf-8",timeout=40).strip()
def pss(pid):
    raw=run('shell','dumpsys','meminfo',str(pid));match=re.search(r'TOTAL PSS:\s*(\d+)',raw) or re.search(r'^\s*TOTAL\s+(\d+)',raw,re.M)
    return int(match[1]) if match else None
def parse_displayed_duration(text):
    match=re.fullmatch(r'(?:(\d+)m)?(?:(\d+)s)?(?:(\d+)ms)?', text)
    if not match or not any(match.groups()):return None
    minutes,seconds,millis=(int(value or 0) for value in match.groups())
    return (minutes*60+seconds)*1000+millis
def displayed_from_log(raw=None, package=None):
    # am start -W gives up with Status: timeout on a slow emulator even though the window is
    # displayed a moment later. That same first-display fact is in the system log; use it only
    # when am produced no TotalTime so the sample still states what happened.
    # Android logs either the short component (pkg/.MainActivity) or the full class name
    # (pkg/com.purebrowser.MainActivity), and the duration omits seconds when below one.
    package=package or PACKAGE
    if raw is None:
        raw=subprocess.check_output(ADB+['logcat','-d','-t','400','-s','ActivityTaskManager:I'],text=True,encoding='utf-8',timeout=20)
    component=re.escape(package)+r'/(?:\.MainActivity|com\.purebrowser\.MainActivity)'
    found=list(re.finditer(r'(?:^|\s)Displayed\s+'+component+r'\s+for user \d+:\s+\+((?:\d+m)?(?:\d+s)?(?:\d+ms)?)(?=\s|$)',raw))
    if not found:return None
    return parse_displayed_duration(found[-1][1])
def main():
    global ADB,PACKAGE
    p=argparse.ArgumentParser(description=__doc__);p.add_argument('--serial',required=True);p.add_argument('--output',type=Path,required=True)
    p.add_argument('--package',default='com.purebrowser');p.add_argument('--rounds',type=int,default=7);p.add_argument('--warmups',type=int,default=2)
    p.add_argument('--modes',nargs='+',choices=['launcher','page'],default=['launcher','page']);a=p.parse_args()
    assert a.rounds>0 and a.warmups>=0
    ADB=['adb','-s',a.serial];PACKAGE=a.package;ux.ADB=ADB
    require_dedicated_emulator(a.serial,run)
    uid=re.search(r'package:'+re.escape(a.package)+r' uid:(\d+)',run('shell','pm','list','packages','-U',a.package))[1]
    environment=StartupEnvironment(ux,a.package)
    try:
        environment.start()
        values={}
        amTimeouts=0;missingDisplaySamples=0
        for mode in a.modes:
            rows=[]
            for i in range(a.rounds+a.warmups):
                run('shell','am','force-stop',a.package);run('logcat','-c');key='startup-'+str(time.time_ns())
                command=['shell','am','start','-W','-n',a.package+'/com.purebrowser.MainActivity']
                command+=['-a','android.intent.action.MAIN','-c','android.intent.category.LAUNCHER'] if mode=='launcher' else ['-a','android.intent.action.VIEW','-d','http://127.0.0.1:8875/startup-fixture.html?case='+key]
                started=time.time()
                try: raw=run(*command)
                except subprocess.TimeoutExpired: raw=''
                match=re.search(r'TotalTime:\s*(\d+)',raw)
                if match: row={'displayMs':int(match[1])}
                else:
                    display=None;deadline=time.monotonic()+15
                    while time.monotonic()<deadline:
                        display=displayed_from_log()
                        if display is not None:break
                        time.sleep(.3)
                    amTimeouts+=1
                    if display is None:
                        # No matching line is a missing sample, not a zero-millisecond launch.
                        missingDisplaySamples+=1
                        row={'displayMs':None,'displaySource':'missing'}
                    else:
                        row={'displayMs':display,'displaySource':'ActivityTaskManager Displayed'}
                if mode=='page':
                    deadline=time.monotonic()+20
                    while time.monotonic()<deadline:
                        events=json.load(urllib.request.urlopen('http://127.0.0.1:8875/__state?case='+key,timeout=4))
                        if events and events[-1].get('painted'):
                            row['observedPageReadyMs']=round((events[-1]['receivedAt']-started)*1000,2);break
                        time.sleep(.05)
                    assert 'observedPageReadyMs' in row
                time.sleep(1)
                row['appPssKb']=pss(a.package)
                try:
                    isolated=json.loads(run('shell','am','get-isolated-pids',uid))
                    row['isolatedProcessPssKb']={str(pid):pss(pid) for pid in isolated}
                except (ValueError,subprocess.CalledProcessError):row['isolatedProcessPssKb']=None
                if i>=a.warmups:rows.append(row);print(mode,len(rows),row,flush=True)
            measured=[row['displayMs'] for row in rows if row.get('displayMs') is not None]
            values[mode]={'samples':rows,'measuredDisplaySamples':len(measured),'missingDisplaySamples':len(rows)-len(measured),
                          'medianDisplayMs':statistics.median(measured) if measured else None,'medianAppPssKb':statistics.median(r['appPssKb'] for r in rows)}
            if mode=='page':values[mode]['medianObservedPageReadyMs']=statistics.median(r['observedPageReadyMs'] for r in rows)
        apk=run('shell','pm','path',a.package).partition(':')[2].strip()
        result={'serial':a.serial,'sdk':run('shell','getprop','ro.build.version.sdk'),'apkSha256':run('shell','sha256sum',apk).split()[0],
         'warmups':a.warmups,'amStartTimeouts':amTimeouts,'missingDisplaySamples':missingDisplaySamples,'modes':values,
         'scope':'Process cold, OS caches warm. Framework TotalTime is initial display; if am start -W reports Status: timeout, the ActivityTaskManager Displayed line for the same launch is used and flagged displaySource; unmatched launches are recorded as displayMs=null with displaySource=missing and excluded from the median instead of counting as zero. Page ready includes adb launch and loopback telemetry after two animation frames. Launcher temporarily uses navigation home without session restore; original startup preferences are restored. PSS is a snapshot, not peak memory. Isolated PIDs are scoped to the app UID, normally WebView renderer(s).'}
        a.output.parent.mkdir(parents=True,exist_ok=True);a.output.write_text(json.dumps(result,indent=2), encoding="utf-8");print(json.dumps(result,indent=2))
    finally:
        primary=sys.exc_info()[0] is not None
        errors=environment.restore()
        if errors:
            print('CLEANUP FAILED: '+json.dumps(errors,ensure_ascii=False),file=sys.stderr,flush=True)
            if not primary:raise AssertionError('Resource cleanup failed: '+json.dumps(errors,ensure_ascii=False))
if __name__=='__main__':main()
