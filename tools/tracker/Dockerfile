FROM python:3.11-slim

WORKDIR /app

COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt

COPY api.py store.py task_rules.py migrate.py server.py task_title.py incidents.py incident_api.py \
     import_vendor_promotion_log.py ./
COPY vendor_promotion_log_seed ./vendor_promotion_log_seed

RUN mkdir -p /data

ENV AR_TRACKER_DATA_DIR=/data
ENV AR_TRACKER_PORT=8030

EXPOSE 8030

HEALTHCHECK --interval=30s --timeout=5s --start-period=15s --retries=3 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://localhost:8030/api/health', timeout=3)" || exit 1

ENTRYPOINT ["python", "server.py"]
