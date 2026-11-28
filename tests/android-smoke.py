"""Smoke-test a GymTime APK on a clean, offline Android emulator."""

import argparse
import re
import subprocess
import time
import xml.etree.ElementTree as ET


PACKAGE = 'dev.gymnow.ark'
ACTIVITY = PACKAGE + '/.MainActivity'


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--adb', default='adb')
    parser.add_argument('--serial', required=True)
    parser.add_argument('apk')
    args = parser.parse_args()

    def adb(*command):
        return subprocess.check_output(
            [args.adb, '-s', args.serial, *command], encoding='utf-8', errors='replace', timeout=20
        ).strip()

    if (not args.serial.startswith('emulator-')
            or adb('shell', 'getprop', 'ro.kernel.qemu') != '1'
            or adb('shell', 'settings', 'get', 'global', 'airplane_mode_on') != '1'
            or adb('shell', 'settings', 'get', 'global', 'wifi_on') != '0'):
        parser.error('Use a disposable emulator with airplane mode on and Wi-Fi off.')
    if f'package:{PACKAGE}' in adb('shell', 'pm', 'list', 'packages', PACKAGE).splitlines():
        parser.error('GymTime is already installed on this emulator. Use a clean emulator.')

    def find_label(text, *, prefix=False):
        path = '/data/local/tmp/gymtime-ui.xml'
        for _ in range(8):
            try:
                result = adb('shell', 'uiautomator', 'dump', path)
            except (subprocess.CalledProcessError, subprocess.TimeoutExpired):
                result = ''
            if 'dumped to' in result:
                nodes = ET.fromstring(adb('exec-out', 'cat', path)).iter('node')
                for node in nodes:
                    label = node.attrib.get('text', '')
                    if (label.startswith(text) if prefix else label == text):
                        return node
            time.sleep(0.3)
        raise AssertionError(f'No visible label matching {text!r}')

    def tap_label(text):
        node = find_label(text)
        x1, y1, x2, y2 = map(int, re.findall(r'\d+', node.attrib['bounds']))
        adb('shell', 'input', 'tap', str((x1 + x2) // 2), str((y1 + y2) // 2))

    def launch(action):
        adb('shell', 'am', 'force-stop', PACKAGE)
        adb('shell', 'am', 'start', '-W', '-a', action, '-n', ACTIVITY)

    adb('install', args.apk)
    launch('android.intent.action.MAIN')
    find_label('Search gyms')
    tap_label('CANCEL')
    for action in ('Sign in to Ark', 'Book now', 'Account'):
        assert find_label(action).get('enabled') == 'false', action
    tap_label('Choose gym')
    tap_label('Search gyms')
    adb('shell', 'input', 'text', 'zzz')
    find_label('No matching gyms')
    print('Picker opens and shows an empty result for an unknown branch.')
    adb('shell', 'input', 'keyevent', 'KEYCODE_MOVE_END', 'KEYCODE_DEL', 'KEYCODE_DEL', 'KEYCODE_DEL')
    adb('shell', 'input', 'text', 'spring')
    tap_label('Jurong Spring CC')
    find_label('Gym set to Jurong Spring CC.', prefix=True)

    launch('android.intent.action.MAIN')
    find_label('Jurong Spring CC \u00b7 Official sign-in', prefix=True)
    find_label('Tap Book now for Jurong Spring CC.', prefix=True)
    assert find_label('Book now').get('enabled') == 'true'
    print('Returning launches remember the outlet and wait for Book now.')

    tap_label('Account')
    tap_label('Save Ark login / change password')
    find_label('Remember Ark login')
    tap_label('CANCEL')
    find_label('Tap Book now for Jurong Spring CC.', prefix=True)

    tap_label('Sign in to Ark')
    find_label('The Ark page could not load. Check your connection, then tap Sign in to Ark.')
    tap_label('Book now')
    find_label('The Ark page could not load. Check your connection, then tap Book now.')

    tap_label('Gym')
    tap_label('Search gyms')
    adb('shell', 'input', 'text', 'woodlands')
    tap_label('Woodlands')
    find_label('Gym set to Woodlands.', prefix=True)
    assert find_label('Book now').get('enabled') == 'true'

    launch(PACKAGE + '.ENTRY_ONLY')
    find_label('Woodlands \u00b7 Entry only', prefix=True)
    find_label('The Ark page could not load.', prefix=True)
    print('Android smoke passed: outlet-first setup, idle launches, explicit actions, Entry only and offline errors')


if __name__ == '__main__':
    main()
