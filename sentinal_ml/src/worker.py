import logging
import signal
import sys
import threading
from types import FrameType

from opentelemetry import trace
from opentelemetry.exporter.otlp.proto.http.trace_exporter import OTLPSpanExporter
from opentelemetry.sdk.resources import SERVICE_NAME, Resource
from opentelemetry.sdk.trace import TracerProvider
from opentelemetry.sdk.trace.export import BatchSpanProcessor

from src.core.config import settings
from src.core.logging_config import configure_logging
from src.services.health_server import HealthMetricsServer, WorkerHealthState, start_health_server
from src.services.kafka_consumer import run_kafka_worker
from src.services.predictor import FraudPredictor, ModelLoadError, predictor

logger = logging.getLogger(__name__)


def configure_tracing(service_name: str, otlp_endpoint: str) -> TracerProvider:
    """Initialize OpenTelemetry OTLP trace export and return the TracerProvider for shutdown."""
    resource = Resource(attributes={SERVICE_NAME: service_name})
    provider = TracerProvider(resource=resource)
    exporter = OTLPSpanExporter(endpoint=otlp_endpoint)
    provider.add_span_processor(BatchSpanProcessor(exporter))
    trace.set_tracer_provider(provider)
    return provider


def register_signal_handlers(
    shutdown_event: threading.Event,
    health_state: WorkerHealthState,
) -> None:
    """Install SIGTERM and SIGINT handlers to trigger graceful worker shutdown."""

    def _handle_shutdown(signum: int, _frame: FrameType | None) -> None:
        sig_name = signal.Signals(signum).name
        logger.info(
            "Received termination signal; initiating graceful shutdown",
            extra={"event": "shutdown_signal_received", "signal": sig_name},
        )
        health_state.set_shutting_down()
        shutdown_event.set()

    for sig in (signal.SIGTERM, signal.SIGINT):
        try:
            signal.signal(sig, _handle_shutdown)
        except (ValueError, OSError):
            logger.debug("Skipping signal handler registration outside main thread", extra={"signal": sig.name})


def run_worker(
    *,
    predictor_instance: FraudPredictor | None = None,
    shutdown_event: threading.Event | None = None,
    health_host: str | None = None,
    health_port: int | None = None,
    install_signals: bool = True,
) -> int:
    """Bootstrap observability, health HTTP server, model loader, and Kafka consumer lifecycle."""
    configure_logging(
        level=settings.LOG_LEVEL,
        log_format=settings.LOG_FORMAT,
        service_name=settings.SERVICE_NAME,
    )
    tracer_provider = configure_tracing(
        service_name=settings.SERVICE_NAME,
        otlp_endpoint=settings.OTEL_EXPORTER_OTLP_ENDPOINT,
    )

    active_predictor = predictor_instance if predictor_instance is not None else predictor
    stop_event = shutdown_event if shutdown_event is not None else threading.Event()
    health_state = WorkerHealthState(active_predictor, service_name=settings.SERVICE_NAME)

    if install_signals:
        register_signal_handlers(stop_event, health_state)

    health_server: HealthMetricsServer | None = None
    exit_code = 0

    try:
        health_server = start_health_server(
            health_state=health_state,
            host=health_host,
            port=health_port,
        )

        try:
            active_predictor.ensure_loaded(stop_event=stop_event)
        except ModelLoadError as exc:
            health_state.set_last_error(str(exc))
            if stop_event.is_set():
                logger.info(
                    "Worker exited cleanly during model loading due to shutdown signal",
                    extra={"event": "worker_shutdown_during_model_load"},
                )
                exit_code = 0
                return exit_code
            logger.critical(
                "Worker startup failed because MLflow model could not be loaded",
                extra={"event": "worker_startup_failed", "error": str(exc)},
            )
            exit_code = 1
            return exit_code

        if not stop_event.is_set():
            run_kafka_worker(
                shutdown_event=stop_event,
                predictor_instance=active_predictor,
                health_state=health_state,
            )
    except Exception as exc:
        exit_code = 1
        health_state.set_last_error(f"{type(exc).__name__}: {exc}")
        logger.critical(
            "ML worker terminated unexpectedly",
            extra={"event": "worker_fatal_error", "error": f"{type(exc).__name__}: {exc}"},
            exc_info=True,
        )
    finally:
        health_state.set_shutting_down()
        if health_server is not None:
            try:
                health_server.stop()
            except Exception:
                logger.error(
                    "Error stopping health HTTP server",
                    extra={"event": "health_server_stop_error"},
                    exc_info=True,
                )

        try:
            tracer_provider.shutdown()
        except Exception:
            logger.error(
                "Error shutting down OpenTelemetry TracerProvider",
                extra={"event": "otel_shutdown_error"},
                exc_info=True,
            )

        logger.info(
            "Sentinal ML worker shutdown complete",
            extra={"event": "worker_shutdown_complete", "exit_code": exit_code},
        )

    return exit_code


if __name__ == "__main__":
    sys.exit(run_worker())
