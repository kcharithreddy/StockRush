#!/usr/bin/env bash
# Makes sure demo buyers buyer1 … buyerN exist in the local Keycloak, each with the buyer role and the
# password DEMO_USER_PASSWORD from .env. The realm file only creates buyer1 and buyer2.
#   scripts/add-buyers.sh        # buyer1 … buyer10
#   scripts/add-buyers.sh 25     # buyer1 … buyer25
# Safe to run again: existing users are kept, and their password is reset to DEMO_USER_PASSWORD.
# Needs the stack running, and KEYCLOAK_ADMIN_PASSWORD and DEMO_USER_PASSWORD in .env.
set -euo pipefail

count="${1:-10}"
if ! [[ "$count" =~ ^[0-9]+$ ]] || [ "$count" -lt 1 ] || [ "$count" -gt 1000 ]; then
  echo "usage: scripts/add-buyers.sh [COUNT]   (1 to 1000, default 10)" >&2
  exit 2
fi

root="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$root"
env_value() { grep -E "^$1=" .env | cut -d= -f2-; }
KC_ADMIN_PASSWORD="${KEYCLOAK_ADMIN_PASSWORD:-$(env_value KEYCLOAK_ADMIN_PASSWORD)}"
DEMO_PASSWORD="${DEMO_USER_PASSWORD:-$(env_value DEMO_USER_PASSWORD)}"
export KC_ADMIN_PASSWORD DEMO_PASSWORD

kcadm() {
  docker compose exec -T keycloak /opt/keycloak/bin/kcadm.sh "$@" --config /tmp/kcadm.config
}

# Passwords travel as environment variables (`-e NAME` copies them from this shell) and are expanded inside
# the container, so they never appear on this host's command line.
if ! out="$(docker compose exec -T -e KC_ADMIN_PASSWORD keycloak sh -c \
  'exec /opt/keycloak/bin/kcadm.sh config credentials --config /tmp/kcadm.config --server http://localhost:8080 --realm master --user admin --password "$KC_ADMIN_PASSWORD"' 2>&1)"; then
  echo "Could not log in to Keycloak as admin. Is the stack running, and is KEYCLOAK_ADMIN_PASSWORD in .env right?" >&2
  echo "$out" >&2
  exit 1
fi

for i in $(seq 1 "$count"); do
  user="buyer$i"
  id="$(kcadm get users -r stockrush -q username="$user" -q exact=true --fields id --format csv --noquotes | tr -d '\r')"
  if [ -z "$id" ]; then
    out="$(kcadm create users -r stockrush -s username="$user" -s enabled=true -s firstName=Buyer -s lastName="$i" \
      -s email="$user@example.com" -s emailVerified=true 2>&1)" || { echo "$user: $out" >&2; exit 1; }
    state=created
  else
    state=exists
  fi
  docker compose exec -T -e DEMO_PASSWORD -e USERNAME="$user" keycloak sh -c \
    'exec /opt/keycloak/bin/kcadm.sh set-password --config /tmp/kcadm.config -r stockrush --username "$USERNAME" --new-password "$DEMO_PASSWORD"'
  kcadm add-roles -r stockrush --uusername "$user" --rolename buyer
  echo "$user: $state, buyer role, password from DEMO_USER_PASSWORD"
done
