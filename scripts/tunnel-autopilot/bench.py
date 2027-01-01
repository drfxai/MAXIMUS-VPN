#!/usr/bin/env python3
# Bulk throughput bench through each local SOCKS path on the Iran relay (Hark, 2026-12-30).
# usage: bench.py [rounds] [bytes] [par] [tags...]   reads members from the pool / autopilot config.
import json, subprocess, sys, time, os
rounds = int(sys.argv[1]) if len(sys.argv) > 1 else 2
nbytes = int(sys.argv[2]) if len(sys.argv) > 2 else 4 * 1048576
par = int(sys.argv[3]) if len(sys.argv) > 3 else 2
want = sys.argv[4:]
URLS = ['http://cachefly.cachefly.net/100mb.test', 'https://ash-speed.hetzner.com/100MB.bin']
members = {}
for path in ('/etc/maximus/autopilot/paths.json',):
    if os.path.exists(path):
        for p in json.load(open(path))['paths']:
            members[p['tag']] = p['proxy']
if not members:
    cfg = json.load(open('/etc/maximus/pool/config.json'))
    for o in cfg['outbounds']:
        if o['tag'].startswith('m-'):
            st = o['settings']
            s = st['servers'][0] if 'servers' in st else st  # nested (Xray 26.11) or flat (26.12+, pool-gen) form
            u = s['users'][0] if s.get('users') else s
            a = f"{u['user']}:{u['pass']}@" if u.get('user') else ''
            members[o['tag']] = f"socks5h://{a}{s['address']}:{s['port']}"
members['POOL'] = 'socks5h://127.0.0.1:18090'
tags = want or list(members)
for r in range(rounds):
    for t in tags:
        url = URLS[r % len(URLS)]
        t0 = time.time()
        ps = [subprocess.Popen(['curl', '-s', '-o', '/dev/null', '-r', f'0-{nbytes-1}', '--max-time', '25', '-x', members[t],
                                '-w', '%{size_download} %{speed_download} %{time_starttransfer} %{http_code}', url],
                               stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True) for _ in range(par)]
        outs = [p.communicate()[0].split() for p in ps]
        wall = time.time() - t0
        tot = sum(int(o[0]) for o in outs if o)
        sp = [float(o[1]) / 1e6 for o in outs if o]
        tt = [float(o[2]) for o in outs if o]
        print(f"r{r} {t:10s} {url.split('/')[2]:22s} total {tot/1e6:6.1f}MB in {wall:5.1f}s = {tot/wall/1e6:6.2f} MB/s "
              f"(streams {' '.join(f'{x:.2f}' for x in sp)}; ttfb max {max(tt) if tt else 0:.2f}s; codes {' '.join(o[3] for o in outs if o)})", flush=True)
