#!/bin/sh
# Generates a local Certificate Authority and a server certificate signed by it
# the first time the gateway starts. Stored in the shared "certs" volume so the
# simulator can verify the gateway (it trusts ca.crt) and users can import
# ca.crt into their browser. Nothing is committed to the repository.
set -eu

CERT_DIR=/etc/nginx/certs
CN="${TLS_CN:-localhost}"

if [ -s "$CERT_DIR/server.crt" ] && [ -s "$CERT_DIR/server.key" ] && [ -s "$CERT_DIR/ca.crt" ]; then
  echo "[filegrid] TLS certificate already present"
  exit 0
fi

echo "[filegrid] generating local CA and TLS certificate for CN=$CN"
mkdir -p "$CERT_DIR"
cd "$CERT_DIR"
umask 077

openssl req -x509 -newkey rsa:3072 -sha256 -days 825 -nodes \
  -keyout ca.key -out ca.crt \
  -subj "/O=FileGrid PPC/CN=FileGrid PPC Local CA" \
  -addext "basicConstraints=critical,CA:TRUE" \
  -addext "keyUsage=critical,keyCertSign,cRLSign" \
  -addext "subjectKeyIdentifier=hash" 2>/dev/null

openssl req -newkey rsa:2048 -sha256 -nodes \
  -keyout server.key -out server.csr \
  -subj "/O=FileGrid PPC/CN=$CN" 2>/dev/null

cat > server.ext <<EOF
basicConstraints=critical,CA:FALSE
keyUsage=critical,digitalSignature,keyEncipherment
extendedKeyUsage=serverAuth
subjectAltName=DNS:$CN,DNS:localhost,DNS:gateway,IP:127.0.0.1
subjectKeyIdentifier=hash
authorityKeyIdentifier=keyid,issuer
EOF

openssl x509 -req -in server.csr -CA ca.crt -CAkey ca.key -CAcreateserial \
  -out server.crt -days 825 -sha256 -extfile server.ext 2>/dev/null

# The CA private key is not needed after signing: delete it so a leaked volume
# cannot be used to mint further certificates.
rm -f server.csr server.ext ca.srl ca.key
chmod 644 ca.crt server.crt
chmod 600 server.key
echo "[filegrid] TLS certificate ready"
