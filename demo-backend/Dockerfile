# SmartLB-AI demo college server (standard library only). Used by the "demo" profile in docker-compose.yml.
FROM python:3.12-alpine
WORKDIR /app
COPY server.py .
USER nobody
ENTRYPOINT ["python", "-u", "server.py", "--host", "0.0.0.0"]
