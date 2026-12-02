# Базовый образ зафиксирован по digest: Debian 13 (trixie), Python 3.12.
FROM python:3.12-slim@sha256:78387bc3881b8273120a12ebe6c1ab22b018ccc2c9adf565ae1ac9b536e184ea

# Impress конвертирует слайды в PDF, Poppler растеризует страницы.
# Для совместимости с разметкой Office нужны шрифты с той же шириной символов.
RUN apt-get update \
    && DEBIAN_FRONTEND=noninteractive apt-get install -y --no-install-recommends \
        libreoffice-impress-nogui \
        "poppler-utils=25.03.*" \
        fonts-liberation fonts-crosextra-carlito fonts-crosextra-caladea \
        "fonts-dejavu-core=2.37-*" \
    && rm -rf /var/lib/apt/lists/*

RUN test "$(fc-match -f '%{family}' Arial)" = 'Liberation Sans' \
    && test "$(fc-match -f '%{family}' Calibri)" = 'Carlito' \
    && test "$(fc-match -f '%{family}' Cambria)" = 'Caladea'

WORKDIR /app
COPY deploy/converter/server.py deploy/converter/slide_notes.py /app/

RUN useradd --uid 10001 --create-home converter
USER 10001:10001
ENV HOME=/tmp CONVERSION_ROOT=/data/conversion
EXPOSE 8000
HEALTHCHECK --interval=15s --timeout=3s --start-period=10s --retries=3 \
    CMD python -c "import urllib.request; urllib.request.urlopen('http://127.0.0.1:8000/health', timeout=2)"
CMD ["python", "/app/server.py"]
