#!/usr/bin/env bash
# Installs one personal map assistant on Debian/Ubuntu. Argument is the public IPv4 or DNS name.
set -euo pipefail
umask 077
[[ $EUID == 0 && ( $# == 1 || $# == 2 ) ]] || { echo "Usage: sudo ./install.sh PUBLIC_HOST [PORT]" >&2; exit 2; }
exec 9>/run/lock/organicmaps-assistant-install.lock
flock -n 9 || { echo "Another gateway installation is running" >&2; exit 1; }
host=$1
[[ $host =~ ^[A-Za-z0-9][A-Za-z0-9.-]{0,252}$ ]] || { echo "Invalid hostname"; exit 2; }
src=$(cd "$(dirname "$0")" && pwd)
app=/opt/organicmaps-assistant
etc=/etc/organicmaps-assistant
state=/var/lib/organicmaps-assistant
port=${2-8443}
if [[ $# == 1 && -f "$etc/listener.env" ]]; then
  port=$(sed -n 's/^MAP_PORT=//p' "$etc/listener.env")
fi
[[ $port =~ ^[1-9][0-9]{0,4}$ ]] && (( port <= 65535 )) || { echo 'Invalid TCP port' >&2; exit 2; }
deps=(ca-certificates curl openssl python3 python3-aiohttp python3-psycopg2 python3-boto3)
if ! command -v curl >/dev/null || ! command -v openssl >/dev/null || ! /usr/bin/python3 -c 'import aiohttp, psycopg2, boto3' >/dev/null 2>&1; then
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
if [[ ! -e "$etc/admin.env" ]]; then
  printf 'MAP_LIBRARY_ADMIN_TOKEN=%s\n' "$(openssl rand -hex 32)" > "$tmp/admin.env"
  install -m 600 "$tmp/admin.env" "$etc/admin.env"
fi
if [[ ! -e "$etc/tls.crt" ]]; then
  san="DNS:$host"
  [[ $host =~ ^[0-9.]+$ ]] && san="IP:$host"
  openssl req -x509 -newkey rsa:3072 -sha256 -nodes -days 365 -subj "/CN=$host" -addext "subjectAltName=$san" \
    -keyout "$tmp/tls.key" -out "$tmp/tls.crt" 2>/dev/null
  install -m 640 -g om-map-agent "$tmp/tls.key" "$etc/tls.key"
  install -m 644 "$tmp/tls.crt" "$etc/tls.crt"
fi
# Test both new stores while the previous gateway can still serve phones.
config="$etc/library.json"
if [[ ! -f $config ]]; then
  /usr/bin/python3 "$src/library_admin.py" configure --config "$tmp/library.json"
  install -m 640 -o root -g om-map-agent "$tmp/library.json" "$config"
fi
if [[ $(/usr/bin/python3 "$src/library_admin.py" db-type --config "$config") == local ]]; then
  if ! command -v pg_lsclusters >/dev/null || [[ -z $(pg_lsclusters --no-header) ]]; then
    apt-get update -qq
    DEBIAN_FRONTEND=noninteractive apt-get install -y postgresql
  fi
  systemctl start postgresql
  pg=(runuser -u postgres --)
  major=$("${pg[@]}" psql -XAt -d postgres -c "select current_setting('server_version_num')::int / 10000")
  if [[ ! -f /usr/share/postgresql/$major/extension/postgis.control || ! -f /usr/share/postgresql/$major/extension/pg_trgm.control ]]; then
    apt-get update -qq
    DEBIAN_FRONTEND=noninteractive apt-get install -y "postgresql-$major-postgis-3" postgresql-contrib
  fi
  if [[ -z $("${pg[@]}" psql -XAt -d postgres -c "SELECT 1 FROM pg_roles WHERE rolname='om-map-agent'") ]]; then
    "${pg[@]}" createuser -- om-map-agent
  fi
  if [[ -z $("${pg[@]}" psql -XAt -d postgres -c "SELECT 1 FROM pg_database WHERE datname='organicmaps_tracks'") ]]; then
    "${pg[@]}" createdb -O om-map-agent organicmaps_tracks
  fi
  "${pg[@]}" psql -X -v ON_ERROR_STOP=1 -d organicmaps_tracks \
    -c 'CREATE EXTENSION IF NOT EXISTS postgis' -c 'CREATE EXTENSION IF NOT EXISTS pg_trgm'
fi

# Source bundles are often unpacked under /root. Stage readable code for the service user.
stage=$(mktemp -d "$app/.prepare-XXXXXXXX")
chmod 755 "$stage"
install -m 644 "$src/library_admin.py" "$src/track_catalog.py" "$src/track_library.py" "$stage/"
old_stopped=false
cleanup() {
  if [[ $old_stopped == true ]]; then systemctl start organicmaps-assistant.service || true; fi
  rm -rf "$tmp" "$stage"
}
trap cleanup EXIT
admin=(runuser -u om-map-agent -- /usr/bin/python3 "$stage/library_admin.py")
"${admin[@]}" prepare --config "$config"
if [[ -f "$state/track-library.sqlite" ]]; then
  if systemctl is-active --quiet organicmaps-assistant.service; then
    systemctl stop organicmaps-assistant.service
    old_stopped=true
  fi
  "${admin[@]}" migrate --config "$config" --legacy "$state/track-library.sqlite"
fi
install -d -m 755 "$app/console"
install -m 644 "$src/console/"{index.html,console.css,console.js} "$app/console/"
install -m 644 "$src/track_console.py" "$src/server.py" "$src/outdoors.py" "$src/track_library.py" "$src/track_catalog.py" "$src/library_admin.py" "$src/models.json" "$app/"
schema="$src/map_agent_tools.json"
[[ -r $schema ]] || schema="$src/../../android/app/src/main/res/raw/map_agent_tools.json"
install -m 644 "$schema" "$app/map_agent_tools.json"
printf 'MAP_PORT=%s\n' "$port" > "$tmp/listener.env"
install -m 600 "$tmp/listener.env" "$etc/listener.env"
install -m 644 "$src/organicmaps-assistant.service" /etc/systemd/system/organicmaps-assistant.service
systemctl daemon-reload
systemctl enable organicmaps-assistant.service
systemctl restart organicmaps-assistant.service
old_stopped=false
for attempt in {1..10}; do
  status=$(curl --noproxy '*' --cacert "$etc/tls.crt" --connect-to "$host:$port:127.0.0.1:$port" -sS -o /dev/null \
    -w '%{http_code}' --max-time 2 -d '' "https://$host:$port/v1/map/poll" 2>"$tmp/probe-error" || true)
  [[ $status == 401 ]] && break
  sleep 1
done
if [[ $status == 401 ]]; then
  status=$(curl --noproxy '*' --cacert "$etc/tls.crt" --connect-to "$host:$port:127.0.0.1:$port" -sS -o /dev/null \
    -w '%{http_code}' --max-time 3 -d '{}' "https://$host:$port/v1/weather/forecast" 2>"$tmp/probe-error" || true)
fi
if [[ $status != 401 ]]; then
  echo "Local HTTPS check on TCP $port returned ${status:-000} (expected 401)." >&2
  cat "$tmp/probe-error" >&2
  journalctl -u organicmaps-assistant.service -b -n 8 --no-pager -o cat >&2 || true
  exit 1
fi
# Exercise the actual authenticated catalogue endpoint without placing the phone token in argv.
status=$(sed -n 's/^MAP_GATEWAY_TOKEN=\(.*\)$/header = "Authorization: Bearer \1"/p' "$etc/service.env" |
  curl --config - --noproxy '*' --cacert "$etc/tls.crt" --connect-to "$host:$port:127.0.0.1:$port" \
    --max-time 10 -sS -o /dev/null -w '%{http_code}' "https://$host:$port/v1/library/tracks")
[[ $status == 200 ]] || { echo "Private track library returned HTTP $status" >&2; exit 1; }
admin_status=$(sed -n 's/^MAP_LIBRARY_ADMIN_TOKEN=\(.*\)$/header = "Authorization: Bearer \1"/p' "$etc/admin.env" |
  curl --config - --noproxy '*' --cacert "$etc/tls.crt" --connect-to "$host:$port:127.0.0.1:$port" \
    --max-time 10 -sS -o /dev/null -w '%{http_code}' "https://$host:$port/admin/tracks/api/tracks")
[[ $admin_status == 200 ]] || { echo "Track administration returned HTTP $admin_status" >&2; exit 1; }
pin=$(openssl x509 -in "$etc/tls.crt" -outform der | openssl dgst -sha256 -binary | od -An -tx1 | tr -d ' \n')
printf 'https://%s:%s#sha256=%s\n' "$host" "$port" "$pin" > "$tmp/phone-connection"
sed -n 's/^MAP_GATEWAY_TOKEN=//p' "$etc/service.env" >> "$tmp/phone-connection"
install -m 600 "$tmp/phone-connection" "$etc/phone-connection"
echo "Ready. Phone HTTPS address and token: $etc/phone-connection (root only). Incoming TCP $port is required."
echo "Track administration: https://$host:$port/admin/tracks (separate credential in $etc/admin.env)."
