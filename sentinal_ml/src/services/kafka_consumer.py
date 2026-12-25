import json
import logging
import math
import threading
import time
from collections.abc import Sequence
from dataclasses import dataclass
from typing import Any

from kafka import KafkaConsumer, KafkaProducer
from kafka.errors import CommitFailedError, KafkaError
from opentelemetry import trace
from opentelemetry.context import Context
from opentelemetry.propagate import extract, inject
from opentelemetry.trace import Link, Status, StatusCode

from src.core.config import settings
from src.core.metrics import (
    BATCH_INFERENCE_DURATION_SECONDS,
    BATCH_SIZE,
    DLT_MESSAGES_TOTAL,
    MESSAGES_CONSUMED,
    PREDICTIONS_TOTAL,
    WORKER_ERRORS_TOTAL,
    WORKER_UP,
)
from src.services.health_server import WorkerHealthState
from src.services.predictor import EXPECTED_FEATURE_COUNT, FraudPredictor, PredictionResult, predictor

logger = logging.getLogger(__name__)
tracer = trace.get_tracer(__name__)

MAX_DLT_ERROR_HEADER_LENGTH = 500


@dataclass(frozen=True)
class ValidatedTransaction:
    transaction_id: str
    features: list[float]


@dataclass(frozen=True)
class PreparedRecord:
    transaction: ValidatedTransaction
    trace_context: Context
    original_key: bytes | None


class MessageValidationError(ValueError):
    """Raised when an incoming Kafka transaction payload fails decoding or schema validation."""

    def __init__(self, reason: str, message: str) -> None:
        super().__init__(message)
        self.reason = reason


def _reject_non_finite_json_constant(token: str) -> Any:
    raise ValueError(f"Non-finite JSON constant not allowed: {token}")


def parse_and_validate_message(raw_value: bytes | None) -> ValidatedTransaction:
    """Decode raw Kafka message bytes and strictly validate transaction schema."""
    if raw_value is None or len(raw_value) == 0:
        raise MessageValidationError("empty_payload", "Message value is empty or null")

    try:
        decoded = raw_value.decode("utf-8")
    except UnicodeDecodeError as exc:
        raise MessageValidationError("invalid_utf8", f"Message value is not valid UTF-8: {exc}") from exc

    try:
        payload = json.loads(decoded, parse_constant=_reject_non_finite_json_constant)
    except (json.JSONDecodeError, ValueError) as exc:
        raise MessageValidationError("invalid_json", f"Message value is not valid JSON: {exc}") from exc

    if not isinstance(payload, dict):
        raise MessageValidationError(
            "invalid_schema",
            f"Expected JSON object payload, got {type(payload).__name__}",
        )

    tx_id = payload.get("id")
    if not isinstance(tx_id, str) or not tx_id.strip():
        raise MessageValidationError(
            "invalid_schema",
            "Transaction payload is missing a non-blank string 'id'",
        )

    raw_features = payload.get("features")
    if not isinstance(raw_features, list):
        raise MessageValidationError(
            "invalid_schema",
            "Transaction payload is missing list field 'features'",
        )
    if len(raw_features) != EXPECTED_FEATURE_COUNT:
        raise MessageValidationError(
            "invalid_schema",
            f"Expected {EXPECTED_FEATURE_COUNT} features, got {len(raw_features)}",
        )

    validated_features: list[float] = []
    for idx, value in enumerate(raw_features):
        if isinstance(value, bool) or not isinstance(value, int | float):
            raise MessageValidationError(
                "invalid_schema",
                f"Feature at index {idx} must be numeric, got {type(value).__name__}",
            )
        numeric = float(value)
        if not math.isfinite(numeric):
            raise MessageValidationError(
                "invalid_schema",
                f"Feature at index {idx} must be finite, got {numeric}",
            )
        validated_features.append(numeric)

    return ValidatedTransaction(transaction_id=tx_id.strip(), features=validated_features)


def decode_kafka_headers(raw_headers: Sequence[tuple[str, bytes | None]] | None) -> dict[str, str]:
    """Safely decode Kafka record headers without crashing on null or binary values."""
    if not raw_headers:
        return {}

    decoded: dict[str, str] = {}
    for key, value in raw_headers:
        if value is None:
            continue
        try:
            decoded[key] = value.decode("utf-8")
        except UnicodeDecodeError:
            decoded[key] = value.decode("utf-8", errors="replace")
    return decoded


