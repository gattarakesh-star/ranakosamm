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
python3 - "$U" <<'PY'
import subprocess, sys, urllib.request
u = sys.argv[1]
ua = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/156.0.0.0 Safari/537.36'
for i in range(4):
    start = i * 1024 * 1024
    end = start + 1024 * 1024 - 1
    req = urllib.request.Request(u, headers={'Range': f'bytes={start}-{end}', 'User-Agent': ua, 'Accept-Encoding': 'identity'})
    try:
        with urllib.request.urlopen(req, timeout=30) as r:
            data = r.read()
            print('py seq', i, start, end, r.status, len(data), r.headers.get('Content-Range'), flush=True)
    except Exception as e:
        print('py seq', i, start, end, 'ERR', str(e)[:150], flush=True)
for i in range(3):
    start = i * 8 * 1024 * 1024
    end = start + 8 * 1024 * 1024 - 1
    p = subprocess.run(['curl','-6','-sS','--max-time','60','-o','/dev/null','-w','%{http_code} %{size_download}','-r',f'{start}-{end}',u], capture_output=True, text=True)
    print('curl8M', i, start, end, p.stdout.strip(), flush=True)
PY
echo "----- YT-DLP CHUNK 8M TRAFFIC"
timeout 90 yt-dlp -6 -v --print-traffic --js-runtimes deno --extractor-args "youtube:player_client=tv_simply" --http-chunk-size 8M -f 137 -o "/tmp/d.%(ext)s" "$URL" > /tmp/d.log 2>&1
echo "D_EXIT=$?"
ls -l /tmp/d.* 2>/dev/null
python3 - <<'PY'
import re
lines = open('/tmp/d.log', encoding='utf-8', errors='replace').read().splitlines()
keep = []
for l in lines:
    if ('send: b' in l) or ('reply: ' in l) or ('ERROR' in l) or ('HTTP Error' in l) or ('Destination' in l) or ('has already' in l) or ('Resuming' in l) or ('content-len' in l.lower()) or ('[download]' in l and '%' in l):
        s = re.sub(r'GET /videoplayback\?[^ ]+', 'GET /videoplayback?...', l.strip())
        if 'send: b' in s:
            m = re.search(r"Range: [^\\]+", s)
            m2 = re.search(r"User-Agent: [^\\]+", s)
            s = 'SEND ' + (m.group(0) if m else 'no-range') + ' | ' + (m2.group(0)[:60] if m2 else '')
        keep.append(s[:300])
print('\n'.join(keep[-40:]))
PY
exit 0
