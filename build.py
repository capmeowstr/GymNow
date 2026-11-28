#!/usr/bin/env python3
"""Build the small native APK with JDK 17+ and Android SDK tools (no Gradle)."""
from argparse import ArgumentParser
from pathlib import Path
import os, subprocess, zipfile, secrets, shutil, hashlib, urllib.request
from xml.etree import ElementTree

parser = ArgumentParser(description=__doc__)
parser.add_argument('--unsigned', action='store_true', help='Build an aligned APK for release signing.')
args = parser.parse_args()

root = Path(__file__).resolve().parent
tools = Path(os.environ.get('GYM_NOW_TOOLCHAIN', root.parent / 'android-toolchain')).resolve()
build = root / 'build'
build.mkdir(exist_ok=True)
manifest = ElementTree.parse(root / 'AndroidManifest.xml').getroot()
version = manifest.attrib['{http://schemas.android.com/apk/res/android}versionName']
output = build / f"GymTime-v{version}{'-unsigned' if args.unsigned else '-local'}.apk"
windows = os.name == 'nt'
bt = tools / 'android-15'
android = tools / 'android-35' / 'android.jar'
extension = '.exe' if windows else ''

def run(*args):
    subprocess.run([str(a) for a in args], cwd=root, check=True)

def require_tools():
    windows_archive = ('build-tools_r35_windows.zip', 'af059bb67cf7786f45ee0db85e2d24985df1b4b6')
    linux_archive = ('build-tools_r35_linux.zip', '2cfaa0bbb2336e9ec18ed3ecea84fa2e2af607bc')
    packages = [
        (android, 'platform-35_r02.zip', '0bb560a90a7a2cbd0dd8348224d518b638fe7949'),
        (bt / ('aapt2' + extension), *(windows_archive if windows else linux_archive)),
    ]
    tools.mkdir(parents=True, exist_ok=True)
    for needed, name, checksum in packages:
        if needed.exists(): continue
        archive = tools / name
        if not archive.exists(): urllib.request.urlretrieve('https://dl.google.com/android/repository/'+name, archive)
        if hashlib.sha1(archive.read_bytes()).hexdigest() != checksum: raise RuntimeError('Android tool checksum mismatch')
        with zipfile.ZipFile(archive) as z:
            z.extractall(tools)
            for info in z.infolist():
                mode = info.external_attr >> 16
                if mode and not windows: os.chmod(tools / info.filename, mode)

run('node','--test',root/'tests/booking-engine.test.js')
run('node','--test',root/'tests/runner.test.js')
run('node','--test',root/'tests/login.test.js')
run('node','--check',root/'assets/runner.js')
run('node','--check',root/'assets/entry-selector.js')
run('node','--check',root/'assets/login.js')
require_tools()
for directory in ['gen','classes','dex','policy-test']:
    path = build / directory
    if path.resolve() != build / directory:
        raise RuntimeError(f'Build directory resolves outside the expected path: {path}')
    if path.exists(): shutil.rmtree(path)
    path.mkdir()
run('java','com.sun.tools.javac.Main','-encoding','UTF-8','--release','8','-d',build/'policy-test',root/'src/dev/gymnow/ark/AppPolicy.java',root/'tests/AppPolicyTest.java')
run('java','-cp',build/'policy-test','AppPolicyTest')
run('java','com.sun.tools.javac.Main','-encoding','UTF-8','--release','8','-d',build/'policy-test',root/'src/dev/gymnow/ark/CredentialCipher.java',root/'tests/CredentialCipherTest.java')
run('java','-cp',build/'policy-test','CredentialCipherTest')
run(bt/('aapt2' + extension),'compile','--dir',root/'res','-o',build/'resources.zip')
run(bt/('aapt2' + extension),'link','--manifest',root/'AndroidManifest.xml','-I',android,'-A',root/'assets','--java',build/'gen','-o',build/'resources.apk',build/'resources.zip')
sources = sorted((root/'src').rglob('*.java')) + sorted((build/'gen').rglob('*.java'))
run('java','com.sun.tools.javac.Main','-encoding','UTF-8','--release','8','-classpath',android,'-d',build/'classes',*sources)
classes = sorted((build/'classes').rglob('*.class'))
run('java','-cp',bt/'lib/d8.jar','com.android.tools.r8.D8','--release','--lib',android,'--min-api','26','--output',build/'dex',*classes)
shutil.copyfile(build/'resources.apk',build/'unsigned.apk')
with zipfile.ZipFile(build/'unsigned.apk','a',zipfile.ZIP_DEFLATED) as z:
    for dex in sorted((build/'dex').glob('*.dex')): z.write(dex,dex.name)
run(bt/('zipalign' + extension),'-p','-f','4',build/'unsigned.apk',build/'aligned.apk')
if args.unsigned:
    shutil.copyfile(build/'aligned.apk', output)
else:
    signing = root / '.signing'
    signing.mkdir(mode=0o700,exist_ok=True)
    password = signing / 'password.txt'
    key = signing / 'gym-now.p12'
    if not password.exists():
        password.write_text(secrets.token_urlsafe(36)+'\n')
        password.chmod(0o600)
    if not key.exists():
        run('keytool','-genkeypair','-alias','gym-now','-keystore',key,'-storetype','PKCS12','-keyalg','RSA','-keysize','3072','-validity','10000','-dname','CN=Gym Now personal build', '-storepass:file',password,'-keypass:file',password)
        key.chmod(0o600)
    run('java','-jar',bt/'lib/apksigner.jar','sign','--ks',key,'--ks-key-alias','gym-now','--ks-pass','file:'+str(password),'--v4-signing-enabled','false','--out',output,build/'aligned.apk')
    run('java','-jar',bt/'lib/apksigner.jar','verify','--verbose','--print-certs',output)
run(bt/('zipalign' + extension),'-c','-v','4',output)
print('APK:',output)
print('APK SHA-256:',hashlib.sha256(output.read_bytes()).hexdigest())
