"""Builds the plate-camera files the app loads: every ALPR mapped on OpenStreetMap, split into
20 x 20 degree region files. Run daily by GitHub Actions. Data (c) OpenStreetMap contributors, ODbL."""
import json, math, os, sys, time, urllib.parse, urllib.request

OUT = sys.argv[1] if len(sys.argv) > 1 else 'site/cams'
SERVERS = ['https://overpass-api.de/api/interpreter', 'https://overpass.private.coffee/api/interpreter']
Q = '[out:json][timeout:900];(node["surveillance:type"="ALPR"];node["surveillance:type"="alpr"];);out body;'
UA = {'User-Agent': 'LamedVav camera list builder (GitHub Actions, daily)'}
TILE = 20

def fetch():
    for attempt in range(3):
        for url in SERVERS:
            try:
                req = urllib.request.Request(url, data=urllib.parse.urlencode({'data': Q}).encode(), headers=UA)
                with urllib.request.urlopen(req, timeout=1000) as r:
                    j = json.load(r)
                if j.get('elements'):
                    return j['elements']
                print('empty reply from', url, j.get('remark'))
            except Exception as e:
                print('failed', url, e)
        time.sleep(60)
    return None

els = fetch()
if els is None:
    print('No server answered: keeping the previous files'); sys.exit(0)
os.makedirs(OUT, exist_ok=True)
for f in os.listdir(OUT):
    os.remove(os.path.join(OUT, f))
tiles = {}
for e in els:
    t = e.get('tags', {})
    key = f"{math.floor(e['lat'] / TILE) * TILE}_{math.floor(e['lon'] / TILE) * TILE}"
    tiles.setdefault(key, []).append([e['id'], round(e['lat'], 6), round(e['lon'], 6),
        t.get('manufacturer') or t.get('brand') or '', t.get('direction') or t.get('camera:direction') or '', t.get('operator') or ''])
for k, v in tiles.items():
    with open(os.path.join(OUT, k + '.json'), 'w') as f:
        json.dump(v, f, separators=(',', ':'))
updated = int(time.time())
with open(os.path.join(OUT, 'index.json'), 'w') as f:
    json.dump({'updated': updated, 'tile': TILE, 'regions': sorted(tiles), 'count': len(els),
               'license': 'Data (c) OpenStreetMap contributors, ODbL 1.0'}, f)
print(len(els), 'cameras in', len(tiles), 'regions')