def build_dlt_headers(
    message: Any,
    error: MessageValidationError,
    incoming_headers: dict[str, str],
) -> list[tuple[str, bytes]]:
    """Build dead-letter metadata headers aligned with Spring Kafka DLT conventions."""
    error_message = str(error)[:MAX_DLT_ERROR_HEADER_LENGTH]
    dlt_headers: list[tuple[str, bytes]] = [
        ("kafka_dlt-original-topic", str(message.topic).encode("utf-8")),
        ("kafka_dlt-original-partition", str(message.partition).encode("utf-8")),
        ("kafka_dlt-original-offset", str(message.offset).encode("utf-8")),
        ("kafka_dlt-exception-fqcn", f"{type(error).__module__}.{type(error).__qualname__}".encode()),
        ("kafka_dlt-exception-message", error_message.encode("utf-8")),
        ("sentinal-dlt-reason", error.reason.encode("utf-8")),
    ]
    traceparent = incoming_headers.get("traceparent")
    if traceparent:
        dlt_headers.append(("traceparent", traceparent.encode("utf-8")))
    return dlt_headers


def rewind_offsets(consumer: Any, first_offsets: dict[Any, int]) -> None:
    """Seek consumer back to the starting offsets of a failed batch to prevent silent loss."""
    for tp, offset in first_offsets.items():
        try:
            consumer.seek(tp, offset)
        except Exception as exc:
            logger.warning(
                "Failed to rewind partition offset after batch error",
                extra={
                    "event": "kafka_seek_failed",
                    "topic": getattr(tp, "topic", str(tp)),
                    "partition": getattr(tp, "partition", None),
                    "offset": offset,
                    "error": f"{type(exc).__name__}: {exc}",
                },
            )


def create_kafka_clients(
    shutdown_event: threading.Event,
    *,
    bootstrap_servers: list[str] | None = None,
    transactions_topic: str | None = None,
    consumer_group: str | None = None,
    max_retries: int | None = None,
    initial_backoff_seconds: float | None = None,
    max_backoff_seconds: float | None = None,
) -> tuple[KafkaConsumer, KafkaProducer]:
    """Create raw-bytes KafkaConsumer and broker-ACK KafkaProducer with exponential backoff."""
    servers = bootstrap_servers if bootstrap_servers is not None else settings.kafka_bootstrap_servers
    topic = transactions_topic if transactions_topic is not None else settings.TOPIC_TRANSACTIONS
    group = consumer_group if consumer_group is not None else settings.CONSUMER_GROUP
    retries = max_retries if max_retries is not None else settings.KAFKA_CONNECT_MAX_RETRIES
    initial_backoff = (
        initial_backoff_seconds
        if initial_backoff_seconds is not None
        else settings.KAFKA_CONNECT_INITIAL_BACKOFF_SECONDS
    )
    max_backoff = (
        max_backoff_seconds if max_backoff_seconds is not None else settings.KAFKA_CONNECT_MAX_BACKOFF_SECONDS
    )

    for attempt in range(1, retries + 1):
        if shutdown_event.is_set():
            raise RuntimeError("Kafka connection aborted due to shutdown signal")

        consumer: KafkaConsumer | None = None
        try:
            logger.info(
                "Connecting to Kafka brokers",
                extra={
                    "event": "kafka_connect_attempt",
                    "bootstrap_servers": servers,
                    "topic": topic,
                    "consumer_group": group,
                    "attempt": attempt,
                    "max_retries": retries,
                },
            )
            # Consume raw bytes so corrupt payloads never crash consumer.poll()
            consumer = KafkaConsumer(
                topic,
                bootstrap_servers=servers,
                auto_offset_reset="earliest",
                enable_auto_commit=False,
                group_id=group,
                key_deserializer=None,
                value_deserializer=None,
            )
            # Produce raw bytes so both JSON results and raw poison-pill DLT records share one producer
            producer = KafkaProducer(
                bootstrap_servers=servers,
                acks="all",
                retries=5,
                key_serializer=None,
                value_serializer=None,
            )
            logger.info(
                "Connected to Kafka brokers",
                extra={
                    "event": "kafka_connected",
                    "bootstrap_servers": servers,
                    "topic": topic,
                    "consumer_group": group,
                    "attempt": attempt,
                },
            )
            return consumer, producer
        except Exception as exc:
            if consumer is not None:
                try:
                    consumer.close()
                except Exception:
                    logger.debug("Ignoring error while closing partially initialized KafkaConsumer", exc_info=True)

            WORKER_ERRORS_TOTAL.labels(stage="kafka_connect").inc()
            if attempt >= retries:
                logger.error(
                    "Exhausted retries connecting to Kafka brokers",
                    extra={
                        "event": "kafka_connect_failed",
                        "bootstrap_servers": servers,
                        "attempt": attempt,
                        "max_retries": retries,
                        "error": f"{type(exc).__name__}: {exc}",
                    },
                    exc_info=True,
                )
                raise

            delay = min(initial_backoff * (2 ** (attempt - 1)), max_backoff)
            logger.warning(
                "Failed to connect to Kafka brokers; retrying after backoff",
                extra={
                    "event": "kafka_connect_retry",
                    "bootstrap_servers": servers,
                    "attempt": attempt,
                    "max_retries": retries,
                    "retry_in_seconds": delay,
                    "error": f"{type(exc).__name__}: {exc}",
                },
            )
            if shutdown_event.wait(delay):
                raise RuntimeError("Kafka connection aborted due to shutdown signal") from exc

    raise RuntimeError("Failed to establish Kafka client connections")


