import gzip, os, re, shutil, struct, sys

# Im Server-Ordner (dort, wo server.properties liegt) ausführen, Server vorher stoppen.
# Optional: python3 kartenzaehler.py <Mindestnummer>  (z. B. die höchste Nummer eines Bildes, dessen Datei fehlt)
props = dict(l.split('=', 1) for l in open('server.properties', encoding='utf-8').read().splitlines() if '=' in l and not l.startswith('#'))
world = props.get('level-name', 'world').replace('\\:', ':')
maps = os.path.join(world, 'data', 'minecraft', 'maps')
try:
    import fcntl
    with open(os.path.join(world, 'session.lock'), 'a') as lock:
        fcntl.lockf(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
        fcntl.lockf(lock, fcntl.LOCK_UN)
except ImportError:
    pass
except OSError:
    sys.exit('Der Server läuft noch. Erst stoppen, dann nochmal.')
ids = [int(f[:-4]) for f in os.listdir(maps) if re.fullmatch(r'\d+\.dat', f)] if os.path.isdir(maps) else []
target = max(ids + [int(sys.argv[1]) if len(sys.argv) > 1 else -1])
path = os.path.join(maps, 'last_id.dat')
raw = gzip.open(path).read() if os.path.exists(path) else None
tag = b'\x03\x00\x03map'
current = struct.unpack('>i', raw[raw.index(tag) + 6:][:4])[0] if raw else -1
print(f'Welt: {world}  Zähler: {current}  höchste Karte: {max(ids) if ids else "keine"}  Ziel: {target}')
if current >= target:
    sys.exit('Alles in Ordnung, nichts geändert.')
if raw:
    at = raw.index(tag) + 6
    new = raw[:at] + struct.pack('>i', target) + raw[at + 4:]
    shutil.copy2(path, path + '.bak')
else:
    sample = gzip.open(os.path.join(maps, f'{max(ids)}.dat')).read()
    dv = b'\x03\x00\x0bDataVersion'
    version = sample[sample.index(dv) + len(dv):][:4]
    new = b'\x0a\x00\x00' + dv + version + b'\x0a\x00\x04data' + tag + struct.pack('>i', target) + b'\x00\x00'
with gzip.open(path, 'wb') as out:
    out.write(new)
print(f'Zähler auf {target} gesetzt. Die nächste neue Karte bekommt die Nummer {target + 1}.'
      + (' Sicherung: last_id.dat.bak' if raw else ''))
