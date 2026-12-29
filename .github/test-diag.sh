#!/usr/bin/env bash
export PATH="$HOME/.local/bin:$HOME/.deno/bin:$PATH"
set +e
trace6() { curl -6 -sS --max-time 8 https://www.cloudflare.com/cdn-cgi/trace 2>/dev/null | grep -E '^(ip|warp|loc|colo)=' | tr '\n' ' '; echo; }
URL="https://www.youtube.com/watch?v=xGqX4q4j_VQ"
FORMAT="137+140-drc/bestvideo*+bestaudio/best"
timeout 15 sudo warp-cli --accept-tos registration new >/dev/null 2>&1
timeout 15 sudo warp-cli --accept-tos connect >/dev/null 2>&1
for i in 1 2 3 4 5 6 7 8 9 10; do sleep 2; trace6 | grep -q 'warp=on' && break; done
echo "INIT6: $(trace6)"
for round in 1 2 3 4 5 6; do
  timeout 55 yt-dlp -6 --js-runtimes deno --extractor-args "youtube:player_client=tv_simply" -f "$FORMAT" --no-playlist -g "$URL" > /tmp/g6.out 2> /tmp/g6.err
  grc=$?
  echo "ROUND $round G6_EXIT=$grc lines=$(wc -l < /tmp/g6.out) $(trace6)"
  if [ "$grc" = "0" ] && grep -q '^https://' /tmp/g6.out; then break; fi
  timeout 15 sudo warp-cli --accept-tos disconnect >/dev/null 2>&1
  sleep 1
  timeout 15 sudo warp-cli --accept-tos connect >/dev/null 2>&1
  for i in 1 2 3 4 5 6 7 8 9 10; do sleep 2; trace6 | grep -q 'warp=on' && break; done
done
grep '^https://' /tmp/g6.out > /tmp/urls.txt
[ -s /tmp/urls.txt ] || { echo NO_URLS; exit 0; }
U=$(sed -n '1p' /tmp/urls.txt)
A=$(sed -n '2p' /tmp/urls.txt)
python3 - "$U" "$A" <<'PY'
import subprocess, sys, urllib.request
u, a = sys.argv[1], sys.argv[2]
ua = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/153.0.0.0 Safari/537.36'
def c(name, rng=None, extra=None, timeout=20):
    cmd = ['curl','-6','-sS','--max-time',str(timeout),'-o','/tmp/body','-w','%{http_code} %{size_download}']
    if rng: cmd += ['-r', rng]
    if extra: cmd += extra
    cmd += [u]
    p = subprocess.run(cmd, capture_output=True, text=True)
    body = open('/tmp/body','rb').read(120) if p.returncode == 0 else b''
    print(name, 'rc=%s' % p.returncode, p.stdout.strip(), 'body=%r' % body, flush=True)
for rng in ['0-2000','0-999999','0-1048575','0-10485759','0-10485760','0-50000000','0-403906137','0-403906136','0-','100-2000']:
    c('rng='+rng, rng)
c('norange')
c('rng0-1000000+ua', '0-1000000', ['-A', ua])
c('rng0-+ua', '0-', ['-A', ua])
c('rng0-+ae-identity', '0-', ['-H', 'Accept-Encoding: identity'])
for rng in ['bytes=0-2000','bytes=0-999999','bytes=0-10485759','bytes=0-']:
    req = urllib.request.Request(u, headers={'Range': rng, 'User-Agent': ua})
    try:
        with urllib.request.urlopen(req, timeout=20) as r:
            data = r.read(120)
            print('py', rng, r.status, r.headers.get('Content-Length'), repr(data[:50]))
    except Exception as e:
        print('py', rng, 'ERR', str(e)[:120])
for rng in ['0-2000','0-']:
    p = subprocess.run(['curl','-6','-sS','--max-time','20','-o','/tmp/abody','-w','%{http_code} %{size_download}','-r',rng,a], capture_output=True, text=True)
    print('audio rng='+rng, p.returncode, p.stdout.strip(), repr(open('/tmp/abody','rb').read(60)), flush=True)
total = 403906138
chunk = 10485760
with open('/tmp/chunked.bin','wb') as f:
    for i, start in enumerate(range(0, 3*chunk, chunk)):
        end = min(start+chunk-1, total-1)
        p = subprocess.run(['curl','-6','-sS','--max-time','60','-r',f'{start}-{end}',u], capture_output=True)
        print('chunk', i, start, end, 'rc', p.returncode, 'len', len(p.stdout), 'head', repr(p.stdout[:16]), flush=True)
        f.write(p.stdout)
print('chunked_total', len(open('/tmp/chunked.bin','rb').read()), flush=True)
PY
echo "----- YT-DLP CHUNKED 1M TRAFFIC"
timeout 30 yt-dlp -6 -v --print-traffic --http-chunk-size 1M -f 137 -o "/tmp/d.%(ext)s" "$U" > /tmp/d.log 2>&1
echo "D_EXIT=$?"
python3 - <<'PY'
import re
for l in open('/tmp/d.log', encoding='utf-8', errors='replace'):
    if ('send: b' in l) or ('reply: ' in l) or ('Range' in l) or ('ERROR' in l) or ('HTTP Error' in l) or ('Destination' in l) or ('content-len' in l.lower()):
        s = re.sub(r'GET /videoplayback\?[^ ]+', 'GET /videoplayback?...', l.strip())
        print(s[:350])
PY
exit 0
