#!/bin/sh
# Renders /etc/nginx/nginx.conf from the baked-in template.
#   DNS_RESOLVER : defaults to the first nameserver in /etc/resolv.conf, i.e.
#                  Docker's embedded DNS under Compose and kube-dns in Kubernetes.
#   API_HOST     : name of the API service (use the FQDN in Kubernetes: nginx's
#                  resolver does not apply search domains).
set -eu

RESOLVER="${DNS_RESOLVER:-$(awk '/^nameserver/ { print $2; exit }' /etc/resolv.conf)}"
RESOLVER="${RESOLVER:-127.0.0.11}"
API="${API_HOST:-filegrid-api}"

sed -e "s|__DNS_RESOLVER__|$RESOLVER|" -e "s|__API_HOST__|$API|" \
  /etc/nginx/nginx.conf.tmpl > /etc/nginx/nginx.conf
echo "[filegrid] nginx.conf rendered (resolver=$RESOLVER api=$API)"
