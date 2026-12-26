FROM node:22-alpine AS web-build
WORKDIR /web
COPY web/package*.json ./
RUN npm ci
COPY web/ ./
RUN npm run build

FROM python:3.12-slim
ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1
WORKDIR /app
COPY backend/ /app/
COPY deploy/entrypoint.sh /usr/local/bin/sms-relay-entrypoint
COPY --from=web-build /web/dist /app/app/static
RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg \
    && rm -rf /var/lib/apt/lists/* \
    && pip install --no-cache-dir . sherpa-onnx \
    && mkdir -p /data/voice-models \
    && addgroup --system relay \
    && adduser --system --ingroup relay relay \
    && chmod 0555 /usr/local/bin/sms-relay-entrypoint \
    && chown -R relay:relay /app /data/voice-models
USER relay
EXPOSE 39200
ENTRYPOINT ["/usr/local/bin/sms-relay-entrypoint"]
