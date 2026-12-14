#!/usr/bin/env bash
# qWDTT server installer: released Linux x86-64 binary and systemd unit.
# Usage: sudo bash install.sh
set -euo pipefail

REPO="konchul/proxy-turn-vk-android"
FALLBACK_TAG="v1.5.3"
BIN=/usr/local/bin/wdtt-server
CFG=/etc/wdtt
ASSET=wdtt-server-linux-amd64

[ "$(id -u)" -eq 0 ] || { echo "run as root" >&2; exit 1; }
arch="$(uname -m)"
[ "$arch" = "x86_64" ] || [ "$arch" = "amd64" ] || { echo "unsupported arch: $arch (need x86_64)" >&2; exit 1; }
[ -c /dev/net/tun ] || { echo "/dev/net/tun is missing" >&2; exit 1; }
for cmd in curl openssl ip iptables systemctl; do
  command -v "$cmd" >/dev/null 2>&1 || { echo "missing required command: $cmd" >&2; exit 1; }
done

fetch() {
  local url="$1" out="$2" max="$3" attempt code
  for attempt in 1 2 3; do
    code="000"
    if code=$(curl -fsSL --connect-timeout 10 --max-time "$max" --write-out '%{http_code}' "$url" -o "$out" 2>/dev/null); then
      return 0
    fi
    [ "$code" = "404" ] && return 4
    sleep 1
  done
  return 1
}

download=$(mktemp)
sums=$(mktemp)
trap 'rm -f -- "$download" "$sums"' EXIT

echo "Downloading $ASSET from the latest release..."
base="https://github.com/$REPO/releases/latest/download"
rc=0
fetch "$base/$ASSET" "$download" 45 || rc=$?
if [ "$rc" -eq 4 ]; then
  echo "Latest release has no server binary. Downloading from $FALLBACK_TAG..."
  base="https://github.com/$REPO/releases/download/$FALLBACK_TAG"
  fetch "$base/$ASSET" "$download" 45
elif [ "$rc" -ne 0 ]; then
  echo "Failed to download $ASSET" >&2
  exit 1
fi
[ -s "$download" ] || { echo "downloaded binary is empty" >&2; exit 1; }

if command -v sha256sum >/dev/null 2>&1 && fetch "$base/SHA256SUMS.txt" "$sums" 12; then
  expected="$(grep -E "^[0-9a-f]{64}[[:space:]]+(\./)?$ASSET\$" "$sums" | awk '{print $1}' | head -n1 || true)"
  if [ -n "$expected" ]; then
    actual="$(sha256sum "$download" | awk '{print $1}')"
    [ "$actual" = "$expected" ] || { echo "checksum mismatch for $ASSET: $actual != $expected" >&2; exit 1; }
    echo "SHA-256 verified."
  fi
fi

install -m 0755 "$download" "$BIN"
mkdir -p "$CFG"
chmod 700 "$CFG"
[ -f "$CFG/main.password" ] || { openssl rand -hex 12 > "$CFG/main.password"; chmod 600 "$CFG/main.password"; }
[ -f "$CFG/admin.token" ] || { openssl rand -hex 32 > "$CFG/admin.token"; chmod 600 "$CFG/admin.token"; }
[ -s "$CFG/admin.key" ] && [ -s "$CFG/admin.crt" ] || {
  openssl req -x509 -newkey rsa:2048 -sha256 -nodes -days 3650 \
    -keyout "$CFG/admin.key" -out "$CFG/admin.crt" \
    -subj "/CN=qwdtt-admin" >/dev/null 2>&1
  chmod 600 "$CFG/admin.key" "$CFG/admin.crt"
}

mkdir -p /etc/sysctl.d
printf 'net.ipv4.ip_forward = 1\n' > /etc/sysctl.d/99-wdtt.conf
sysctl -q -p /etc/sysctl.d/99-wdtt.conf >/dev/null 2>&1 || echo 1 > /proc/sys/net/ipv4/ip_forward

cat > /etc/systemd/system/wdtt.service <<UNIT
[Unit]
Description=qWDTT VPN Server
After=network-online.target
Wants=network-online.target

[Service]
ExecStartPre=-/bin/sh -c "ip link del wdtt0 2>/dev/null; ip link del wdttraw0 2>/dev/null; true"
ExecStart=$BIN -listen 0.0.0.0:56000 -wg-port 56001 -config-dir $CFG -password-file $CFG/main.password -dns 8.8.8.8,1.1.1.1 -admin-listen 0.0.0.0:56002 -admin-token-file $CFG/admin.token -admin-cert $CFG/admin.crt -admin-key $CFG/admin.key -listen-direct 0.0.0.0:56002 -listen-raw 0.0.0.0:56003 -listen-raw-aes 0.0.0.0:46000 -raw-mtu 1320
ExecStartPost=-/bin/sh -c "for rule in 'udp 56000' 'tcp 56000' 'tcp 56002' 'udp 56002' 'udp 56003' 'udp 46000'; do proto=\${rule%% *}; port=\${rule##* }; iptables -C INPUT -p \$proto --dport \$port -j ACCEPT 2>/dev/null || iptables -I INPUT -p \$proto --dport \$port -j ACCEPT; done; iptables -C INPUT -i lo -p udp --dport 56001 -j ACCEPT 2>/dev/null || iptables -I INPUT -i lo -p udp --dport 56001 -j ACCEPT; iptables -C INPUT ! -i lo -p udp --dport 56001 -j DROP 2>/dev/null || iptables -I INPUT ! -i lo -p udp --dport 56001 -j DROP; exit 0"
Restart=always
RestartSec=5
LimitNOFILE=1048576

[Install]
WantedBy=multi-user.target
UNIT

systemctl daemon-reload
systemctl enable wdtt >/dev/null 2>&1
systemctl restart wdtt
sleep 1
systemctl is-active --quiet wdtt || { journalctl -u wdtt -n 20 --no-pager >&2; exit 1; }

echo "qWDTT server installed and running. Password:"
cat "$CFG/main.password"