def process_batch(
    *,
    msg_pack: dict[Any, list[Any]],
    consumer: Any,
    producer: Any,
    predictor_instance: FraudPredictor,
    results_topic: str,
    dlt_topic: str,
    produce_timeout_seconds: float,
) -> bool:
    """Validate, score, broker-ACK produce (results + DLT), and commit a polled micro-batch.

    Returns True if the batch was handled cleanly (including DLT routing and rebalance recovery),
    or False if a transient error caused the batch offsets to be rewound for retry.
    """
    first_offsets = {tp: messages[0].offset for tp, messages in msg_pack.items() if messages}
    if not first_offsets:
        return True

    valid_records: list[PreparedRecord] = []
    invalid_records: list[tuple[Any, MessageValidationError, dict[str, str]]] = []
    links: list[Link] = []

    for _tp, messages in msg_pack.items():
        for message in messages:
            headers = decode_kafka_headers(getattr(message, "headers", None))
            ctx = extract(headers)

            # Jaeger System Architecture relies on Parent-Child spans with SpanKind.CONSUMER
            # to connect sentinal-backend -> sentinal-ml-worker across Kafka boundaries.
            with tracer.start_as_current_span(
                "kafka_receive",
                context=ctx,
                kind=trace.SpanKind.CONSUMER,
            ) as consume_span:
                consume_span.set_attribute("messaging.system", "kafka")
                consume_span.set_attribute("messaging.destination", str(message.topic))
                consume_span.set_attribute("messaging.kafka.partition", int(message.partition))
                consume_span.set_attribute("messaging.kafka.offset", int(message.offset))

            try:
                validated = parse_and_validate_message(message.value)
            except MessageValidationError as exc:
                MESSAGES_CONSUMED.labels(status="invalid").inc()
                DLT_MESSAGES_TOTAL.labels(reason=exc.reason).inc()
                logger.warning(
                    "Invalid transaction message queued for dead-letter topic",
                    extra={
                        "event": "message_invalid",
                        "topic": message.topic,
                        "partition": message.partition,
                        "offset": message.offset,
                        "dlt_topic": dlt_topic,
                        "reason": exc.reason,
                        "error": str(exc),
                        "payload_bytes": len(message.value) if message.value is not None else 0,
                    },
                )
                invalid_records.append((message, exc, headers))
                continue

            MESSAGES_CONSUMED.labels(status="valid").inc()
            valid_records.append(
                PreparedRecord(
                    transaction=validated,
                    trace_context=ctx,
                    original_key=message.key,
                )
            )
            current_span = trace.get_current_span(ctx)
            if current_span and current_span.get_span_context().is_valid:
                links.append(Link(current_span.get_span_context()))

    predictions: list[PredictionResult] = []
    inference_duration_ms = 0.0
    if valid_records:
        BATCH_SIZE.observe(len(valid_records))
        logger.info(
            "Scoring transaction micro-batch",
            extra={
                "event": "batch_inference_start",
                "valid_count": len(valid_records),
                "dlt_count": len(invalid_records),
            },
        )
        start_time = time.perf_counter()
        try:
            with tracer.start_as_current_span("xgboost_batch_inference", links=links) as infer_span:
                infer_span.set_attribute("sentinal.batch_size", len(valid_records))
                batch_features = [record.transaction.features for record in valid_records]
                try:
                    predictions = list(predictor_instance.predict(batch_features))
                except Exception as exc:
                    infer_span.record_exception(exc)
                    infer_span.set_status(Status(StatusCode.ERROR, str(exc)))
                    raise
        except Exception as exc:
            WORKER_ERRORS_TOTAL.labels(stage="inference").inc()
            logger.error(
                "Batch inference failed; rewinding offsets for retry",
                extra={
                    "event": "batch_inference_failed",
                    "valid_count": len(valid_records),
                    "dlt_count": len(invalid_records),
                    "error": f"{type(exc).__name__}: {exc}",
                },
                exc_info=True,
            )
            rewind_offsets(consumer, first_offsets)
            return False
        else:
            elapsed = time.perf_counter() - start_time
            BATCH_INFERENCE_DURATION_SECONDS.observe(elapsed)
            inference_duration_ms = round(elapsed * 1000.0, 2)

    pending_futures: list[tuple[str, Any]] = []
    fraud_count = 0

    try:
        for record, pred in zip(valid_records, predictions, strict=True):
            is_fraud = int(pred["is_fraud"])
            if is_fraud == 1:
                fraud_count += 1
            PREDICTIONS_TOTAL.labels(prediction="fraud" if is_fraud == 1 else "legitimate").inc()

            response_payload = {
                "transactionId": record.transaction.transaction_id,
                "is_fraud": is_fraud,
                "confidence": float(pred["confidence"]),
            }
            out_headers: dict[str, str] = {}
            inject(out_headers, context=record.trace_context)
            kafka_headers = [(k, v.encode("utf-8")) for k, v in out_headers.items()]
            record_key = (
                record.original_key
                if record.original_key is not None
                else record.transaction.transaction_id.encode("utf-8")
            )

            future = producer.send(
                results_topic,
                key=record_key,
                value=json.dumps(response_payload).encode("utf-8"),
                headers=kafka_headers,
            )
            pending_futures.append((results_topic, future))

        for message, validation_error, incoming_headers in invalid_records:
            dlt_headers = build_dlt_headers(message, validation_error, incoming_headers)
            raw_payload = message.value if message.value is not None else b""
            future = producer.send(
                dlt_topic,
                key=message.key,
                value=raw_payload,
                headers=dlt_headers,
            )
            pending_futures.append((dlt_topic, future))

        producer.flush(timeout=produce_timeout_seconds)
        for target_topic, future in pending_futures:
            try:
                future.get(timeout=produce_timeout_seconds)
            except Exception as exc:
                raise RuntimeError(f"Broker ACK failed for topic '{target_topic}': {exc}") from exc
    except Exception as exc:
        WORKER_ERRORS_TOTAL.labels(stage="kafka_produce").inc()
        logger.error(
            "Failed to produce and broker-ACK batch messages; rewinding offsets for retry",
            extra={
                "event": "kafka_produce_failed",
                "valid_count": len(valid_records),
                "dlt_count": len(invalid_records),
                "error": f"{type(exc).__name__}: {exc}",
            },
            exc_info=True,
        )
        rewind_offsets(consumer, first_offsets)
        return False

    try:
        consumer.commit()
    except CommitFailedError as exc:
        WORKER_ERRORS_TOTAL.labels(stage="kafka_commit").inc()
        logger.warning(
            "Kafka offset commit failed due to consumer group rebalance; messages may be redelivered",
            extra={
                "event": "kafka_commit_failed",
                "valid_count": len(valid_records),
                "dlt_count": len(invalid_records),
                "error": str(exc),
            },
        )
        return True
    except Exception as exc:
        WORKER_ERRORS_TOTAL.labels(stage="kafka_commit").inc()
        logger.error(
            "Unexpected error committing Kafka offsets; rewinding offsets for retry",
            extra={
                "event": "kafka_commit_error",
                "valid_count": len(valid_records),
                "dlt_count": len(invalid_records),
                "error": f"{type(exc).__name__}: {exc}",
            },
            exc_info=True,
        )
        rewind_offsets(consumer, first_offsets)
        return False

    logger.info(
        "Processed transaction micro-batch",
        extra={
            "event": "batch_processed",
            "valid_count": len(valid_records),
            "dlt_count": len(invalid_records),
            "fraud_count": fraud_count,
            "inference_duration_ms": inference_duration_ms,
        },
    )
    return True


