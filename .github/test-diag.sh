#!/usr/bin/env bash
export PATH="$HOME/.local/bin:$HOME/.deno/bin:$PATH"
set +e
trace6() { curl -6 -sS --max-time 8 https://www.cloudflare.com/cdn-cgi/trace 2>/dev/null | grep -E '^(ip|warp|loc|colo)=' | tr '\n' ' '; echo; }
URL="https://www.youtube.com/watch?v=xGqX4q4j_VQ"
echo "CLIENT=$CLIENT"
timeout 15 sudo warp-cli --accept-tos registration new >/dev/null 2>&1
timeout 15 sudo warp-cli --accept-tos connect >/dev/null 2>&1
for i in 1 2 3 4 5 6 7 8 9 10; do sleep 2; trace6 | grep -q 'warp=on' && break; done
for attempt in 1 2 3 4 5 6; do
  echo "== ATTEMPT $attempt $(trace6)"
  if [ "$attempt" -gt 1 ]; then
    timeout 15 sudo warp-cli --accept-tos disconnect >/dev/null 2>&1
    sleep 1
    if [ "$attempt" = "3" ] || [ "$attempt" = "5" ]; then
      timeout 15 sudo warp-cli --accept-tos registration delete >/dev/null 2>&1
      sleep 1
      timeout 15 sudo warp-cli --accept-tos registration new >/dev/null 2>&1
    fi
    timeout 15 sudo warp-cli --accept-tos connect >/dev/null 2>&1
    for i in 1 2 3 4 5 6 7 8 9 10; do sleep 2; trace6 | grep -q 'warp=on' && break; done
    echo "   rotated $(trace6)"
  fi
  rm -f /tmp/dl*
  timeout 45 yt-dlp -6 -v --newline --js-runtimes deno --extractor-args "youtube:player_client=$CLIENT" -f "137+140-drc/bestvideo*[height<=1080]+bestaudio/best" --merge-output-format mp4 --no-playlist --no-mtime -o "/tmp/dl.%(ext)s" "$URL" > /tmp/yt.log 2>&1
  rc=$?
  sz=$(stat -c%s /tmp/dl.* 2>/dev/null | sort -n | tail -1)
  echo "   rc=$rc size=${sz:-0}"
  grep -aE "Retrieved a gvs|Generating a gvs|Downloading [0-9]+ format|playability status|ERROR|HTTP Error|Destination|\[download\].*%|Merger" /tmp/yt.log | tail -5 | cut -c1-190
  if [ -n "$sz" ] && [ "$sz" -gt 8000000 ]; then echo "CLIENT=$CLIENT STREAMED_OK attempt=$attempt size=$sz"; break; fi
  if [ "$rc" = "0" ]; then echo "CLIENT=$CLIENT COMPLETED attempt=$attempt"; break; fi
done
exit 0
