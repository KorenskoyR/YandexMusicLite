#!/usr/bin/env python3
"""Read only. Verify a personal 1.9.5 baseline APK, using an independently supplied public certificate fingerprint."""
import argparse
import xml.etree.ElementTree as ET
import re
import subprocess
import sys
import zipfile
from pathlib import Path

p = argparse.ArgumentParser(description=__doc__)
p.add_argument('apk', type=Path)
p.add_argument('--build-tools', type=Path, required=True)
p.add_argument('--signer', required=True, help='expected SHA-256 of DER signing certificate, not a private key')
p.add_argument('--package', default='dev.local.yandexmusiclite.amoled')
p.add_argument('--name', default='1.9.5')
p.add_argument('--code', default='95')
p.add_argument('--label', default='Music Lite AMOLED')
a = p.parse_args()
def require(value, message):
    if not value:
        sys.exit('FAIL: ' + message)
require(a.apk.is_file(), 'APK missing')
digest = a.signer.replace(':', '').lower()
require(re.fullmatch(r'[0-9a-f]{64}', digest), 'invalid expected fingerprint')
with zipfile.ZipFile(a.apk) as z:
    require(z.testzip() is None, 'bad ZIP CRC')
    forbidden = re.compile(r'(?:^|/)(?:\.env(?:$|\.)|(?:local|keystore|signing)\.properties$|[^/]*\.(?:jks|keystore|p12|pfx|pem|key)$)', re.I)
    require(not any(forbidden.search(n) for n in z.namelist()), 'unexpected signing/configuration file packaged')
badging = subprocess.check_output([a.build_tools / 'aapt', 'dump', 'badging', a.apk], text=True)
line = next((x for x in badging.splitlines() if x.startswith('package: ')), '')
fields = dict(re.findall(r"(\w+)='([^']*)'", line))
require((fields.get('name'), fields.get('versionName'), fields.get('versionCode')) == (a.package, a.name, a.code), 'package name or versions differ from expected baseline')
require(("application-label:'" + a.label + "'") in badging.splitlines(), 'default application label changed')
sdk = a.build_tools.resolve().parents[1]
analyzer = sdk / 'cmdline-tools/latest/bin/apkanalyzer'
manifest = ET.fromstring(subprocess.check_output([analyzer, 'manifest', 'print', a.apk]))
android = '{http://schemas.android.com/apk/res/android}'
app = manifest.find('application')
require(app is not None, 'no compiled application declaration')
resources = subprocess.check_output([a.build_tools / 'aapt', 'dump', 'resources', a.apk], text=True)
def resource_name(ref):
    if not ref.startswith('@ref/'):
        return ref.lstrip('@')
    match = re.search(r'^\s*spec resource ' + re.escape(ref[5:]) + r'\s+[^\s:]+:([^\s:]+):', resources, re.M | re.I)
    return match.group(1) if match else None
require(resource_name(app.get(android + 'icon', '')) == 'mipmap/ic_launcher', 'unexpected compiled launcher icon')
require(resource_name(app.get(android + 'roundIcon', '')) == 'mipmap/ic_launcher_round', 'unexpected compiled round icon')
require(any(n.get(android + 'name') == 'com.google.android.gms.car.application' and n.get(android + 'resource') for n in app.findall('meta-data')), 'no Android Auto media descriptor')
require(any(s.get(android + 'exported') == 'true' and any(x.get(android + 'name') == 'android.media.browse.MediaBrowserService' for x in s.findall('intent-filter/action')) for s in app.findall('service')), 'no exported Android Auto media browser')
verified = subprocess.check_output([a.build_tools / 'apksigner', 'verify', '--print-certs', a.apk], text=True)
signers = re.findall(r'^(?:Signer #\d+:?|V[1-4](?:\.\d+)? Signer(?: #\d+)?:) certificate SHA-256 digest: ([a-fA-F0-9]+)$', verified, re.M)
require({s.lower() for s in signers} == {digest}, 'unexpected APK signer(s)')
print(f'OK: {a.package}, {a.name} ({a.code}), {a.label}; one expected certificate; archive checks passed.')
