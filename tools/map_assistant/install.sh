#!/usr/bin/env bash
# Installs one personal map assistant on Debian/Ubuntu. Argument is the public IPv4 or DNS name.
set -euo pipefail
umask 077
[[ $EUID == 0 && $# == 1 ]] || { echo "Usage: sudo ./install.sh PUBLIC_HOST" >&2; exit 2; }
host=$1
[[ $host =~ ^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$ ]] || { echo "Invalid hostname"; exit 2; }
src=$(cd "$(dirname "$0")" && pwd)
app=/opt/organicmaps-assistant
etc=/etc/organicmaps-assistant
state=/var/lib/organicmaps-assistant
deps=(ca-certificates curl openssl python3 python3-aiohttp)
if ! command -v curl >/dev/null || ! command -v openssl >/dev/null || ! python3 -c 'import aiohttp' >/dev/null 2>&1; then
  apt-get update -qq
  DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends "${deps[@]}"
fi
getent passwd om-map-agent >/dev/null || useradd --system --home-dir "$state" --shell /usr/sbin/nologin om-map-agent
install -d -m 755 "$app"
install -d -m 750 -o root -g om-map-agent "$etc"
install -d -m 700 -o om-map-agent -g om-map-agent "$state"
tmp=$(mktemp -d)
trap 'rm -rf "$tmp"' EXIT
version=0.172.0-alpha.2
case "$(uname -m)" in
  x86_64) arch=x64; triplet=x86_64-unknown-linux-musl; sum='0egaEUVD25XPkHP2DdeHtL7iXxjQIHmiT3SbY0SlhUgac77ydX2N+75L08F0DGGzRhWXdn457uHYlZxvSSkupw==' ;;
  aarch64|arm64) arch=arm64; triplet=aarch64-unknown-linux-musl; sum='pwEqwRt7o5Qy2/yJKbuxAar/3KM93GuAu58gDuxxTM8/imqV4WQR3t6zYW6KNlQSJ3NJCET5ascNuthB57TnFw==' ;;
  *) echo "Unsupported CPU"; exit 2 ;;
esac
if [[ ! -x "$app/codex" || $("$app/codex" --version) != "codex-cli $version" ]]; then
  curl -fSsL --retry 3 "https://registry.npmjs.org/@openai/codex/-/codex-$version-linux-$arch.tgz" -o "$tmp/codex.tgz"
  [[ $(openssl dgst -sha512 -binary "$tmp/codex.tgz" | openssl base64 -A) == "$sum" ]] || { echo 'Codex checksum mismatch'; exit 1; }
  item=$(tar -tzf "$tmp/codex.tgz" | awk -v tgt="/$triplet/" 'index($0,tgt) && /\/codex\/codex$|\/bin\/codex$/ {print}')
  [[ -n $item && $item != *$'\n'* ]] || { echo 'Codex executable missing'; exit 1; }
  tar -xzOf "$tmp/codex.tgz" "$item" > "$tmp/codex"
  install -m 755 "$tmp/codex" "$app/codex.new"
  mv "$app/codex.new" "$app/codex"
fi
install -m 644 "$src/server.py" "$src/models.json" "$app/"
schema="$src/map_agent_tools.json"
[[ -r $schema ]] || schema="$src/../../android/app/src/main/res/raw/map_agent_tools.json"
install -m 644 "$schema" "$app/map_agent_tools.json"
if [[ ! -f "$etc/service.env" ]]; then
  if [[ -n ${MAP_KEY_FILE:-} ]]; then
    key=$(tr -d '\r\n' < "$MAP_KEY_FILE")
  else
    read -rsp 'DeepSeek API key: ' key </dev/tty
    echo >&2
  fi
  [[ $key =~ ^[a-zA-Z0-9._-]{12,}$ ]] || { echo 'Invalid DeepSeek API key'; exit 2; }
  token=$(openssl rand -hex 32)
  printf 'DEEPSEEK_API_KEY=%s\nMAP_GATEWAY_TOKEN=%s\n' "$key" "$token" > "$tmp/service.env"
  install -m 600 "$tmp/service.env" "$etc/service.env"
fi
if [[ ! -e "$etc/tls.crt" ]]; then
  san="DNS:$host"
  [[ $host =~ ^[0-9.]+$ ]] && san="IP:$host"
  openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 365 -subj "/CN=$host" -addext "subjectAltName=$san" \
    -keyout "$tmp/tls.key" -out "$tmp/tls.crt" 2>/dev/null
  install -m 640 -g om-map-agent "$tmp/tls.key" "$etc/tls.key"
  install -m 644 "$tmp/tls.crt" "$etc/tls.crt"
fi
install -m 644 "$src/organicmaps-assistant.service" /etc/systemd/system/organicmaps-assistant.service
systemctl daemon-reload
systemctl enable organicmaps-assistant.service
systemctl restart organicmaps-assistant.service
for attempt in {1..10}; do
  status=$(curl --noproxy '*' --cacert "$etc/tls.crt" --resolve "$host:8443:127.0.0.1" -so /dev/null -w '%{http_code}' \
    --max-time 2 -X POST "https://$host:8443/v1/map/poll" || true)
  [[ $status == 401 ]] && break
  sleep 1
done
[[ $status == 401 ]] || { echo 'Listener check failed; inspect systemctl status organicmaps-assistant'; exit 1; }
pin=$(openssl x509 -in "$etc/tls.crt" -outform der | openssl dgst -sha256 -binary | od -An -tx1 | tr -d ' \n')
printf 'https://%s:8443#sha256=%s\n' "$host" "$pin" > "$etc/phone-connection"
sed -n 's/^MAP_GATEWAY_TOKEN=//p' "$etc/service.env" >> "$etc/phone-connection"
chmod 600 "$etc/phone-connection"
echo "Ready. Phone HTTPS address and token: $etc/phone-connection (root only). Incoming TCP 8443 is required."