def run_kafka_worker(
    *,
    shutdown_event: threading.Event | None = None,
    predictor_instance: FraudPredictor | None = None,
    health_state: WorkerHealthState | None = None,
    consumer: Any | None = None,
    producer: Any | None = None,
) -> None:
    """Run the resilient Kafka batch consumer loop until shutdown_event is set."""
    stop_event = shutdown_event if shutdown_event is not None else threading.Event()
    active_predictor = predictor_instance if predictor_instance is not None else predictor
    owned_consumer = consumer
    owned_producer = producer

    try:
        if owned_consumer is None or owned_producer is None:
            owned_consumer, owned_producer = create_kafka_clients(stop_event)

        if health_state is not None:
            health_state.set_kafka_connected(True)
            health_state.set_last_error(None)
        WORKER_UP.set(1)

        logger.info(
            "Sentinal ML worker started and polling Kafka",
            extra={
                "event": "worker_started",
                "transactions_topic": settings.TOPIC_TRANSACTIONS,
                "transactions_dlt_topic": settings.TOPIC_TRANSACTIONS_DLT,
                "results_topic": settings.TOPIC_RESULTS,
                "consumer_group": settings.CONSUMER_GROUP,
                "model_uri": active_predictor.model_uri,
            },
        )

        while not stop_event.is_set():
            try:
                msg_pack = owned_consumer.poll(
                    timeout_ms=settings.KAFKA_POLL_TIMEOUT_MS,
                    max_records=settings.KAFKA_MAX_POLL_RECORDS,
                )
            except KafkaError as exc:
                WORKER_ERRORS_TOTAL.labels(stage="worker_loop").inc()
                if health_state is not None:
                    health_state.set_last_error(f"Kafka poll error: {exc}")
                logger.error(
                    "Kafka poll failed; backing off before retry",
                    extra={"event": "kafka_poll_error", "error": f"{type(exc).__name__}: {exc}"},
                    exc_info=True,
                )
                stop_event.wait(settings.KAFKA_ERROR_BACKOFF_SECONDS)
                continue
            except Exception as exc:
                WORKER_ERRORS_TOTAL.labels(stage="worker_loop").inc()
                if health_state is not None:
                    health_state.set_last_error(f"Unexpected poll error: {exc}")
                logger.error(
                    "Unexpected error while polling Kafka; backing off before retry",
                    extra={"event": "worker_poll_unexpected_error", "error": f"{type(exc).__name__}: {exc}"},
                    exc_info=True,
                )
                stop_event.wait(settings.KAFKA_ERROR_BACKOFF_SECONDS)
                continue

            if not msg_pack:
                continue

            succeeded = process_batch(
                msg_pack=msg_pack,
                consumer=owned_consumer,
                producer=owned_producer,
                predictor_instance=active_predictor,
                results_topic=settings.TOPIC_RESULTS,
                dlt_topic=settings.TOPIC_TRANSACTIONS_DLT,
                produce_timeout_seconds=settings.KAFKA_PRODUCE_TIMEOUT_SECONDS,
            )
            if not succeeded:
                if health_state is not None:
                    health_state.set_last_error("Batch processing failed; retrying after backoff")
                stop_event.wait(settings.KAFKA_ERROR_BACKOFF_SECONDS)
            elif health_state is not None:
                health_state.set_last_error(None)
    finally:
        WORKER_UP.set(0)
        if health_state is not None:
            health_state.set_kafka_connected(False)

        logger.info("Shutting down Kafka producer and consumer", extra={"event": "kafka_shutdown_start"})

        if owned_producer is not None:
            try:
                owned_producer.flush(timeout=settings.KAFKA_PRODUCE_TIMEOUT_SECONDS)
                owned_producer.close(timeout=settings.KAFKA_PRODUCE_TIMEOUT_SECONDS)
            except Exception:
                logger.error(
                    "Error while closing Kafka producer",
                    extra={"event": "kafka_producer_close_error"},
                    exc_info=True,
                )

        if owned_consumer is not None:
            try:
                owned_consumer.close()
            except Exception:
                logger.error(
                    "Error while closing Kafka consumer",
                    extra={"event": "kafka_consumer_close_error"},
                    exc_info=True,
                )

        logger.info("Kafka producer and consumer closed", extra={"event": "kafka_shutdown_complete"})


def start_kafka_worker() -> None:
    """Backward-compatible entrypoint for starting the Kafka worker."""
    predictor.ensure_loaded()
    run_kafka_worker()
