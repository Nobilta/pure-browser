#!/usr/bin/env python3
"""Password UI, form filling and optional master protection on a disposable emulator.
Requires QA server and UI probe; clears the test package. Backup fixture helper uses cryptography.
"""
import argparse, base64, importlib.util, json, subprocess, time
from pathlib import Path
ROOT=Path(__file__).resolve().parents[1]
spec=importlib.util.spec_from_file_location('ux',ROOT/'tools/emulator-ux.py');ux=importlib.util.module_from_spec(spec);spec.loader.exec_module(ux)
p=argparse.ArgumentParser(description=__doc__);p.add_argument('--serial',required=True);p.add_argument('--package',default='com.purebrowser.debug');p.add_argument('--output',type=Path,required=True);a=p.parse_args()
assert a.serial.startswith('emulator-')
ux.ADB=['adb','-s',a.serial];ux.PACKAGE=a.package;ux._onboarding_checked=True
a.output.mkdir(parents=True,exist_ok=True);checks=[]
def label(key):return ux._translations[0][key]
def tap(key):ux.tap(label(key),timeout=10)
def expect(key,present=True):ux.expect(label(key),present=present,timeout=15)
def back():ux.adb('shell','input','keyevent','4');time.sleep(.8)
def record(name):
 checks.append(name);(a.output/'result.json').write_text(json.dumps(checks,indent=2), encoding='utf-8');print('PASS',name,flush=True)
def screenshot(name):
    ux.snapshot(a.output / name)
def field(value=None,index=0,desc=None,resource=None):
 deadline=time.monotonic()+12
 while True:
  root,_=ux.nodes();fields=[n for n in root.iter('node') if n.get('class')=='android.widget.EditText' and ux.visible(n)]
  if resource:
   fields=[n for n in fields if n.get("resource-id")==resource]
  if len(fields)>index:break
  assert time.monotonic()<deadline,'Editable field did not load'
  if resource:ux.swipe(root,downward=False)
  time.sleep(.2)
 node=next((n for n in fields if any(c.get('content-desc')==desc for c in n.iter('node'))),None) if desc else fields[index]
 assert node is not None,[(n.get('text'),n.get('content-desc')) for n in fields]
 ux.tap_node(node)
 if value is None: return
 # A matching HTTP account opens a chooser on the real tap. Dismiss it to type manually.
 if resource and ux.match(ux.nodes()[0],label('password_fill')) is not None:
  tap('action_cancel')
 ux.set_text(value)
def hide_keyboard():
 if 'mInputShown=true' in ux.adb('shell','dumpsys','input_method'): back()
def choose_generate():
 root,_=ux.nodes()
 buttons=[n for n in root.iter('node') if n.get('clickable')=='true' and ux.match(n,label('password_generate')) is not None]
 assert buttons,'Generate action missing'
 ux.tap_node(min(buttons,key=lambda n:len(list(n.iter('node')))))
 time.sleep(.4)
def secret(value,confirm=False):
 field(value,desc=label('password_label'))
 if confirm:field(value,desc=label('password_repeat'))
 back();tap('ui_ok')
def manager():
 ux.open_settings(label('password_manager'))
