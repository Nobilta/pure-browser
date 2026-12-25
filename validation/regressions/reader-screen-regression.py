#!/usr/bin/env python3
"""Independent reader, translated-source preservation and large-text reachability.

Uses an installed APK on a dedicated rootable emulator; runs with Debug or signed Release.
The source fixture reports its own state. Its scripts never run inside the reader.
"""
import argparse
import importlib.util
import json
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
import shlex
import subprocess
import sys
import threading
import time
from urllib.parse import parse_qs, urlparse
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location('ux', ROOT / 'tools/emulator-ux.py')
ux = importlib.util.module_from_spec(spec); spec.loader.exec_module(ux)
PORT = 8882


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--serial', required=True)
    parser.add_argument('--package', default='com.purebrowser.debug')
    parser.add_argument('--output', type=Path, required=True)
    parser.add_argument('--section', choices=('all','layout','network'), default='all')
    args = parser.parse_args()
    assert args.serial.startswith('emulator-')
    ux.ADB = ['adb', '-s', args.serial]; ux.PACKAGE = args.package
    args.output.mkdir(parents=True, exist_ok=True)
    base = f'http://127.0.0.1:{PORT}'
    reports, image_requests = {}, []
    labels = ux.resource_strings('values')
    checks = []
    result = {'passed': False, 'checks': checks, 'images': image_requests}
    fixture = (ROOT / 'fixtures/reader-fixture.html').read_text(encoding='utf-8')
    script = '''<input id="draft" aria-label="Article draft"><iframe id="frame" srcdoc="<input id='draft'>"></iframe>
<script>
const caseId=new URLSearchParams(location.search).get('case');
const identity=Math.random().toString(36); document.querySelector('#draft').value='unsaved draft';
document.querySelector('#frame').onload=()=>document.querySelector('#frame').contentDocument.querySelector('#draft').value='iframe draft';
setInterval(()=>fetch('/report',{method:'POST',body:JSON.stringify({case:caseId,identity,scroll:scrollY,
first:document.querySelector('p').textContent,title:document.title,input:document.querySelector('#draft').value,
frame:document.querySelector('#frame').contentDocument.querySelector('#draft')?.value,
comparison:[...document.querySelectorAll('pure-translation-block')].map(n=>n.shadowRoot?.textContent),
reader:!!document.querySelector('#__pure_reader'), width:innerWidth,height:innerHeight})}).catch(()=>{}),200);
</script>'''

    class Handler(BaseHTTPRequestHandler):
        def log_message(self, *_): pass
        def reply(self, body, kind='text/html; charset=utf-8', cookie=None):
            self.send_response(200); self.send_header('Content-Type', kind)
            self.send_header('Cache-Control', 'no-store')
            if cookie: self.send_header('Set-Cookie', cookie)
            self.send_header('Content-Length', str(len(body))); self.end_headers()
            try: self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError): pass
        def do_GET(self):
            parsed = urlparse(self.path)
            if parsed.path == '/photo':
                case = parse_qs(parsed.query)['case'][0]
                allowed = 'reader=' + case in self.headers.get('Cookie', '')
                image_requests.append({'case':case,'allowed':allowed})
                if not allowed: self.send_error(403); return
                # Small valid PNG; dimensions in the article are retained separately.
                import base64
                self.reply(base64.b64decode('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+jRZkAAAAASUVORK5CYII='),'image/png'); return
            if parsed.path == '/short': self.reply(b'<title>Short source</title><p>Too short</p>'); return
            if parsed.path != '/article': self.send_error(404); return
            case = parse_qs(parsed.query).get('case',['plain'])[0]
            body = fixture.replace('/fixture-image.png', '/photo?case=' + case)
            body = body.replace('This page exists so',
                'This page exists <a href="#final-row">End</a> so') + script
            body = body.replace('<table>', '<table id="final-row">')
            self.reply(body.encode(), cookie='reader=' + case + '; Path=/')
        def do_POST(self):
            data = json.loads(self.rfile.read(int(self.headers['Content-Length'])))
            if self.path == '/translate':
                self.reply(json.dumps({'translatedText':'TRANSLATED ' + data['q']}).encode(),'application/json')
            else:
                reports[data['case']] = data
                self.send_response(204); self.end_headers()

    was_root = ux.adb('shell', 'id', '-u').strip() == '0'
    server = ThreadingHTTPServer(('127.0.0.1',PORT),Handler)
    threading.Thread(target=server.serve_forever,daemon=True).start()
    app_dir = f'/data/user/0/{args.package}'
    prefs = f'{app_dir}/shared_prefs/translation_settings.xml'
    browser_prefs = f'{app_dir}/shared_prefs/browser_preferences.xml'
    filter_prefs = f'{app_dir}/shared_prefs/filter_settings.xml'
    original = original_browser = original_filter = None
    original_locale = original_font = original_size = original_density = original_night = None
    root_requested = False
    reverse_created = False
    touched = False
    uid = ''
    def write_prefs(data, path=prefs):
        subprocess.run(ux.ADB+['shell','sh','-c',shlex.quote('cat > '+shlex.quote(path))],input=data,check=True)
        ux.adb('shell','chown',uid+':'+uid,path)
    def wait(condition,timeout=25):
        deadline=time.monotonic()+timeout
        while True:
            value=condition()
            if value:return value
            assert time.monotonic()<deadline, json.dumps(reports,ensure_ascii=False)
            time.sleep(.2)
    def wait_for_activity(component):
        wait(lambda: any('ResumedActivity' in line and component in line
                         for line in ux.adb('shell','dumpsys','activity','activities').splitlines()))
    def back(): ux.adb('shell','input','keyevent','4'); time.sleep(.6)
    def tap(key): ux.tap(labels[key],timeout=12)
    def shot(name):
        root,raw=ux.nodes();(args.output/(name+'.xml')).write_text(raw, encoding='utf-8')
        (args.output/(name+'.png')).write_bytes(subprocess.check_output(ux.ADB+['exec-out','screencap','-p']))
        return root
    def record(text): checks.append(text);print('PASS',text,flush=True)
    def restore_setting(name, value):
        if value == 'null': ux.adb('shell', 'settings', 'delete', 'system', name)
        else: ux.adb('shell', 'settings', 'put', 'system', name, value)
    def enter():
        ux.menu_item(labels['reader_mode']);ux.expect(labels['speech_title'],timeout=15)
        ux.expect('End',timeout=15)
    def absent(root,key): assert ux.match(root,labels[key]) is None, key+' leaked into reader'
    def records():
        path = f'/data/user/0/{args.package}/shared_prefs/downloads.xml'
        if subprocess.run(ux.ADB+['shell','test','-f',path]).returncode != 0: return []
        raw = ux.adb('shell','cat',path)
        return ux.download_records(raw)
    try:
        if not was_root:
            root_requested = True
            ux.adb('root'); ux.adb('wait-for-device')
        assert 'uid=0' in ux.adb('shell', 'id'), 'This stage requires adb root'
        original_locale = ux.adb('shell','cmd','locale','get-app-locales',args.package).split('[')[1].split(']')[0]
        original = ux.snapshot_device_file(prefs, accessible_root=app_dir)
        original_browser = ux.snapshot_device_file(browser_prefs, accessible_root=app_dir)
        original_filter = ux.snapshot_device_file(filter_prefs, accessible_root=app_dir)
        original_font = ux.adb('shell', 'settings', 'get', 'system', 'font_scale').strip()
        size = ux.adb('shell', 'wm', 'size')
        original_size = size.split('Override size: ')[1].strip() if 'Override size:' in size else 'reset'
        density = ux.adb('shell', 'wm', 'density')
        original_density = density.split('Override density: ')[1].strip() if 'Override density:' in density else 'reset'
        original_night = ux.adb('shell', 'cmd', 'uimode', 'night').split(':')[-1].strip() or 'auto'
        uid = ux.adb('shell','stat','-c','%u',app_dir)
        apk = ux.adb('shell','pm','path',args.package).partition(':')[2].strip()
        result['apkSha256'] = ux.adb('shell','sha256sum',apk).split()[0]
        touched = True
        ux.launch()
        reverse_created = ux.acquire_reverse(PORT)
        ux.adb('shell','wm','density','320');ux.adb('shell','wm','size','780x1680')
        ux.adb('shell','settings','put','system','font_scale','1')
        ux.adb('shell','cmd','locale','set-app-locales',args.package,'--locales','en')
        for mode in (('REPLACE','COMPARE') if args.section=='all' else ()):
            ux.adb('shell','am','force-stop',args.package)
            browser = ET.fromstring(original_browser.data or b'<map/>')
            for item in list(browser):
                if item.get('name')=='bottom_address_bar': browser.remove(item)
            ET.SubElement(browser,'boolean',name='bottom_address_bar',value=str(mode=='COMPARE').lower())
            write_prefs(ET.tostring(browser,encoding='utf-8'),browser_prefs)
            values=ET.Element('map')
            for key,value in {'provider':'LIBRETRANSLATE','libre_endpoint':base,'target':'zh-CN','source':'en','page_mode':mode}.items():
                ET.SubElement(values,'string',name=key).text=value
            write_prefs(ET.tostring(values,encoding='utf-8'))
            ux.launch(base+'/article?case='+mode)
            wait(lambda:reports.get(mode,{}).get('frame')=='iframe draft')
            ux.menu_item(labels['menu_translate']);tap('translate_page')
            wait(lambda:reports.get(mode,{}).get('first','').startswith('TRANSLATED') or reports.get(mode,{}).get('comparison'))
            # Real scrolling first: opening the reader must not resize or scroll the original viewport.
            root,_=ux.nodes();web=next(n for n in root.iter('node') if n.get('class')=='android.webkit.WebView')
            x1,y1,x2,y2=ux.bounds(web);ux.adb('shell','input','swipe',str((x1+x2)//2),str(y2-150),str(y1+200),'350');time.sleep(1)
            before=dict(reports[mode]);assert before['scroll']>0
            enter();root=shot(mode+'-reader')
            for key in ('cd_forward','cd_home','translate_restore','translate_stop'):absent(root,key)
            assert not any(n.get('text','').startswith('TRANSLATED') for n in root.iter('node'))
            during=dict(reports[mode]);assert not during['reader']
            for key in ('identity','input','frame','scroll','width','height'):assert during[key]==before[key],(key,before,during)
            if mode=='REPLACE':
                root,_=ux.nodes(await_labels=['End'],timeout_ms=10000)
                word=next(n for n in root.iter('node') if n.get('text','').startswith('This page exists'))
                left,top,right,bottom=ux.bounds(word)
                ux.adb('shell','input','swipe',str(left+12),str((top+bottom)//2),str(left+12),str((top+bottom)//2),'800')
                # The platform selection toolbar and its overflow appear in separate windows.
                deadline=time.monotonic()+10
                expanded=False
                while True:
                    root,_=ux.window_nodes()
                    selection=ux.match(root,labels['translate_selection'])
                    if selection is not None:break
                    assert time.monotonic()<deadline, 'Reader selection translation missing from the system toolbar'
                    if not expanded:
                        more=next((n for n in root.iter('node') if ux.visible(n) and n.get('content-desc') in ('More options','更多选项','更多選項')),None)
                        if more is not None:
                            ux.tap_node(more)
                            expanded=True
                    time.sleep(.2)
                ux.tap_node(selection);ux.expect(labels['translate_copy'],timeout=15)
                root=shot('selection-translation')
                assert any(n.get('text','').startswith('TRANSLATED ') for n in root.iter('node'))
                tap('translate_close');record('Reader selection translation opens above reading and returns to the same article')
            tap('speech_title');ux.expect(labels['speech_voice']);back();ux.expect_prefixed('A+','reader_font_larger')
            if mode=='REPLACE':
                tap('cd_menu');tap('context_share_link')
                wait_for_activity('ChooserActivity')
                shot('share');back();ux.expect_prefixed('A+','reader_font_larger')
                tap('cd_menu');tap('menu_print')
                wait_for_activity('com.android.printspooler')
                shot('print');back();ux.expect_prefixed('A+','reader_font_larger')
                prior_ids={r['id'] for r in records()}
                tap('cd_menu');tap('menu_save_page');ux.expect(labels['download_confirm_title']);tap('download_confirm_action')
                result['savedReader'] = wait(lambda:next((r for r in records() if r['id'] not in prior_ids and r['filename'].startswith('Reader fixture') and r['status']=='COMPLETED'),None))
                shot('saved');record('Reader menu opens sharing and print preview, and saves the original article')
            back();ux.expect_prefixed('A+','reader_font_larger',present=False)
            root=shot(mode+'-returned-with-speech')
            controls=ux.match(root,'reader_speech_open')
            stop=ux.match(root,labels['speech_stop'])
            assert controls is not None and stop is not None, 'Reader exit must retain speech controls'
            parents={child:parent for parent in root.iter() for child in parent}
            web=next(n for n in root.iter('node') if n.get('class')=='android.webkit.WebView')
            web_left,web_top,web_right,web_bottom=ux.bounds(web)
            bar=controls
            while stop not in bar.iter():bar=parents[bar]
            # The speech bar's own container also holds its 0.5dp divider, so the strict comparison
            # uses that container and not the row below the divider.
            container=bar
            while True:
                parent=parents.get(container)
                if parent is None or web in parent.iter() or ux.bounds(parent)[3]!=ux.bounds(container)[3]:break
                container=parent
            _,bar_top,_,_=ux.bounds(container)
            assert web_bottom==bar_top, 'Mini controls must occupy space below the source page'
            # Only this CSS conversion may round: compare the measured viewport with the height the
            # page reports, within half a pixel.
            expected_css=(web_bottom-web_top)*before['width']/(web_right-web_left)
            wait(lambda:abs(reports[mode]['height']-expected_css)<=0.5)
            after=dict(reports[mode])
            for key in ('identity','input','frame','scroll','width'):assert after[key]==before[key],(key,before,after)
            assert after['first'].startswith('TRANSLATED') if mode=='REPLACE' else bool(after['comparison'])
            tap('speech_stop');ux.expect('reader_speech_open',present=False)
            wait(lambda:reports[mode]['height']==before['height'])
            after=dict(reports[mode])
            for key in ('identity','input','frame','scroll','width','height'):assert after[key]==before[key],(key,before,after)
            assert after['first'].startswith('TRANSLATED') if mode=='REPLACE' else bool(after['comparison'])
            root=shot(mode+'-returned')
            assert (ux.match(root,labels['cd_home']) is not None)==(mode=='REPLACE')
            record(mode+': source, translation, drafts and scroll survive reader exit; mini controls account for the height change, Stop restores the exact viewport')
        for locale in (() if args.section=='network' else ('en','zh-CN','zh-Hant')):
            ux.adb('shell','settings','put','system','font_scale','2');ux.adb('shell','wm','size','640x1600')
            ux.adb('shell','cmd','locale','set-app-locales',args.package,'--locales',locale)
            # Each locale is a separate layout case. A fresh process also avoids stale
            # Chromium accessibility children after repeated external locale recreation.
            ux.adb('shell','am','force-stop',args.package)
            ux.launch(base+'/article?case=large-'+locale);wait(lambda:reports.get('large-'+locale));enter();shot('large-'+locale)
            # Exercise a real in-article link, then scroll the last section into view.
            ux.tap('End'); time.sleep(.4)
            for _ in range(6):
                root,_=ux.nodes(await_labels=['Reader final row stays visible'],timeout_ms=10000)
                web=next(n for n in root.iter('node') if n.get('class')=='android.webkit.WebView');box=ux.bounds(web)
                last=next((n for n in root.iter('node') if n.get('text')=='Reader final row stays visible'),None)
                if last is not None and box[1]<=ux.bounds(last)[1]<ux.bounds(last)[3]<=box[3]:break
                ux.adb('shell','input','swipe',str((box[0]+box[2])//2),str(box[1]+(box[3]-box[1])*3//4),str((box[0]+box[2])//2),str(box[1]+(box[3]-box[1])//4),'120')
                time.sleep(.3)
            else:raise AssertionError('Last article row inaccessible')
            shot('large-end-'+locale);back();record(locale+': 320dp / 200% reader controls and final row remain reachable')
        if args.section=='layout':
            result['passed']=True
            return
        if args.section!='network':
            ux.adb('shell','wm','size','1680x780')
            ux.launch(base+'/article?case=landscape');wait(lambda:reports.get('landscape'));enter()
            root=shot('landscape-large')
            assert ux.match(root,labels['speech_title']) is not None
            for prefix, key in (('A−','reader_font_smaller'),('A+','reader_font_larger')):
                assert any(ux.match(root,variant) is not None for variant in ux.prefixed_labels(prefix,key))
            back();record('Landscape at 200% keeps the reader and controls reachable')
        ux.adb('shell','settings','put','system','font_scale','1');ux.adb('shell','wm','size','780x1680')
        ux.adb('shell','cmd','uimode','night','yes');ux.adb('shell','am','force-stop',args.package)
        ux.launch(base+'/article?case=dark');wait(lambda:reports.get('dark'));enter();shot('dark');back()
        ux.launch(base+'/short');ux.expect('Short source');ux.menu_item(labels['reader_mode']);ux.expect(labels['reader_unavailable']);ux.expect('Short source');shot('unsupported')
        record('Dark theme works; extraction failure remains on the source page')
        ux.menu_item(labels['menu_incognito_short']);ux.launch(base+'/article?case=private');ux.expect('Reader fixture');enter();shot('private');back();ux.menu_item(labels['menu_incognito_exit_short'])
        for case in (('REPLACE','COMPARE','dark','private') if args.section=='all' else ('dark','private')):
            assert sum(x['case']==case and x['allowed'] for x in image_requests) >= 2, (case,image_requests)
        assert not any(not x['allowed'] for x in image_requests)
        record('Reader loads protected images with the current normal/private profile')
        ux.adb('shell','am','force-stop',args.package)
        filtering=ET.Element('map')
        ET.SubElement(filtering,'boolean',name='enabled',value='true')
        ET.SubElement(filtering,'boolean',name='auto_update',value='false')
        ET.SubElement(filtering,'string',name='subscriptions_manifest').text='[]'
        ET.SubElement(filtering,'string',name='user_rules').text='|'+base+'/photo?case=blocked|'
        write_prefs(ET.tostring(filtering,encoding='utf-8'),filter_prefs)
        ux.launch(base+'/article?case=blocked');wait(lambda:reports.get('blocked'));enter();shot('filtered');back()
        assert not any(x['case']=='blocked' for x in image_requests),image_requests
        record('Source and independent reader both apply the existing image filter rule')
        result['passed']=True
    except Exception as error:
        result['error'] = repr(error)
        raise
    finally:
        primary = sys.exc_info()[0] is not None
        steps = []
        if primary and touched:
            steps.append(('failure-screenshot', lambda: shot('failure')))
        if touched:
            steps.extend([
                ('stop', lambda: ux.adb('shell','am','force-stop',args.package)),
                ('translation-preferences', lambda: ux.restore_device_file(
                    original, write_prefs, lambda: ux.adb('shell','rm','-f',prefs))),
                ('browser-preferences', lambda: ux.restore_device_file(
                    original_browser, lambda data: write_prefs(data, browser_prefs),
                    lambda: ux.adb('shell','rm','-f',browser_prefs))),
                ('filter-preferences', lambda: ux.restore_device_file(
                    original_filter, lambda data: write_prefs(data, filter_prefs),
                    lambda: ux.adb('shell','rm','-f',filter_prefs))),
                ('font-scale', lambda: restore_setting('font_scale', original_font)),
                ('display-size', lambda: ux.adb('shell','wm','size',original_size)),
                ('display-density', lambda: ux.adb('shell','wm','density',original_density)),
                ('night-mode', lambda: ux.adb('shell','cmd','uimode','night',original_night)),
                ('locale', lambda: ux.adb('shell','cmd','locale','set-app-locales',args.package,
                                           *(['--locales',original_locale] if original_locale else []))),
            ])
        if reverse_created:
            steps.append(('reverse', lambda: ux.adb('reverse','--remove',f'tcp:{PORT}')))
        def stop_server():
            try:
                server.shutdown()
            finally:
                server.server_close()
        steps.append(('server', stop_server))
        if root_requested:
            def restore_root():
                subprocess.run(ux.ADB + ['unroot'], check=True, capture_output=True, timeout=30)
                subprocess.run(ux.ADB + ['wait-for-device'], check=True, capture_output=True, timeout=30)
            steps.append(('adbd', restore_root))
        cleanup_errors = ux.run_cleanup(steps)
        result['cleanupErrors'] = cleanup_errors
        if cleanup_errors:
            result['passed'] = False
            print('CLEANUP FAILED:', json.dumps(cleanup_errors, ensure_ascii=False), flush=True)
        (args.output/'report.json').write_text(json.dumps(result,ensure_ascii=False,indent=2), encoding='utf-8')
        if cleanup_errors and not primary:
            raise AssertionError('Resource cleanup failed: ' + json.dumps(cleanup_errors, ensure_ascii=False))


if __name__=='__main__':main()
