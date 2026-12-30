#!/usr/bin/env python3
# Failover test (Hark 2026-12-30): pin a path, blackhole it, time how long NEW connections through
# the pool (127.0.0.1:18090) fail before the autopilot moves them. usage: failover_test.py TAG MODE
#   MODE blackhole: iptables DROP on the path's own traffic (a silent stall, the hard case)
#   MODE stop:      stop the carrier's unit (socket refused, the easy case)
import json, subprocess, sys, time, threading
tag, mode = sys.argv[1], sys.argv[2]
RULES = {'m-paqet': ['OUTPUT', '-p', 'tcp', '--sport', '17392', '-j', 'DROP'],
         'm-frtls': ['INPUT', '-p', 'tcp', '--dport', '18443', '-j', 'DROP']}
UNITS = {'m-paqet': 'maximus-ap-paqet', 'm-frtls': 'maximus-ap-frps'}
st = lambda: json.load(open('/run/maximus-autopilot/state.json'))
open('/run/maximus-autopilot/pin', 'w').write(tag)
t0 = time.time()
while st()['current'] != tag:
    if time.time() - t0 > 30: sys.exit('pin did not take')
    time.sleep(0.5)
print(f'pinned {tag}, current={st()["current"]}', flush=True)
time.sleep(4)
results = []
stop = False
def prober():
    while not stop:
        a = time.time()
        r = subprocess.run(['curl', '-s', '-o', '/dev/null', '--max-time', '4', '-x', 'socks5h://127.0.0.1:18090',
                            '-w', '%{http_code}', 'http://www.gstatic.com/generate_204'], capture_output=True, text=True)
        results.append((a, time.time(), r.stdout == '204'))
        time.sleep(max(0, 0.5 - (time.time() - a)))
ths = [threading.Thread(target=prober) for _ in range(2)]
[t.start() for t in ths]
time.sleep(3)
kill = time.time()
if mode == 'blackhole':
    subprocess.run(['iptables', '-I'] + RULES[tag])
else:
    subprocess.run(['systemctl', 'stop', UNITS[tag]])
switched = None
while time.time() - kill < 60:
    s = st()
    if s['current'] != tag:
        switched = time.time(); break
    time.sleep(0.2)
time.sleep(6)
stop = True; [t.join() for t in ths]
if mode == 'blackhole':
    subprocess.run(['iptables', '-D'] + RULES[tag])
else:
    subprocess.run(['systemctl', 'start', UNITS[tag]])
import os; os.unlink('/run/maximus-autopilot/pin')
after = [r for r in results if r[0] >= kill]
fails = [r for r in after if not r[2]]
first_ok_after = next((r for r in after if r[2] and r[0] > (fails[-1][0] if fails else kill)), None)
print(f'mode {mode}: autopilot switched {tag} -> {st()["current"]} after {switched - kill:.1f} s' if switched else 'NO SWITCH within 60 s')
print(f'probes after kill: {len(after)}, failed: {len(fails)}; last failed probe started {fails[-1][0] - kill:.1f} s after kill' if fails else 'no probe failed')
if first_ok_after:
    print(f'new connections OK again from {first_ok_after[0] - kill:.1f} s after kill (probe started then, finished {first_ok_after[1] - kill:.1f})')
