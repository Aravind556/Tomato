#!/usr/bin/env bash
# First start and every update on a fresh Ubuntu server: sudo deploy/setup.sh
# Installs Docker, creates deploy/.env once (random secrets, never overwritten; the admin login is the public demo login of the README), then builds and starts everything.
set -euo pipefail
cd "$(dirname "$0")"
[ "$(id -u)" = 0 ] || { echo "Run with sudo" >&2; exit 1; }

if ! swapon --show | grep -q .; then # building the app needs memory a small server may not have
  fallocate -l 2G /swapfile && chmod 600 /swapfile && mkswap -q /swapfile && swapon /swapfile
  echo '/swapfile none swap sw 0 0' >> /etc/fstab
fi

if ! docker compose version >/dev/null 2>&1; then
  apt-get update -q
  apt-get install -yq docker.io docker-compose-v2 docker-buildx
  systemctl enable --now docker
fi

if [ ! -f .env ]; then
  if [ -z "${SITE_ADDRESS:-}" ]; then # <ip-with-dashes>.sslip.io points at the IP, which is enough for HTTPS
    token=$(curl -sf -X PUT http://169.254.169.254/latest/api/token -H 'X-aws-ec2-metadata-token-ttl-seconds: 60')
    ip=$(curl -sf -H "X-aws-ec2-metadata-token: $token" http://169.254.169.254/latest/meta-data/public-ipv4)
    SITE_ADDRESS="${ip//./-}.sslip.io"
  fi
  if [ -z "${GROQ_API+set}" ]; then
    read -rsp "Groq API key (Enter for none): " GROQ_API; echo
  fi
  umask 077
  cat > .env <<ENV
SITE_ADDRESS=$SITE_ADDRESS
DB_PASSWORD=$(openssl rand -hex 24)
JWT_SECRET=$(openssl rand -hex 32)
ADMIN_EMAIL=admin@tomato.local
ADMIN_PASSWORD=tomato-demo-admin
PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test
GROQ_API=$GROQ_API
ENV
fi

docker compose up -d --build --remove-orphans
site=$(sed -n 's/^SITE_ADDRESS=//p' .env)
for _ in $(seq 60); do
  if curl -sf -m 5 "https://$site/actuator/health" >/dev/null; then
    echo "Live: https://$site/docs"
    exit 0
  fi
  sleep 3
done
echo "Not reachable yet. Look at: docker compose -f $PWD/docker-compose.yml logs --tail 50" >&2
exit 1
