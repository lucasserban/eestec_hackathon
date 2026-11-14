FROM nginx:1.28-alpine

# openssl is used once, at first start, to mint a local CA + server certificate.
RUN apk add --no-cache openssl

COPY nginx.conf /etc/nginx/nginx.conf
# Rendered by the official image's envsubst step into /etc/nginx/conf.d/
COPY templates/ /etc/nginx/templates/
COPY 15-filegrid-certs.sh /docker-entrypoint.d/15-filegrid-certs.sh
RUN chmod +x /docker-entrypoint.d/15-filegrid-certs.sh && rm -f /etc/nginx/conf.d/default.conf

EXPOSE 80 443
