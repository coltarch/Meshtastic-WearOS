#!/usr/bin/env python3
"""Check that the Wear listener's manifest paths match the shared protocol."""
from pathlib import Path
import re
import xml.etree.ElementTree as ET

root = Path(__file__).resolve().parent.parent
source = (root / 'core/model/src/org/meshtastic/core/model/WatchSyncProtocol.kt').read_text(encoding='utf-8')
constants = dict(re.findall(r'^\s*const val ([A-Z_]+) = "(/[^"]+)"\s*$', source, re.MULTILINE))
manifest = ET.parse(root / 'wear/src/AndroidManifest.xml')
android = '{http://schemas.android.com/apk/res/android}'
service = next(s for s in manifest.iter('service') if s.get(android + 'name') == 'org.meshtastic.wear.DataLayerListenerService')
expected = {
    'com.google.android.gms.wearable.DATA_CHANGED': {'NODES', 'MESSAGES', 'CHANNELS', 'QUICK_REPLIES', 'RADIO_STATUS', 'CATEGORY_REVOCATION', 'SNAPSHOT_PREFIX', 'VERSIONED_REVOCATION_PREFIX'},
    'com.google.android.gms.wearable.MESSAGE_RECEIVED': {'NODES', 'MESSAGES', 'CHANNELS', 'QUICK_REPLIES', 'RADIO_STATUS', 'CLEAR_CATEGORY', 'VERSIONED_PAYLOAD', 'VERSIONED_CLEAR', 'SYNC_STARTED', 'SYNC_COMPLETED', 'SYNC_FAILED'},
}
for intent in service.findall('intent-filter'):
    action = intent.find('action').get(android + 'name')
    if action not in expected:
        continue
    actual = {d.get(android + 'pathPrefix') for d in intent.findall('data') if d.get(android + 'pathPrefix')}
    paths = {constants[name] for name in expected.pop(action)}
    if actual != paths:
        raise SystemExit(f'{action}: manifest paths differ from protocol: {actual ^ paths}')
if expected:
    raise SystemExit(f'Missing Wear intent filters: {set(expected)}')
print('Wear manifest paths match the shared protocol.')
