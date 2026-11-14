FROM nginx:1.28-alpine

# openssl is used once, at first start, to mint a local CA + server certificate.
RUN apk add --no-cache openssl

COPY nginx.conf /etc/nginx/nginx.conf.tmpl
ENV API_HOST=filegrid-api UI_HOST=filegrid-ui GRAFANA_HOST=grafana
# Rendered by the official image's envsubst step into /etc/nginx/conf.d/
COPY templates/ /etc/nginx/templates/
COPY 12-filegrid-render-nginx.sh /docker-entrypoint.d/12-filegrid-render-nginx.sh
COPY 15-filegrid-certs.sh /docker-entrypoint.d/15-filegrid-certs.sh
RUN chmod +x /docker-entrypoint.d/12-filegrid-render-nginx.sh /docker-entrypoint.d/15-filegrid-certs.sh && rm -f /etc/nginx/conf.d/default.conf

EXPOSE 80 443
