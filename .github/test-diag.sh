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
BEST=$(python3 - "$U" <<'PY'
import subprocess, sys
u = sys.argv[1]
cands = [1024*1024, 1536*1024, 2*1024*1024, 3*1024*1024, 4*1024*1024, 6*1024*1024, 8*1024*1024]
best = 0
for n in cands:
    p = subprocess.run(['curl','-6','-sS','--max-time','20','-o','/dev/null','-w','%{http_code}','-r',f'0-{n-1}',u], capture_output=True, text=True)
    print('span', n, '->', p.stdout.strip(), flush=True)
    if p.stdout.strip() == '206' and best == 0:
        best = n
# test non-zero start offsets with 1MiB
for start in [1024*1024, 5*1024*1024, 100*1024*1024]:
    end = start + 1024*1024 - 1
    p = subprocess.run(['curl','-6','-sS','--max-time','20','-o','/dev/null','-w','%{http_code} %{size_download}','-r',f'{start}-{end}',u], capture_output=True, text=True)
    print('offset', start, end, '->', p.stdout.strip(), flush=True)
print('BEST_SPAN=%d' % best)
PY
)
echo "$BEST"
SPAN=$(echo "$BEST" | grep -o 'BEST_SPAN=[0-9]*' | cut -d= -f2)
echo "USING CHUNK SIZE: $SPAN"
timeout 260 yt-dlp -6 -v --js-runtimes deno --extractor-args "youtube:player_client=tv_simply" --http-chunk-size "$SPAN" -f "$FORMAT" --merge-output-format mp4 --no-playlist --no-mtime -o "/tmp/out.%(ext)s" "$URL" > /tmp/full.log 2>&1
echo "FULL_EXIT=$?"
ls -lh /tmp/out* 2>/dev/null
grep -aE "Downloading [0-9]+ format|Destination|100% of|Merger|ERROR|HTTP Error|Invoking|has already been downloaded|Resuming" /tmp/full.log | tail -12 | cut -c1-220
exit 0
