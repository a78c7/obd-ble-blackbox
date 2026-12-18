FROM python:3.12-slim

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    OBD_BIND_HOST=0.0.0.0 \
    OBD_BIND_PORT=8791 \
    OBD_DATA_DIR=/data

WORKDIR /app
COPY server/server.py /app/server.py
COPY viewer/index.html /app/viewer.html

RUN useradd --system --uid 10001 --create-home obduser \
    && mkdir -p /data \
    && chown -R obduser:obduser /app /data

USER obduser
VOLUME ["/data"]
EXPOSE 8791

CMD ["python3", "/app/server.py"]