url='http://127.0.0.1:8875/password-fixture.html'
try:
 ux.adb('reverse','tcp:8875','tcp:8875');ux.adb('shell','pm','clear',a.package);ux.launch()
 expect('welcome_title');expect('password_create_master',False);expect('welcome_import_settings')
 tap('welcome_next');expect('password_create_master');screenshot('welcome-password')
 field('onboarding-master',desc=label('password_label'));field('onboarding-master',desc=label('password_repeat'));back();tap('welcome_create_and_start')
 expect('cd_menu');expect('welcome_title',False)
 ux.adb('shell','am','force-stop',a.package);ux.launch();expect('welcome_title',False)
 manager();expect('password_unlock');expect('password_master_intro',False)
 record('Next opens optional protection, creating it finishes setup and persists the locked vault')
 ux.adb('shell','pm','clear',a.package);ux.launch();expect('welcome_title')
 tap('onboarding_skip_all');expect('welcome_title',False)
 ux.adb('shell','am','force-stop',a.package);ux.launch();expect('welcome_title',False)
 ux.open_settings();field(label('password_manager'));back();tap('password_manager')
 expect('password_master_intro');tap('onboarding_skip');back();tap('password_manager');expect('password_master_intro',False)
 record('Settings search finds Password manager and opens its manager directly')
 record('Whole onboarding and first password-manager prompt can be skipped and stay dismissed')
 expect('password_empty')
 # A distinct origin keeps the accountless credential independent of the named HTTP accounts below.
 password_only=url.replace('127.0.0.1','localhost')+'?mode=password'
 ux.launch(password_only);field('qa-password-1',resource='pass');hide_keyboard();ux.tap('Sign in')
 expect('password_save_question');tap('bookmark_save')
 ux.launch(password_only);field(resource='pass');expect('password_confirm_fill')
 expect('password_no_username',False);ux.expect('http://localhost:8875');tap('action_cancel')
 ux.tap('Inspect form');ux.expect('Password only / password differs / input events 0')
 field(resource='pass');expect('password_confirm_fill');tap('password_fill');hide_keyboard()
 ux.tap('Inspect form');ux.expect('Password only / password matches / input events 1')
 manager()
 record('A password-only HTTP login saves with no username and requires one origin confirmation on revisit')
 tap('password_add');expect('password_copy_username',False);expect('password_copy_password',False);field('http://127.0.0.1:8875',desc=label('password_website'));field('alice',desc=label('password_username'));field('qa-password-1',desc=label('password_label'));back();tap('bookmark_save')
 ux.expect('alice');screenshot('manager-default');record('No master password is required to create and manage an entry')
 field('no-matching-account');hide_keyboard();expect('library_no_results');expect('password_empty',False);screenshot('search-no-matches')
 field('');hide_keyboard();ux.expect('alice');expect('library_no_results',False)
 record('Password search distinguishes no matches from an empty vault and clearing it restores the entry')
 ux.tap('alice')
 copy=ux.match(ux.nodes()[0],label('password_copy_username'))
 left,top,right,bottom=ux.bounds(copy)
 feedback=base64.b64encode(json.dumps(sorted(ux.resource_labels('plain_text_copied'))).encode()).decode()
 # Android's clipboard preview can take the active accessibility window immediately after copying.
 ux.adb('shell','env','CLASSPATH='+ux.UI_PROBE,'app_process','-Xusejit:false','/system/bin',
        'com.purebrowser.validation.FastUiDump','tapAndAwaitLabel',feedback,str((left+right)//2),str((top+bottom)//2))
 screenshot('copy-feedback')
 # The feedback is in the editor's window; dismissing it leaves the manager intact.
 expect('password_copy_password');back();ux.expect('alice')
 record('Copy feedback is visible inside the password editor and preserves the manager')
 ux.launch(url);ux.expect('Username',timeout=15);ux.tap('Username');expect('password_fill');ux.tap('alice');hide_keyboard()
 ux.tap('Inspect form');ux.expect('alice / password matches / input events 2',timeout=12)
 record('Tapping a label opens account choice directly on HTTP; both fields fill without submitting')
 ux.tap('Sign in');expect('password_save_question',False)
 ux.launch(url+'?mode=focus-change');field(resource='pass');ux.tap('alice');hide_keyboard()
 ux.tap('Inspect form');ux.expect('alice / password matches / input events 2 / other empty true')
 record('A synchronous focus change keeps the fill in the original form')
 ux.launch(url);ux.expect('Username');ux.menu_item(label('browser_fullscreen'))
 field(resource='user');expect('password_fill');screenshot('fullscreen-fill-choice')
 ux.tap('alice');hide_keyboard();ux.tap('Inspect form');ux.expect('alice / password matches / input events 2')
 expect('browser_fullscreen_exit');screenshot('fullscreen-fill');tap('browser_fullscreen_exit')
 record('Browser fullscreen supports account choice without an extra action bar')
 ux.launch(url+'?mode=dynamic');ux.tap('Show login');field(resource='pass');ux.tap('alice');hide_keyboard()
 ux.tap('Inspect form');ux.expect('alice / password matches / input events 2')
 record('Dynamic login fields fill without a reload')
 ux.launch(url+'?mode=otp');field('123456',resource='otp');expect('password_fill',False)
 field('otp-user',resource='user');field('qa-password-1',resource='pass');back();ux.tap('Sign in');expect('password_save_question');ux.expect('otp-user');tap('action_cancel')
 record('OTP does not trigger filling or interfere with saving the login')
 ux.launch(url);field('bob',resource='user');field('qa-password-1',resource='pass');back();ux.tap('Sign in');expect('password_save_question');tap('bookmark_save')
 manager();ux.expect('alice');ux.expect('bob');record('Submitted credentials save a second account without overwriting the first')
 for mode,username in [('step-inline','step-inline-user'),('step-navigation','step-navigation-user'),('step-formless','step-formless-user')]:
  ux.launch(url+'?mode='+mode);field(username,resource='user');back();ux.tap('下一步')
  ux.expect('Sign in');field('qa-password-1',resource='pass');back();ux.tap('Sign in')
  expect('password_save_question');ux.expect(username);tap('bookmark_save');manager();ux.expect(username)
 ux.expect('step-inline-user');ux.expect('alice');ux.expect('bob')
 record('Typed usernames survive Next, including formless login with an earlier search field and same-origin navigation')
 ux.launch(url+'?mode=change');ux.expect('New password');field('charlie',resource='user');field(resource='new')
 choose_generate();hide_keyboard();ux.tap('Inspect form');ux.expect('New password length 20 / confirmed true / old empty true')
 ux.tap('Sign in');expect('password_save_question');tap('bookmark_save');manager();ux.expect('charlie')
 record('Generate fills new and confirmation fields, preserves the old-password field and saves the new account')
 ux.launch(url);field('alice',resource='user');field('qa-password-2',resource='pass');back();ux.tap('Sign in');expect('password_update_question')
 field('renamed-account',desc=label('password_username'));back();tap('bookmark_save');manager();ux.expect('alice');ux.expect('renamed-account')
 record('Changing the username in a page save creates that account without deleting the original')
 ux.launch(url);field('alice',resource='user');field('qa-password-2',resource='pass');back();ux.tap('Sign in');expect('password_update_question');tap('bookmark_save')
 ux.launch(url+'?expected=qa-password-2');field('alice',resource='user');field(resource='pass');ux.tap('alice');hide_keyboard();ux.tap('Inspect form');ux.expect('alice / password matches / input events 3')
 record('Confirmed password update replaces the matching account')
 manager()
 tap('password_protection')
 field('qa-master',desc=label('password_label'));field('qa-typo',desc=label('password_repeat'))
 hide_keyboard();tap('ui_ok');expect('password_mismatch')
 root,_=ux.nodes()
 assert any(n.get('class') == 'android.widget.EditText' and n.get('error') in ux.resource_labels('password_mismatch')
            and any(c.get('content-desc') in ux.resource_labels('password_repeat') for c in n.iter('node'))
            for n in root.iter('node'))
 field('qa-master',desc=label('password_repeat'));expect('password_mismatch',False)
 hide_keyboard();tap('ui_ok');expect('password_protected');screenshot('manager-protected')
 record('Mismatched confirmation stays in the dialog with a field error; correcting it permits protection')
 ux.adb('shell','input','keyevent','3');time.sleep(2);ux.launch();expect('password_unlock');tap('password_unlock');secret('wrong');expect('password_secret_failed');secret('qa-master');expect('password_add')
 record('Enabling a master password preserves entries; background locks and a wrong password cannot unlock')
 tap('password_protection');secret('qa-master');tap('password_remove_master');expect('password_protected',False);expect('password_protection')
 ux.adb('shell','am','force-stop',a.package);ux.launch();manager();ux.expect('alice');ux.expect('bob');expect('password_master_intro',False)
 record('Removing protection retains entries across restart without repeating the optional prompt')
 tap('password_autofill');ux.launch(url);field(resource='user');expect('password_fill',False);back()
 manager();tap('password_autofill');ux.launch(url);field(resource='user');expect('password_fill');tap('action_cancel');hide_keyboard()
 record('Disabling and enabling built-in autofill updates the live page')
 screenshot('fill-keyboard')
 ux.menu_item(label('menu_incognito_short'));expect('incognito_badge')
 ux.adb('shell','wm','size','640x1120');ux.adb('shell','wm','density','320');ux.adb('shell','settings','put','system','font_scale','2.0')
 # Apply the emulator configuration before sending the separate navigation request.
 time.sleep(1)
 ux.launch(url+'?mode=change');ux.expect('New password',timeout=15);ux.menu_item(label('browser_fullscreen'))
 field('private-saved',resource='user');back();field(resource='new')
 expect('password_generate');screenshot('fullscreen-generate-keyboard-compact')
 choose_generate();hide_keyboard();tap('browser_fullscreen_exit');manager();tap('password_save_form');expect('password_private_save');ux.expect('private-saved');tap('bookmark_save');back();back()
 ux.adb('shell','wm','size','reset');ux.adb('shell','wm','density','reset');ux.adb('shell','settings','put','system','font_scale','1.0')
 # Window/font resets move the floating control; wait for the new layout before reading its bounds.
 time.sleep(.8);expect('browser_fullscreen_exit',False)
 ux.menu_item(label('menu_incognito_exit_short'))
 manager();ux.expect('private-saved');record('Explicit incognito save is shared and survives private session exit')
 record('Fullscreen at 320dp and 200 percent text supports generated passwords and explicit private saves')
 ux.adb('shell','wm','size','640x1120');ux.adb('shell','wm','density','320');ux.adb('shell','settings','put','system','font_scale','2.0')
 expect('password_add');screenshot('manager-compact-large')
 tap('password_add');screenshot('editor-compact-large');back()
 ux.adb('shell','wm','size','reset');ux.adb('shell','wm','density','reset');ux.adb('shell','settings','put','system','font_scale','1.0')
 record('Manager and editor remain reachable at 320dp and 200 percent text')
except Exception:
 screenshot('failure');raise

finally:
 ux.adb('shell','wm','size','reset');ux.adb('shell','wm','density','reset');ux.adb('shell','settings','put','system','font_scale','1.0')
