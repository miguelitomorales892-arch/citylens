# Use the same Python base as the original phase-one images.
FROM python:3.12-slim@sha256:d348349087e79cfc52b4a3eda389c62ff9cee8f71f01cafb9e0f4e3e7eb70c14 AS python
WORKDIR /app
ENV PYTHONDONTWRITEBYTECODE=1 PYTHONUNBUFFERED=1

FROM python AS build
RUN python -m pip install --disable-pip-version-check --no-cache-dir --only-binary=:all: --no-deps --target /tools uv==0.12.19
ENV UV_PROJECT_ENVIRONMENT=/opt/venv UV_PYTHON_DOWNLOADS=never UV_NO_CACHE=1
COPY pyproject.toml uv.lock ./
RUN /tools/bin/uv sync --locked --no-default-groups --no-build \
    && /tools/bin/uv pip check --python /opt/venv/bin/python

FROM build AS test-deps
RUN /tools/bin/uv sync --locked --no-default-groups --group test --no-build \
    && /tools/bin/uv pip check --python /opt/venv/bin/python

FROM python AS base
ENV PATH="/opt/venv/bin:${PATH}"
COPY pyproject.toml uv.lock ./
COPY app/ ./app/
RUN install -d -o 10001 -g 10001 -m 0700 /var/lib/citylens-notes
USER 10001:10001

FROM base AS test
COPY --from=test-deps /opt/venv /opt/venv
COPY tests/contract/ ./tests/contract/
COPY tests/cases/ ./tests/cases/
COPY tests/model/ ./tests/model/
COPY tests/performance/probe.py ./tests/performance/
ENV PYTEST_ADDOPTS="-p no:cacheprovider"
CMD ["python", "-B", "-m", "pytest", "-q", "tests/contract", "tests/model"]

FROM base AS runtime
COPY --from=build /opt/venv /opt/venv
EXPOSE 8000
HEALTHCHECK --interval=5s --timeout=2s --start-period=5s --retries=5 \
    CMD ["python", "-c", "from http.client import HTTPConnection; c=HTTPConnection('127.0.0.1', 8000, timeout=1); c.request('GET','/health'); raise SystemExit(c.getresponse().status != 200)"]
CMD ["python", "-m", "uvicorn", "app.main:app", "--host", "0.0.0.0", "--port", "8000", "--no-access-log", "--no-proxy-headers"]
