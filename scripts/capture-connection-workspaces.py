#!/usr/bin/env python3
"""Walk the current Home and the connection workspaces in both themes on a clean emulator.

Covers the Home of #406/#407/#411: the Routing chips (Global / Iran mode), the "Fast anti-sanction" row
and its setup wizard, the disconnected state of the hero active-connection card, and Secret Chat staying
off Home (LAB flag, off by default). Then the workspaces reached from Home: Connection analytics,
Advanced options (methods, Aether & chains), Protocols, the LAB built-in connections (Aether / WARP,
Serverless Direct), the connection chain builder and Panels -> Smart Manager.

No VPN is started and nothing remote is touched: CI must never fake a connected state, so the hero card is
checked as absent while disconnected (its connected layout is covered by ActiveConnectionHeroTest). The
only settings changed are local to the emulator's fresh install (routing mode, restored afterwards; theme).
"""
import hashlib
import json
import re
import subprocess
import sys
import time
import xml.etree.ElementTree as ET
from pathlib import Path

PACKAGE = 'com.drfxai.maximusvpn.debug'  # applicationIdSuffix of :app:assembleDebug
ACTIVITY = PACKAGE + '/com.example.MainActivity'
OUT = Path('app/build/workspace-captures')
OUT.mkdir(parents=True, exist_ok=True)
DUMP = '/sdcard/maximus-capture.xml'
_last_root = None


def log(msg):
    print(time.strftime('%H:%M:%S'), msg, flush=True)


# Exit code the CI wrapper reads as "the emulator/adb broke, not the UI": it may restart the emulator and retry.
EXIT_INFRA = 75
_TRANSIENT = ('device offline', 'device not found', 'no devices/emulators found', 'device unauthorized',
              'error: closed', 'protocol fault', 'connection reset', 'cannot connect to daemon')
_adb_server_restarted = False


class EmulatorInfraError(RuntimeError):
    """adb lost the emulator and could not get it back: an infrastructure failure, not a UI regression."""


def _raw_adb(args, binary=False, timeout=90):
    return subprocess.run(['adb', *args], capture_output=True, text=not binary, timeout=timeout)


def _text(out):
    return out.decode('utf-8', 'replace') if isinstance(out, bytes) else (out or '')


def device_ready():
    """True once adb sees the emulator as a device and Android reports boot completed."""
    try:
        state = _raw_adb(['get-state'], timeout=15)
        if state.returncode or state.stdout.strip() != 'device':
            return False
        boot = _raw_adb(['shell', 'getprop', 'sys.boot_completed'], timeout=20)
        return boot.returncode == 0 and boot.stdout.strip() == '1'
    except subprocess.TimeoutExpired:
        return False


def wait_device(timeout=120):
    """Wait for adb + sys.boot_completed; True when ready within [timeout] seconds."""
    deadline = time.time() + timeout
    try:
        subprocess.run(['adb', 'wait-for-device'], capture_output=True, timeout=max(5, min(60, timeout)))
    except subprocess.TimeoutExpired:
        pass
    while time.time() < deadline:
        if device_ready():
            return True
        time.sleep(3)
    return False


def recover_device(reason):
    """Bring a dropped adb connection back: reconnect, then (once per run) restart the adb server.

    Raises EmulatorInfraError when the emulator does not come back, so the wrapper can tell infra from UI failures.
    """
    global _adb_server_restarted
    log(f'adb lost the emulator ({reason}); reconnecting')
    try:
        _raw_adb(['reconnect', 'offline'], timeout=20)
    except subprocess.TimeoutExpired:
        pass
    if wait_device(60):
        return
    if not _adb_server_restarted:
        _adb_server_restarted = True
        log('adb still offline; restarting the adb server once')
        subprocess.run(['adb', 'kill-server'], capture_output=True, timeout=30)
        subprocess.run(['adb', 'start-server'], capture_output=True, timeout=30)
        if wait_device(120):
            return
    raise EmulatorInfraError(f'emulator unreachable over adb after recovery ({reason})')


