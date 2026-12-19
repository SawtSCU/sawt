# syntax=docker/dockerfile:1
# Build from the repo root (the worker depends on tools/esl-model):
#   docker build -f apps/model-worker/Dockerfile .
FROM python:3.14-slim

COPY --from=ghcr.io/astral-sh/uv:0.13 /uv /bin/uv
ENV UV_COMPILE_BYTECODE=1 \
    UV_LINK_MODE=copy \
    PYTHONUNBUFFERED=1

WORKDIR /repo
COPY tools/esl-model tools/esl-model
COPY contracts/esl contracts/esl

# Dependencies first, so code edits do not reinstall them
WORKDIR /repo/apps/model-worker
COPY apps/model-worker/pyproject.toml apps/model-worker/uv.lock ./
RUN uv sync --locked --no-dev --no-install-project

COPY apps/model-worker/ ./
RUN uv sync --locked --no-dev \
    && useradd --system --uid 10001 sawt

USER sawt
ENV PATH="/repo/apps/model-worker/.venv/bin:$PATH" \
    WORKER_PORT=8000
EXPOSE 8000
HEALTHCHECK --interval=10s --timeout=3s --start-period=20s --retries=5 \
    CMD ["python", "-c", "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/healthz', timeout=2)"]
CMD ["python", "-m", "model_worker"]
