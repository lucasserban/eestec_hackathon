FROM python:3.12-slim

ENV PYTHONUNBUFFERED=1 \
    PYTHONDONTWRITEBYTECODE=1

# Standard library only — no third-party dependencies to install.
WORKDIR /app
COPY simulator.py /app/simulator.py
RUN useradd --system --uid 10002 --no-create-home simulator
USER 10002

EXPOSE 8090
HEALTHCHECK --interval=15s --timeout=3s --retries=5 \
  CMD python -c "import urllib.request,sys; sys.exit(0 if urllib.request.urlopen('http://127.0.0.1:8090/healthz', timeout=2).status == 200 else 1)"
CMD ["python", "/app/simulator.py"]
