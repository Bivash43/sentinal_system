import json
import logging
import threading
from datetime import UTC, datetime
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any
from urllib.parse import urlsplit

from prometheus_client import CONTENT_TYPE_LATEST, generate_latest

from src.core.config import settings
from src.services.predictor import FraudPredictor

logger = logging.getLogger(__name__)


class WorkerHealthState:
    """Thread-safe container tracking liveness and readiness of the ML worker."""

    def __init__(self, predictor_instance: FraudPredictor, service_name: str | None = None) -> None:
        self._predictor = predictor_instance
        self._service_name = service_name or settings.SERVICE_NAME
        self._lock = threading.Lock()
        self._kafka_connected = False
        self._shutting_down = False
        self._last_error: str | None = None
        self._started_at = datetime.now(UTC).isoformat()

    def set_kafka_connected(self, connected: bool) -> None:
        with self._lock:
            self._kafka_connected = connected

    def set_shutting_down(self) -> None:
        with self._lock:
            self._shutting_down = True

    def set_last_error(self, error: str | None) -> None:
        with self._lock:
            self._last_error = error

    def liveness_status(self) -> tuple[bool, dict[str, Any]]:
        with self._lock:
            shutting_down = self._shutting_down
            started_at = self._started_at

        is_live = not shutting_down
        return is_live, {
            "status": "UP" if is_live else "DOWN",
            "service": self._service_name,
            "shutting_down": shutting_down,
            "started_at": started_at,
        }

    def readiness_status(self) -> tuple[bool, dict[str, Any]]:
        with self._lock:
            kafka_connected = self._kafka_connected
            shutting_down = self._shutting_down
            last_error = self._last_error
            started_at = self._started_at

        model_loaded = self._predictor.is_ready
        model_error = self._predictor.last_error
        is_ready = model_loaded and kafka_connected and not shutting_down

        return is_ready, {
            "status": "UP" if is_ready else "DOWN",
            "service": self._service_name,
            "model_loaded": model_loaded,
            "model_uri": self._predictor.model_uri,
            "kafka_connected": kafka_connected,
            "shutting_down": shutting_down,
            "started_at": started_at,
            "last_error": last_error or model_error,
        }


class HealthMetricsServer:
    """Lightweight background HTTP server exposing /metrics and /health probes."""

    def __init__(self, server: ThreadingHTTPServer, thread: threading.Thread) -> None:
        self._server = server
        self._thread = thread

    @property
    def host(self) -> str:
        return str(self._server.server_address[0])

    @property
    def port(self) -> int:
        return int(self._server.server_address[1])

    def stop(self, timeout_seconds: float = 5.0) -> None:
        self._server.shutdown()
        self._server.server_close()
        self._thread.join(timeout=timeout_seconds)
        logger.info(
            "Stopped health and metrics HTTP server",
            extra={"event": "health_server_stopped", "host": self.host, "port": self.port},
        )


def _create_handler(health_state: WorkerHealthState) -> type[BaseHTTPRequestHandler]:
    class HealthMetricsHandler(BaseHTTPRequestHandler):
        def do_GET(self) -> None:  # noqa: N802
            path = urlsplit(self.path).path.rstrip("/") or "/"

            if path == "/metrics":
                payload = generate_latest()
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", CONTENT_TYPE_LATEST)
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return

            if path in ("/health", "/health/ready"):
                is_ready, body = health_state.readiness_status()
                self._send_json(
                    HTTPStatus.OK if is_ready else HTTPStatus.SERVICE_UNAVAILABLE,
                    body,
                )
                return

            if path == "/health/live":
                is_live, body = health_state.liveness_status()
                self._send_json(
                    HTTPStatus.OK if is_live else HTTPStatus.SERVICE_UNAVAILABLE,
                    body,
                )
                return

            self._send_json(HTTPStatus.NOT_FOUND, {"error": "Not Found", "path": path})

        def _send_json(self, status: HTTPStatus, payload: dict[str, Any]) -> None:
            encoded = json.dumps(payload, ensure_ascii=False).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(encoded)))
            self.end_headers()
            self.wfile.write(encoded)

        def log_message(self, format: str, *args: Any) -> None:
            logger.debug(
                "Health HTTP request handled",
                extra={
                    "event": "health_http_request",
                    "client_ip": self.client_address[0] if self.client_address else None,
                    "detail": format % args,
                },
            )

    return HealthMetricsHandler


def start_health_server(
    *,
    health_state: WorkerHealthState,
    host: str | None = None,
    port: int | None = None,
) -> HealthMetricsServer:
    """Start the /metrics and /health HTTP server on a background daemon thread."""
    bind_host = host if host is not None else settings.HEALTH_SERVER_HOST
    bind_port = port if port is not None else settings.HEALTH_SERVER_PORT

    handler_cls = _create_handler(health_state)
    httpd = ThreadingHTTPServer((bind_host, bind_port), handler_cls)
    httpd.daemon_threads = True

    thread = threading.Thread(target=httpd.serve_forever, name="health-metrics-http", daemon=True)
    thread.start()

    server = HealthMetricsServer(httpd, thread)
    logger.info(
        "Started health and metrics HTTP server",
        extra={
            "event": "health_server_started",
            "host": server.host,
            "port": server.port,
            "endpoints": ["/metrics", "/health", "/health/live", "/health/ready"],
        },
    )
    return server