def adb(*args, binary=False, check=True, timeout=90, attempts=3):
    """Run one adb command. A dropped connection (offline, exit 255 with no output, a hung call) is recovered and the
    command retried, at most [attempts] times. A command that fails while the device is healthy is a real failure."""
    for attempt in range(1, attempts + 1):
        try:
            p = _raw_adb(list(args), binary=binary, timeout=timeout)
        except subprocess.TimeoutExpired:
            if attempt == attempts:
                raise EmulatorInfraError(f'adb {args[:4]} timed out {attempts}x after {timeout}s')
            recover_device(f'adb {args[:3]} timed out')
            continue
        err = _text(p.stderr).lower()
        transient = any(t in err for t in _TRANSIENT) or (p.returncode == 255 and not _text(p.stdout).strip())
        if p.returncode and transient and attempt < attempts:
            if device_ready():  # a one-off dropped shell channel: just try again
                time.sleep(2)
            else:
                recover_device(f'adb {args[:3]} exit {p.returncode}: {err.strip()[:120]!r}')
            continue
        if p.returncode and transient and check:
            raise EmulatorInfraError(f'adb {args[:4]} exit {p.returncode} after {attempts} tries: {err.strip()[:300]!r}')
        if check and p.returncode:
            raise RuntimeError(f'adb {args[:4]} exit {p.returncode}: {_text(p.stderr or p.stdout)[:400]!r}')
        return p.stdout
    return p.stdout


def hierarchy(attempts=20):
    """A fresh dump of the screen. The old file is deleted first, so a failed dump can never return a stale screen.

    `uiautomator dump` fails with "could not get idle state" while the app keeps sending accessibility events
    (the animated globe, a ticking status); it usually succeeds a moment later, so it is retried for ~40 s.
    """
    global _last_root
    out = ''
    for i in range(attempts):
        adb('shell', 'rm', '-f', DUMP, check=False)
        out = adb('shell', 'uiautomator', 'dump', '--compressed', DUMP, check=False, timeout=60)
        raw = adb('shell', 'cat', DUMP, check=False)
        if '<hierarchy' in raw:
            _last_root = ET.fromstring(raw[raw.index('<?xml'):] if '<?xml' in raw else raw)
            return _last_root
        time.sleep(1 + (i % 3))
    raise RuntimeError('Android UI hierarchy unavailable: ' + (out or '').strip()[:300])


def nodes(root=None):
    return list((root if root is not None else hierarchy()).iter('node'))


def bounds(node):
    c = list(map(int, re.findall(r'\d+', node.get('bounds', ''))))
    return c if len(c) == 4 and c[2] > c[0] and c[3] > c[1] else None


def label_of(node):
    return (node.get('text') or '', node.get('content-desc') or '')


def match(node, label, mode):
    text, desc = label_of(node)
    if mode == 'exact':
        return label in (text, desc)
    if mode == 'prefix':
        return text.startswith(label) or desc.startswith(label)
    return label in text or label in desc


def find(label, mode='exact', root=None):
    for node in nodes(root):
        if match(node, label, mode) and bounds(node):
            return node
    return None


def center(node):
    b = bounds(node)
    return (b[0] + b[2]) // 2, (b[1] + b[3]) // 2


def contains(label):
    return find(label, mode='contains') is not None


def tap_node(node, settle=2.0):
    x, y = center(node)
    adb('shell', 'input', 'tap', str(x), str(y))
    time.sleep(settle)


def dismiss_popups(root=None):
    """Close the launch pop-ups (language picker, community, update) wherever they show. True if one was closed."""
    root = root if root is not None else hierarchy()
    # ElementTree nodes without children are falsy: always compare with None.
    if find('Choose your language', 'contains', root) is not None or find('Выберите язык', 'contains', root) is not None:
        english = find('English', root=root)
        if english is not None:
            tap_node(english)
        # "Continue" sits at the end of the picker's scrolling column and can be cut off by the screen edge
        # (a sliver a few pixels high that does not take a tap): scroll until the whole button shows.
        for _ in range(5):
            root = hierarchy()
            cont = find('Continue', root=root)
            if cont is not None and bounds(cont)[3] - bounds(cont)[1] >= 40:
                tap_node(cont, 3)
                break
            swipe(root, fraction=.35)
        return True
    for label in ("Don't show again", 'Don\u2019t show again', 'Later'):
        node = find(label, root=root)
        if node is not None and (label != 'Later' or find('New update available', 'contains', root) is not None):
            log('closing launch pop-up: ' + label)
            tap_node(node)
            return True
    # The community pop-up's top-right "Close" (content-desc), for when its "Don't show again" is off screen.
    if find('Join the Community', 'contains', root) is not None:
        close = find('Close', root=root)
        if close is not None:
            log('closing launch pop-up: Close')
            tap_node(close)
            return True
    return False


