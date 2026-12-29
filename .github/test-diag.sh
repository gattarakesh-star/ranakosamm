#!/usr/bin/env bash
export PATH="$HOME/.local/bin:$HOME/.deno/bin:$PATH"
set +e
trace6() { curl -6 -sS --max-time 8 https://www.cloudflare.com/cdn-cgi/trace 2>/dev/null | grep -E '^(ip|warp|loc|colo)=' | tr '\n' ' '; echo; }
URL="https://www.youtube.com/watch?v=xGqX4q4j_VQ"
FMT="bestvideo[height<=1080][ext=mp4]+bestaudio[ext=m4a]/bestvideo[height<=1080]+bestaudio/best[height<=1080]/bestvideo+bestaudio/best"
timeout 15 sudo warp-cli --accept-tos registration new >/dev/null 2>&1
timeout 15 sudo warp-cli --accept-tos connect >/dev/null 2>&1
for i in 1 2 3 4 5 6 7 8 9 10; do sleep 2; trace6 | grep -q 'warp=on' && break; done
echo "RUN=${{ matrix.run }} INIT6: $(trace6)"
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
  start=$(date +%s)
  timeout 150 yt-dlp -6 -v --newline --js-runtimes deno --extractor-args "youtube:player_client=mweb" -f "$FMT" --merge-output-format mp4 --no-playlist --no-mtime -o "/tmp/dl.%(ext)s" "$URL" > /tmp/yt.log 2>&1
  rc=$?
  end=$(date +%s)
  sz=$(stat -c%s /tmp/dl.* 2>/dev/null | sort -n | tail -1)
  echo "   rc=$rc secs=$((end-start)) size=${sz:-0}"
  grep -aE "Downloading [0-9]+ format|playability status|ERROR|HTTP Error|Merger|Destination" /tmp/yt.log | tail -4 | cut -c1-190
  if [ "$rc" = "0" ]; then
    echo "SUCCESS run=${{ matrix.run }} attempt=$attempt size=$sz"
    ffprobe -v error -select_streams v:0 -show_entries stream=height,codec_name -of csv=p=0 /tmp/dl.mp4 2>/dev/null
    ls -lh /tmp/dl.*
    break
  fi
done
echo "----- FORMATS (mweb, last attempt ip)"
timeout 60 yt-dlp -6 --js-runtimes deno --extractor-args "youtube:player_client=mweb" -F "$URL" 2>&1 | grep -aE "^[0-9]+ |^ID |audio only|video only|video, audio" | tail -25 | cut -c1-160
exit 0
