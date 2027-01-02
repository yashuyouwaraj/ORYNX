FROM python:3.12-slim

RUN groupadd -g 10001 sandbox \
    && useradd -u 10001 -g 10001 -m -d /home/sandbox -s /usr/sbin/nologin sandbox \
    && mkdir -p /app /tmp/work \
    && chown -R 10001:10001 /tmp/work

WORKDIR /app
COPY --chown=root:root runner.py /app/runner.py
RUN chmod 0555 /app/runner.py

ENV PYTHONDONTWRITEBYTECODE=1 \
    PYTHONUNBUFFERED=1 \
    PYTHONNOUSERSITE=1 \
    HOME=/tmp/work

USER 10001:10001
ENTRYPOINT ["python3", "-I", "/app/runner.py"]