def wait_for(label, mode='exact', timeout=25):
    """The node for [label], closing launch pop-ups that cover it; they can open several seconds after launch."""
    deadline = time.time() + timeout
    while True:
        root = hierarchy()
        # Close a pop-up first, even past the deadline: one that opened late must never decide the check.
        if dismiss_popups(root):
            deadline = max(deadline, time.time() + 10)
            continue
        node = find(label, mode, root)
        if node is not None:
            return node
        if time.time() > deadline:
            raise AssertionError(f'Missing visible text: {label!r} ({mode})')
        time.sleep(1.5)


def require(label, mode='exact', settle=2.0, timeout=25):
    tap_node(wait_for(label, mode, timeout), settle)


def screen_size(root):
    bs = [bounds(n) for n in root.iter('node')]
    bs = [b for b in bs if b]
    return max(b[2] for b in bs), max(b[3] for b in bs)


def swipe(root, up=True, fraction=.28):
    w, h = screen_size(root)
    a, b = int(h * .70), int(h * (.70 - fraction))
    if not up:
        a, b = b, a
    adb('shell', 'input', 'swipe', str(w // 2), str(a), str(w // 2), str(b), '400')
    time.sleep(1)


def scroll_to(label, mode='exact', ups=14, downs=6):
    """Scroll in short steps until [label] is on screen: down the page first, then back up if it was passed.

    Short steps, because a long swipe can carry a row from below the fold straight under a sticky header.
    """
    for direction, steps in ((True, ups), (False, downs)):
        for _ in range(steps):
            root = hierarchy()
            node = find(label, mode, root)
            if node is not None:
                _, y = center(node)
                _, h = screen_size(root)
                if y < h * .86:  # not under the bottom navigation bar
                    return node
            if dismiss_popups(root):
                continue
            swipe(root, up=direction)
    raise AssertionError('Missing control: ' + label)


def scroll_top():
    for _ in range(6):
        root = hierarchy()
        swipe(root, up=False, fraction=.55)


def back(settle=1.5):
    adb('shell', 'input', 'keyevent', '4')
    time.sleep(settle)


def capture(name, verified_label, mode='contains'):
    if find(verified_label, mode) is None:
        raise AssertionError(f'Target view does not contain {verified_label!r}: {name}')
    time.sleep(1.5)
    png = adb('exec-out', 'screencap', '-p', binary=True)
    if not png.startswith(b'\x89PNG\r\n\x1a\n'):
        raise RuntimeError('ADB screencap failed for ' + name)
    path = OUT / (name + '.png')
    path.write_bytes(png)
    log('captured ' + name)
    return {'screen': name, 'file': path.name, 'sha256': hashlib.sha256(png).hexdigest(),
            'bytes': len(png), 'verified_label': verified_label}


def relaunch():
    adb('shell', 'am', 'force-stop', PACKAGE)
    adb('shell', 'am', 'start', '-W', '-n', ACTIVITY)
    time.sleep(6)
    # The bottom bar's "Tunnel" item is Home; wait_for closes the language picker and launch pop-ups first.
    # A cold start plus slow uiautomator dumps on the CI emulator can take well over 25 s.
    require('Tunnel', timeout=90)


# The app's own "Don't show again" choice for the community pop-up (LaunchPopups.kt, maximus_launch_popups).
_LAUNCH_POPUP_PREFS = ("<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>\n"
                       '    <boolean name="community_hidden" value="true" />\n</map>\n')


def hide_community_popup():
    """Pre-set the community pop-up's "Don't show again" in the debuggable build's private prefs (run-as).

    Only a launch pop-up is skipped; nothing under test changes. dismiss_popups still closes it if this fails.
    """
    import base64
    b64 = base64.b64encode(_LAUNCH_POPUP_PREFS.encode()).decode()
    adb('shell', f"run-as {PACKAGE} sh -c 'mkdir -p shared_prefs && echo {b64} | base64 -d > "
                 f"shared_prefs/maximus_launch_popups.xml'", check=False)
    got = adb('shell', f'run-as {PACKAGE} cat shared_prefs/maximus_launch_popups.xml', check=False)
    log('community pop-up pre-hidden' if 'community_hidden' in (got or '') else
        'could not pre-hide the community pop-up; it will be closed on screen')


def is_on(node):
    return node.get('checked') == 'true' or node.get('selected') == 'true'


def _png_pixels(png, last_row=None):
    """(width, height, rows of RGB tuples) of an 8-bit RGB/RGBA PNG (adb screencap), standard library only."""
    import struct
    import zlib
    pos, idat, width, height, channels = 8, b'', 0, 0, 4
    while pos < len(png):
        length, kind = struct.unpack('>I4s', png[pos:pos + 8])
        data = png[pos + 8:pos + 8 + length]
        if kind == b'IHDR':
            width, height, depth, color = struct.unpack('>IIBB', data[:10])
            if depth != 8 or color not in (2, 6):
                raise RuntimeError(f'Unsupported screencap PNG (depth {depth}, color {color})')
            channels = 4 if color == 6 else 3
        elif kind == b'IDAT':
            idat += data
        pos += 12 + length
    raw, stride, rows, prev = zlib.decompress(idat), width * channels, [], bytearray(width * channels)
    for y in range(height if last_row is None else min(height, last_row + 1)):
        f, line = raw[y * (stride + 1)], bytearray(raw[y * (stride + 1) + 1:(y + 1) * (stride + 1)])
        for i in range(stride):
            a = line[i - channels] if i >= channels else 0
            b = prev[i]
            c = prev[i - channels] if i >= channels else 0
            if f == 1:
                line[i] = (line[i] + a) & 255
            elif f == 2:
                line[i] = (line[i] + b) & 255
            elif f == 3:
                line[i] = (line[i] + (a + b) // 2) & 255
            elif f == 4:
                pa, pb, pc = abs(b - c), abs(a - c), abs(a + b - 2 * c)
                line[i] = (line[i] + (a if pa <= pb and pa <= pc else b if pb <= pc else c)) & 255
        rows.append(line)
        prev = line
    return width, height, channels, rows


def _violet(rows, channels, box):
    """Mean blue-over-green of the chip's inner area: the selected chip has a violet fill, the other the page colour."""
    x0, y0, x1, y1 = box
    dx, dy = (x1 - x0) // 6, (y1 - y0) // 6
    total = n = 0
    for y in range(y0 + dy, y1 - dy, 3):
        row = rows[y]
        for x in range(x0 + dx, x1 - dx, 3):
            r, g, b = row[x * channels:x * channels + 3]
            total += b - g
            n += 1
    return total / max(n, 1)


def routing_chips():
    root = hierarchy()
    chips = {}
    for key, prefix in (('global', 'Global. '), ('iran', 'Iran mode. ')):
        node = find(prefix, 'prefix', root)
        if node is None:
            raise AssertionError('Routing chip missing: ' + key)
        chips[key] = node
    return chips


def routing_on(chips):
    """The routing chips that are on.

    The accessibility tree is read first (checked/selected). The Home chips are plain Compose selectable boxes whose
    selection uiautomator does not always report (both read checked=false on the CI emulator), so when the tree names
    no chip the screen decides: the chosen chip is the one drawn with the violet selection fill.
    """
    on = [k for k, n in chips.items() if is_on(n)]
    if on:
        return on
    png = adb('exec-out', 'screencap', '-p', binary=True)
    if not png.startswith(b'\x89PNG\r\n\x1a\n'):
        raise RuntimeError('ADB screencap failed for the routing chips')
    _, _, channels, rows = _png_pixels(png, max(bounds(n)[3] for n in chips.values()))
    tint = {k: _violet(rows, channels, bounds(n)) for k, n in chips.items()}
    log('routing chip violet tint: ' + ', '.join(f'{k}={v:.1f}' for k, v in tint.items()))
    hi, lo = sorted(tint, key=tint.get, reverse=True)
    return [hi] if tint[hi] - tint[lo] >= 6 else []


def check_home(theme, captures, seen_text):
    # Top of Home, disconnected: globe, status, power button.
    wait_for('Not connected')
    wait_for('Connect or disconnect')
    captures.append(capture('home-top-' + theme, 'Not connected', 'exact'))
    scroll_to('Tap the button to connect')

    # Routing chips (#406): both present, exactly one on; switching flips them, then the original is restored.
    scroll_to('ROUTING')
    # Bring the panel to mid-screen so the chips below the heading are clear of the bottom navigation bar.
    for _ in range(3):
        root = hierarchy()
        heading = find('ROUTING', root=root)
        if heading is not None and center(heading)[1] < screen_size(root)[1] * .5:
            break
        swipe(root, fraction=.25)
    wait_for('tap to switch')
    chips = routing_chips()
    on = routing_on(chips)
    if len(on) != 1:
        raise AssertionError(f'Exactly one routing chip must be on, found {on}')
    original = on[0]
    other = 'iran' if original == 'global' else 'global'
    tap_node(chips[other])
    if routing_on(routing_chips()) != [other]:
        raise AssertionError(f'Routing chip {other} did not take the selection')
    tap_node(chips[original])
    if routing_on(routing_chips()) != [original]:
        raise AssertionError(f'Routing chip {original} could not be restored')

    # Fast anti-sanction row (#406): title, services, its switch (off until set up) and the setup call to action.
    scroll_to('Other apps untouched')
    for label in ('Fast anti-sanction', 'AI apps through a clean exit', 'ChatGPT', 'Claude', 'Gemini'):
        wait_for(label)
    captures.append(capture('home-routing-anti-sanction-' + theme, 'Fast anti-sanction', 'exact'))
    # "Set up in 3 steps", or "Continue setup (step N of 3)" once the first theme's pass opened the wizard.
    setup = None
    for _ in range(4):
        root = hierarchy()
        setup = find('Set up in 3 steps', 'prefix', root)
        if setup is None:
            setup = find('Continue setup', 'prefix', root)
        if setup is not None and center(setup)[1] < screen_size(root)[1] * .86:
            break
        setup = None
        swipe(root, fraction=.2)
    if setup is None:
        raise AssertionError('Fast anti-sanction setup button missing')
    tap_node(setup)
    wait_for('This mode sends only AI apps', 'prefix')
    captures.append(capture('anti-sanction-setup-' + theme, 'This mode sends only AI apps'))
    require('Cancel')
    if contains('This mode sends only AI apps'):
        raise AssertionError('Anti-sanction setup did not close')

    # Hero active-connection card (#407) is only drawn while connected; disconnected Home shows the plain
    # "Connection analytics" row in its place.
    scroll_to('Connection analytics')
    for label in ('ACTIVE CONNECTION PATH', 'CONNECTED · ', 'Protected by post-quantum encryption'):
        if contains(label):
            raise AssertionError('Hero active-connection card shown while disconnected: ' + label)

    # Secret Chat stays off Home unless LAB -> Developer turns it on (#411). Read the whole page once.
    scroll_top()
    for _ in range(14):
        root = hierarchy()
        for node in root.iter('node'):
            seen_text.update(t for t in label_of(node) if t)
        if find('Advanced options', root=root) is not None:
            break
        swipe(root, fraction=.45)
    leaked = sorted(t for t in seen_text if 'Secret Chat' in t)
    if leaked:
        raise AssertionError(f'Secret Chat is reachable from Home with the LAB flag off: {leaked}')


def take_emulator_offline():
    """Airplane mode plus Wi-Fi and mobile data off for the walk (adb does not use the guest network).

    The walk never needs the network (see the module doc: nothing remote is touched), but a fresh install syncs the
    live subscription and then probes its servers through Xray and scans for clean IPs in the background. On the
    hosted runner the emulator process died in the middle of that probing in every attempt (2-4 min after launch,
    on whatever screen the walk was on), so the walk runs offline. CAPTURE_KEEP_NETWORK=1 keeps it online.
    """
    import os
    if os.environ.get('CAPTURE_KEEP_NETWORK') == '1':
        log('network left on (CAPTURE_KEEP_NETWORK=1)')
        return
    adb('shell', 'cmd', 'connectivity', 'airplane-mode', 'enable', check=False)
    adb('shell', 'svc', 'wifi', 'disable', check=False)
    adb('shell', 'svc', 'data', 'disable', check=False)
    state = (adb('shell', 'settings', 'get', 'global', 'airplane_mode_on', check=False) or '').strip()
    log('emulator offline for the walk' if state == '1' else f'airplane mode not confirmed ({state!r}); Wi-Fi/data off')


def main():
    if not wait_device(180):
        raise EmulatorInfraError('emulator not ready (adb + sys.boot_completed) after 180 s')
    adb('shell', 'pm', 'clear', PACKAGE, check=False)
    hide_community_popup()
    take_emulator_offline()
    adb('shell', 'pm', 'grant', PACKAGE, 'android.permission.POST_NOTIFICATIONS', check=False)
    adb('shell', 'wm', 'size', '1080x2400')
    adb('shell', 'wm', 'density', '420')
    for key in ('window_animation_scale', 'transition_animation_scale', 'animator_duration_scale'):
        adb('shell', 'settings', 'put', 'global', key, '0', check=False)
    captures = []
    seen_text = set()
    for theme_title in ('Dark', 'Light'):
        theme = theme_title.lower()
        log('== ' + theme_title)
        # Start at the top of Home instead of restoring its previous scroll position.
        relaunch()
        root = hierarchy()
        active = any((n.get('content-desc') or '').startswith(theme_title + ' mode active.') for n in root.iter('node'))
        if not active:
            require(theme_title + ' Theme')
            wait_for(theme_title + ' mode active.', 'prefix')

        check_home(theme, captures, seen_text)

        relaunch()
        tap_node(scroll_to('Connection analytics'))
        captures.append(capture('connection-analytics-' + theme, 'Connection latency'))
        back()

        tap_node(scroll_to('Advanced options'))
        wait_for('Choose a built-in connection method.')
        captures.append(capture('config-free-methods-' + theme, 'Choose a built-in connection method.'))
        require('Aether & chains')
        captures.append(capture('config-free-transports-' + theme, 'Build a connection chain'))
        require('Close')

        require('Nodes')
        require('Protocols')
        captures.append(capture('protocols-' + theme, 'Network check'))
        back()

        for link, title, name in (('Aether / WARP', 'Aether WARP', 'aether'),
                                  ('Serverless Direct', 'Serverless Direct', 'direct')):
            require('LAB')
            tap_node(scroll_to(link))
            captures.append(capture(name + '-' + theme, title))
            require('Advanced')
            scroll_to('Outbound', 'contains')
            require('Diagnostics')
            scroll_to('HTTPS traffic')
            if not contains('Pending'):
                raise AssertionError('Unmeasured access must not appear verified')
            require('Connect')
            back(2)

        require('LAB')
        tap_node(scroll_to('Connection chain'))
        captures.append(capture('connection-chain-' + theme, 'Traffic route'))
        tap_node(scroll_to('Compatibility'))
        require('Done')
        scroll_to('Save chain')
        if not contains('Test chain'):
            raise AssertionError('Chain test action is missing')
        captures.append(capture('connection-chain-actions-' + theme, 'Save chain'))
        back()

        require('Panels')
        wait_for('Server + Cloudflare + Tunnel control center', 'contains')
        open_manager()
        captures.append(capture('smart-manager-' + theme, 'Connect your first VPS'))
        # The form must be reachable; credentials are never filled and no remote host is inspected.
        require('Add VPS')
        back()
        back()
    (OUT / 'captures.json').write_text(json.dumps(captures, indent=2))
    log('PASS: Home (routing, Fast anti-sanction, hero card off while disconnected, no Secret Chat), '
        'Analytics, connection methods, Protocols and LAB workspaces in both themes')


def open_manager():
    for _ in range(7):
        node = find('Smart Manager')
        if node is not None:
            tap_node(node)
            return
        tab = next((n for n in (find(t) for t in ('Install', 'Cloudflare', 'Clean IP', 'Servers')) if n is not None), None)
        if tab is None:
            raise AssertionError('Panels navigation is missing')
        _, y = center(tab)
        adb('shell', 'input', 'swipe', '900', str(y), '130', str(y), '350')
        time.sleep(1)
    raise AssertionError('Smart Manager navigation is missing')


if __name__ == '__main__':
    try:
        main()
    except EmulatorInfraError as e:
        print(f'::warning title=Connection workspace capture::emulator infrastructure failure: {e}', flush=True)
        try:
            print(_text(_raw_adb(['devices', '-l'], timeout=15).stdout))
        except Exception:
            pass
        sys.exit(EXIT_INFRA)
    except Exception:
        try:
            (OUT / 'failure.png').write_bytes(adb('exec-out', 'screencap', '-p', binary=True, check=False, attempts=1, timeout=30))
            root = _last_root
            try:
                if device_ready():  # a dead emulator would only spend minutes in recovery here
                    root = hierarchy(attempts=5)
            except Exception:
                pass
            if root is not None:
                (OUT / 'failure.xml').write_text(ET.tostring(root, encoding='unicode'))
                print('--- last screen (text | content-desc | bounds):')
                for node in root.iter('node'):
                    text, desc = label_of(node)
                    if text or desc:
                        print(f'  {text[:70]!r} | {desc[:50]!r} | {node.get("bounds")}')
            print(adb('logcat', '-d', '-b', 'crash', check=False, attempts=1, timeout=30)[-3500:])
        except Exception as e:  # never hide the original failure
            print('failure report incomplete:', e, file=sys.stderr)
        raise
