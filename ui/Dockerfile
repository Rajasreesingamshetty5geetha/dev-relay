# syntax=docker/dockerfile:1.7

FROM node:22-alpine AS build
WORKDIR /app
COPY package.json package-lock.json ./
RUN --mount=type=cache,target=/root/.npm npm ci --no-audit --no-fund
COPY . .
RUN npm run build

FROM nginxinc/nginx-unprivileged:1.27-alpine

COPY <<'EOF' /etc/nginx/conf.d/default.conf
server {
    listen 8080;
    server_name _;
    root /usr/share/nginx/html;
    index index.html;
    server_tokens off;

    location = /healthz {
        access_log off;
        default_type text/plain;
        return 200 "ok\n";
    }

    location = /config.js {
        add_header Cache-Control "no-store";
        try_files $uri =404;
    }

    location /assets/ {
        add_header Cache-Control "public, max-age=31536000, immutable";
        try_files $uri =404;
    }

    location / {
        add_header Cache-Control "no-cache";
        try_files $uri $uri/ /index.html;
    }
}
EOF

# Writes /config.js from the environment on every start, so one image fits any deployment.
# An unset variable falls back to the local-dev default; an empty one means "same origin".
COPY --chmod=0755 <<'EOF' /docker-entrypoint.d/40-devrelay-config.sh
#!/bin/sh
set -eu
esc() { printf '%s' "$1" | sed -e 's/\\/\\\\/g' -e 's/"/\\"/g'; }
cat > /usr/share/nginx/html/config.js <<CONFIG
window.__DEVRELAY_CONFIG__ = {
  apiUrl: "$(esc "${DEVRELAY_API_URL-http://localhost:8098}")",
  apiKey: "$(esc "${DEVRELAY_API_KEY-dev-key-123}")",
  mockUrl: "$(esc "${DEVRELAY_MOCK_URL-http://localhost:8099}")",
  engineMockUrl: "$(esc "${DEVRELAY_ENGINE_MOCK_URL-http://localhost:8099}")"
};
CONFIG
EOF

COPY --from=build --chown=101:101 /app/dist /usr/share/nginx/html
EXPOSE 8080
HEALTHCHECK --interval=10s --timeout=3s --start-period=5s --retries=3 \
  CMD wget -qO- http://127.0.0.1:8080/healthz > /dev/null || exit 1
