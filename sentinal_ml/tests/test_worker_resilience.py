import importlib.util
import json
import logging
import threading
import unittest
from dataclasses import dataclass
from typing import Any
from unittest.mock import MagicMock, patch
from urllib.error import HTTPError
from urllib.request import urlopen

from kafka.errors import CommitFailedError, KafkaError

from src.core.logging_config import JsonLogFormatter
from src.services.health_server import WorkerHealthState, start_health_server
from src.services.kafka_consumer import (
    MessageValidationError,
    decode_kafka_headers,
    parse_and_validate_message,
    process_batch,
    run_kafka_worker,
)
from src.services.predictor import EXPECTED_FEATURE_COUNT, FraudPredictor, ModelLoadError
from src.worker import run_worker


@dataclass(frozen=True)
class FakeTopicPartition:
    topic: str
    partition: int


@dataclass
class FakeKafkaMessage:
    topic: str
    partition: int
    offset: int
    key: bytes | None
    value: bytes | None
    headers: list[tuple[str, bytes | None]] | None = None


class FakeFuture:
    def __init__(self, exc: Exception | None = None) -> None:
        self._exc = exc
        self.awaited = False

    def get(self, timeout: float | None = None) -> dict[str, Any]:
        self.awaited = True
        if self._exc is not None:
            raise self._exc
        return {"ok": True}


class FakeProducer:
    def __init__(self, fail_on_topic: str | None = None) -> None:
        self.sent: list[dict[str, Any]] = []
        self.flushed = False
        self.closed = False
        self._fail_on_topic = fail_on_topic

    def send(
        self,
        topic: str,
        *,
        key: bytes | None = None,
        value: bytes | None = None,
        headers: list[tuple[str, bytes]] | None = None,
    ) -> FakeFuture:
        exc = KafkaError("broker unavailable") if topic == self._fail_on_topic else None
        future = FakeFuture(exc=exc)
        self.sent.append(
            {
                "topic": topic,
                "key": key,
                "value": value,
                "headers": headers or [],
                "future": future,
            }
        )
        return future

    def flush(self, timeout: float | None = None) -> None:
        self.flushed = True

    def close(self, timeout: float | None = None) -> None:
        self.closed = True


class FakeConsumer:
    def __init__(self, poll_batches: list[dict[Any, list[Any]]] | None = None) -> None:
        self._poll_batches = list(poll_batches or [])
        self.commits = 0
        self.seeks: list[tuple[Any, int]] = []
        self.closed = False
        self.commit_error: Exception | None = None

    def poll(self, timeout_ms: int = 1000, max_records: int = 500) -> dict[Any, list[Any]]:
        if self._poll_batches:
            return self._poll_batches.pop(0)
        return {}

    def commit(self) -> None:
        if self.commit_error is not None:
            raise self.commit_error
        self.commits += 1

    def seek(self, tp: Any, offset: int) -> None:
        self.seeks.append((tp, offset))

    def close(self) -> None:
        self.closed = True


class FakeXGBModel:
    def __init__(self, predictions: list[int], probabilities: list[list[float]]) -> None:
        self._predictions = predictions
        self._probabilities = probabilities
        self.calls = 0

    def predict(self, df: Any) -> list[int]:
        self.calls += 1
        return self._predictions[: len(df)]

    def predict_proba(self, df: Any) -> list[list[float]]:
        return self._probabilities[: len(df)]


def _valid_features(seed: float = 0.25) -> list[float]:
    return [seed + idx * 0.01 for idx in range(EXPECTED_FEATURE_COUNT)]


def _http_get(url: str) -> tuple[int, str, bytes]:
    try:
        with urlopen(url, timeout=5) as resp:
            return resp.status, resp.headers.get("Content-Type", ""), resp.read()
    except HTTPError as err:
        return err.code, err.headers.get("Content-Type", ""), err.read()


class TestMessageValidationAndHeaders(unittest.TestCase):
    def test_valid_transaction_payload_parses_successfully(self) -> None:
        raw = json.dumps(
            {
                "id": " tx-123 ",
                "cardNumber": "4111111111111111",
                "amount": 120.5,
                "features": _valid_features(),
            }
        ).encode("utf-8")

        tx = parse_and_validate_message(raw)
        self.assertEqual(tx.transaction_id, "tx-123")
        self.assertEqual(len(tx.features), EXPECTED_FEATURE_COUNT)

    def test_rejects_empty_invalid_utf8_invalid_json_and_non_finite(self) -> None:
        with self.assertRaises(MessageValidationError) as empty_ctx:
            parse_and_validate_message(b"")
        self.assertEqual(empty_ctx.exception.reason, "empty_payload")

        with self.assertRaises(MessageValidationError) as utf8_ctx:
            parse_and_validate_message(b"\xff\xfe\x00")
        self.assertEqual(utf8_ctx.exception.reason, "invalid_utf8")

        with self.assertRaises(MessageValidationError) as json_ctx:
            parse_and_validate_message(b"{not-json")
        self.assertEqual(json_ctx.exception.reason, "invalid_json")

        nan_raw = ('{"id": "tx-nan", "features": [NaN' + ", 0.1" * 29 + "]}").encode("utf-8")
        with self.assertRaises(MessageValidationError) as nan_ctx:
            parse_and_validate_message(nan_raw)
        self.assertEqual(nan_ctx.exception.reason, "invalid_json")

    def test_rejects_invalid_schema_missing_id_wrong_feature_count_and_booleans(self) -> None:
        bad_payloads = [
            b'["not", "an", "object"]',
            json.dumps({"id": "   ", "features": _valid_features()}).encode("utf-8"),
            json.dumps({"id": "tx-1", "features": _valid_features()[:-1]}).encode("utf-8"),
            json.dumps({"id": "tx-2", "features": [True] + [0.1] * 29}).encode("utf-8"),
            json.dumps({"id": "tx-3", "features": ["bad"] + [0.1] * 29}).encode("utf-8"),
        ]
        for raw in bad_payloads:
            with self.assertRaises(MessageValidationError) as ctx:
                parse_and_validate_message(raw)
            self.assertEqual(ctx.exception.reason, "invalid_schema")

    def test_decode_kafka_headers_handles_none_and_binary_bytes(self) -> None:
        decoded = decode_kafka_headers(
            [
                ("traceparent", b"00-abc-def-01"),
                ("empty", None),
                ("binary", b"\x00\x00\x00\xff"),
            ]
        )
        self.assertEqual(decoded["traceparent"], "00-abc-def-01")
        self.assertNotIn("empty", decoded)
        self.assertIn("binary", decoded)


class TestFraudPredictorLazyAndRetries(unittest.TestCase):
    def test_lazy_init_retries_until_success_and_caches_model(self) -> None:
        fake_model = FakeXGBModel(predictions=[1, 0], probabilities=[[0.05, 0.95], [0.88, 0.12]])
        attempts = {"count": 0}

        def flaky_loader(uri: str) -> FakeXGBModel:
            attempts["count"] += 1
            if attempts["count"] < 3:
                raise ConnectionError(f"MLflow unavailable for {uri}")
            return fake_model

        pred = FraudPredictor(
            tracking_uri="http://mlflow:5000",
            model_name="Sentinal_Fraud_Model",
            model_stage="Production",
            max_retries=4,
            initial_backoff_seconds=0.0,
            max_backoff_seconds=0.0,
            model_loader=flaky_loader,
        )

        # Strictly lazy at construction time
        self.assertFalse(pred.is_ready)
        self.assertEqual(attempts["count"], 0)
        self.assertEqual(pred.model_uri, "models:/Sentinal_Fraud_Model/Production")

        pred.ensure_loaded()
        self.assertTrue(pred.is_ready)
        self.assertIsNone(pred.last_error)
        self.assertEqual(attempts["count"], 3)

        # Subsequent predict reuses cached model
        results = pred.predict([_valid_features(0.1), _valid_features(0.2)])
        self.assertEqual(attempts["count"], 3)
        self.assertEqual(results[0]["is_fraud"], 1)
        self.assertAlmostEqual(results[0]["confidence"], 0.95)
        self.assertEqual(results[1]["is_fraud"], 0)
        self.assertAlmostEqual(results[1]["confidence"], 0.88)
        self.assertEqual(pred.predict([]), [])

    def test_exhausted_retries_raise_model_load_error(self) -> None:
        pred = FraudPredictor(
            model_name="Sentinal_Fraud_Model",
            model_stage="Production",
            max_retries=2,
            initial_backoff_seconds=0.0,
            max_backoff_seconds=0.0,
            model_loader=lambda _uri: (_ for _ in ()).throw(RuntimeError("registry down")),
        )

        with self.assertRaises(ModelLoadError):
            pred.ensure_loaded()
        self.assertFalse(pred.is_ready)
        self.assertIn("registry down", pred.last_error or "")

    def test_stop_event_aborts_retry_backoff_immediately(self) -> None:
        stop_event = threading.Event()
        attempts = {"count": 0}

        def failing_loader(_uri: str) -> Any:
            attempts["count"] += 1
            stop_event.set()
            raise ConnectionError("still booting")

        pred = FraudPredictor(
            max_retries=5,
            initial_backoff_seconds=60.0,
            max_backoff_seconds=60.0,
            model_loader=failing_loader,
        )

        with self.assertRaises(ModelLoadError):
            pred.ensure_loaded(stop_event=stop_event)
        self.assertEqual(attempts["count"], 1)


class TestKafkaBatchProcessingAndDLT(unittest.TestCase):
    def _ready_predictor(self, model: Any) -> FraudPredictor:
        pred = FraudPredictor(
            max_retries=1,
            initial_backoff_seconds=0.0,
            max_backoff_seconds=0.0,
            model_loader=lambda _uri: model,
        )
        pred.ensure_loaded()
        return pred

    def test_mixed_batch_scores_valid_routes_invalid_to_dlt_and_commits(self) -> None:
        tp = FakeTopicPartition("transactions", 3)
        valid_msg = FakeKafkaMessage(
            topic="transactions",
            partition=3,
            offset=10,
            key=b"card-hash-1",
            value=json.dumps({"id": "tx-ok", "features": _valid_features()}).encode("utf-8"),
            headers=[("traceparent", b"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")],
        )
        poison_utf8 = FakeKafkaMessage(
            topic="transactions",
            partition=3,
            offset=11,
            key=b"bad-key",
            value=b"\xff\xfe-corrupt",
            headers=[("traceparent", b"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b8-01")],
        )
        poison_schema = FakeKafkaMessage(
            topic="transactions",
            partition=3,
            offset=12,
            key=None,
            value=json.dumps({"id": "tx-short", "features": [1.0, 2.0]}).encode("utf-8"),
            headers=None,
        )

        model = FakeXGBModel(predictions=[1], probabilities=[[0.04, 0.96]])
        pred = self._ready_predictor(model)
        consumer = FakeConsumer()
        producer = FakeProducer()

        ok = process_batch(
            msg_pack={tp: [valid_msg, poison_utf8, poison_schema]},
            consumer=consumer,
            producer=producer,
            predictor_instance=pred,
            results_topic="fraud_results",
            dlt_topic="transactions.DLT",
            produce_timeout_seconds=5.0,
        )

        self.assertTrue(ok)
        self.assertEqual(model.calls, 1)
        self.assertTrue(producer.flushed)
        self.assertEqual(consumer.commits, 1)
        self.assertEqual(consumer.seeks, [])

        result_records = [r for r in producer.sent if r["topic"] == "fraud_results"]
        dlt_records = [r for r in producer.sent if r["topic"] == "transactions.DLT"]
        self.assertEqual(len(result_records), 1)
        self.assertEqual(len(dlt_records), 2)
        self.assertTrue(all(r["future"].awaited for r in producer.sent))

        result_body = json.loads(result_records[0]["value"].decode("utf-8"))
        self.assertEqual(result_body, {"transactionId": "tx-ok", "is_fraud": 1, "confidence": 0.96})
        self.assertEqual(result_records[0]["key"], b"card-hash-1")

        # Verify raw poison bytes and Spring-aligned DLT headers are preserved
        self.assertEqual(dlt_records[0]["value"], b"\xff\xfe-corrupt")
        dlt_headers = {k: v.decode("utf-8") for k, v in dlt_records[0]["headers"]}
        self.assertEqual(dlt_headers["kafka_dlt-original-topic"], "transactions")
        self.assertEqual(dlt_headers["kafka_dlt-original-partition"], "3")
        self.assertEqual(dlt_headers["kafka_dlt-original-offset"], "11")
        self.assertEqual(dlt_headers["sentinal-dlt-reason"], "invalid_utf8")
        self.assertIn("traceparent", dlt_headers)

    def test_all_poison_batch_commits_offsets_without_calling_predictor(self) -> None:
        tp = FakeTopicPartition("transactions", 0)
        poison = FakeKafkaMessage(topic="transactions", partition=0, offset=5, key=None, value=b"not-json")
        model = FakeXGBModel(predictions=[], probabilities=[])
        pred = self._ready_predictor(model)
        consumer = FakeConsumer()
        producer = FakeProducer()

        ok = process_batch(
            msg_pack={tp: [poison]},
            consumer=consumer,
            producer=producer,
            predictor_instance=pred,
            results_topic="fraud_results",
            dlt_topic="transactions.DLT",
            produce_timeout_seconds=5.0,
        )

        self.assertTrue(ok)
        self.assertEqual(model.calls, 0)
        self.assertEqual(len(producer.sent), 1)
        self.assertEqual(producer.sent[0]["topic"], "transactions.DLT")
        self.assertEqual(consumer.commits, 1)

    def test_inference_error_rewinds_offsets_without_producing_or_committing(self) -> None:
        tp = FakeTopicPartition("transactions", 1)
        valid_msg = FakeKafkaMessage(
            topic="transactions",
            partition=1,
            offset=42,
            key=b"k1",
            value=json.dumps({"id": "tx-1", "features": _valid_features()}).encode("utf-8"),
        )
        poison_msg = FakeKafkaMessage(
            topic="transactions",
            partition=1,
            offset=43,
            key=None,
            value=b"{bad",
        )

        failing_model = MagicMock()
        failing_model.predict.side_effect = RuntimeError("xgboost failure")
        pred = self._ready_predictor(failing_model)
        consumer = FakeConsumer()
        producer = FakeProducer()

        ok = process_batch(
            msg_pack={tp: [valid_msg, poison_msg]},
            consumer=consumer,
            producer=producer,
            predictor_instance=pred,
            results_topic="fraud_results",
            dlt_topic="transactions.DLT",
            produce_timeout_seconds=5.0,
        )

        self.assertFalse(ok)
        self.assertEqual(producer.sent, [])
        self.assertEqual(consumer.commits, 0)
        self.assertEqual(consumer.seeks, [(tp, 42)])

    def test_broker_ack_error_rewinds_offsets_and_skips_commit(self) -> None:
        tp = FakeTopicPartition("transactions", 2)
        valid_msg = FakeKafkaMessage(
            topic="transactions",
            partition=2,
            offset=7,
            key=b"k2",
            value=json.dumps({"id": "tx-2", "features": _valid_features()}).encode("utf-8"),
        )
        model = FakeXGBModel(predictions=[0], probabilities=[[0.91, 0.09]])
        pred = self._ready_predictor(model)
        consumer = FakeConsumer()
        producer = FakeProducer(fail_on_topic="fraud_results")

        ok = process_batch(
            msg_pack={tp: [valid_msg]},
            consumer=consumer,
            producer=producer,
            predictor_instance=pred,
            results_topic="fraud_results",
            dlt_topic="transactions.DLT",
            produce_timeout_seconds=5.0,
        )

        self.assertFalse(ok)
        self.assertEqual(consumer.commits, 0)
        self.assertEqual(consumer.seeks, [(tp, 7)])

    def test_commit_failed_rebalance_is_handled_gracefully(self) -> None:
        tp = FakeTopicPartition("transactions", 0)
        valid_msg = FakeKafkaMessage(
            topic="transactions",
            partition=0,
            offset=99,
            key=b"k3",
            value=json.dumps({"id": "tx-3", "features": _valid_features()}).encode("utf-8"),
        )
        model = FakeXGBModel(predictions=[0], probabilities=[[0.8, 0.2]])
        pred = self._ready_predictor(model)
        consumer = FakeConsumer()
        consumer.commit_error = CommitFailedError("rebalance in progress")
        producer = FakeProducer()

        ok = process_batch(
            msg_pack={tp: [valid_msg]},
            consumer=consumer,
            producer=producer,
            predictor_instance=pred,
            results_topic="fraud_results",
            dlt_topic="transactions.DLT",
            produce_timeout_seconds=5.0,
        )

        self.assertTrue(ok)
        self.assertEqual(consumer.seeks, [])


class TestHealthMetricsServerAndShutdown(unittest.TestCase):
    def test_health_live_ready_and_metrics_endpoints(self) -> None:
        fake_model = FakeXGBModel(predictions=[0], probabilities=[[0.9, 0.1]])
        pred = FraudPredictor(
            model_name="Sentinal_Fraud_Model",
            model_stage="Production",
            max_retries=1,
            initial_backoff_seconds=0.0,
            max_backoff_seconds=0.0,
            model_loader=lambda _uri: fake_model,
        )
        state = WorkerHealthState(pred, service_name="sentinal-ml-worker")
        server = start_health_server(health_state=state, host="127.0.0.1", port=0)
        base_url = f"http://127.0.0.1:{server.port}"

        try:
            # Startup: live=200, ready=503
            live_status, _, live_body = _http_get(f"{base_url}/health/live")
            self.assertEqual(live_status, 200)
            self.assertEqual(json.loads(live_body)["status"], "UP")

            ready_status, _, ready_body = _http_get(f"{base_url}/health")
            self.assertEqual(ready_status, 503)
            self.assertFalse(json.loads(ready_body)["model_loaded"])
            self.assertFalse(json.loads(ready_body)["kafka_connected"])

            # Metrics endpoint exposes Prometheus exposition text
            metrics_status, content_type, metrics_body = _http_get(f"{base_url}/metrics")
            self.assertEqual(metrics_status, 200)
            self.assertIn("text/plain", content_type)
            metrics_text = metrics_body.decode("utf-8")
            self.assertIn("sentinal_ml_model_loaded", metrics_text)
            self.assertIn("sentinal_ml_worker_up", metrics_text)

            # Once model loads and Kafka connects, /health and /health/ready return 200
            pred.ensure_loaded()
            state.set_kafka_connected(True)
            ready_status, _, ready_body = _http_get(f"{base_url}/health/ready")
            self.assertEqual(ready_status, 200)
            parsed = json.loads(ready_body)
            self.assertEqual(parsed["status"], "UP")
            self.assertTrue(parsed["model_loaded"])
            self.assertTrue(parsed["kafka_connected"])

            # Unknown path -> 404
            missing_status, _, _ = _http_get(f"{base_url}/does-not-exist")
            self.assertEqual(missing_status, 404)

            # Shutdown flips both live and ready to 503
            state.set_shutting_down()
            self.assertEqual(_http_get(f"{base_url}/health/live")[0], 503)
            self.assertEqual(_http_get(f"{base_url}/health")[0], 503)
        finally:
            server.stop()

    def test_kafka_worker_graceful_shutdown_closes_clients(self) -> None:
        tp = FakeTopicPartition("transactions", 0)
        msg = FakeKafkaMessage(
            topic="transactions",
            partition=0,
            offset=1,
            key=b"k",
            value=json.dumps({"id": "tx-shutdown", "features": _valid_features()}).encode("utf-8"),
        )
        model = FakeXGBModel(predictions=[0], probabilities=[[0.92, 0.08]])
        pred = FraudPredictor(max_retries=1, model_loader=lambda _uri: model)
        pred.ensure_loaded()
        state = WorkerHealthState(pred)
        shutdown_event = threading.Event()

        class ShutdownAfterOneBatchConsumer(FakeConsumer):
            def poll(self, timeout_ms: int = 1000, max_records: int = 500) -> dict[Any, list[Any]]:
                batch = super().poll(timeout_ms=timeout_ms, max_records=max_records)
                shutdown_event.set()
                return batch

        consumer = ShutdownAfterOneBatchConsumer(poll_batches=[{tp: [msg]}])
        producer = FakeProducer()

        run_kafka_worker(
            shutdown_event=shutdown_event,
            predictor_instance=pred,
            health_state=state,
            consumer=consumer,
            producer=producer,
        )

        self.assertEqual(consumer.commits, 1)
        self.assertTrue(producer.flushed)
        self.assertTrue(producer.closed)
        self.assertTrue(consumer.closed)
        is_ready, body = state.readiness_status()
        self.assertFalse(is_ready)
        self.assertFalse(body["kafka_connected"])

    def test_run_worker_exits_nonzero_on_model_load_failure_and_shuts_down_otel(self) -> None:
        failing_pred = FraudPredictor(
            max_retries=1,
            initial_backoff_seconds=0.0,
            max_backoff_seconds=0.0,
            model_loader=lambda _uri: (_ for _ in ()).throw(RuntimeError("mlflow unreachable")),
        )
        mock_provider = MagicMock()

        with patch("src.worker.configure_tracing", return_value=mock_provider):
            code = run_worker(
                predictor_instance=failing_pred,
                shutdown_event=threading.Event(),
                health_host="127.0.0.1",
                health_port=0,
                install_signals=False,
            )

        self.assertEqual(code, 1)
        mock_provider.shutdown.assert_called_once()


class TestJsonLogFormatter(unittest.TestCase):
    def test_formats_structured_json_line(self) -> None:
        formatter = JsonLogFormatter(service_name="sentinal-ml-worker")
        record = logging.LogRecord(
            name="src.services.kafka_consumer",
            level=logging.INFO,
            pathname=__file__,
            lineno=1,
            msg="Processed batch",
            args=(),
            exc_info=None,
        )
        record.event = "batch_processed"
        record.valid_count = 12

        formatted = formatter.format(record)
        parsed = json.loads(formatted)
        self.assertEqual(parsed["level"], "INFO")
        self.assertEqual(parsed["service"], "sentinal-ml-worker")
        self.assertEqual(parsed["message"], "Processed batch")
        self.assertEqual(parsed["event"], "batch_processed")
        self.assertEqual(parsed["valid_count"], 12)
        self.assertIn("timestamp", parsed)


class TestOptionACleanupAndWeek1Contract(unittest.TestCase):
    def test_unused_fastapi_layer_and_dependencies_are_removed(self) -> None:
        self.assertIsNone(importlib.util.find_spec("src.main"))
        self.assertIsNone(importlib.util.find_spec("src.api"))
        self.assertIsNone(importlib.util.find_spec("fastapi"))
        self.assertIsNone(importlib.util.find_spec("prometheus_fastapi_instrumentator"))
        self.assertIsNone(importlib.util.find_spec("pydantic"))

    def test_backend_transaction_json_to_fraud_result_wire_contract(self) -> None:
        # Matches Jackson JSON serialization of sentinal_backend's Transaction entity
        java_transaction_payload = json.dumps(
            {
                "id": "2c8ec16c-3a2d-4d93-b5c1-ef66fcff89b5",
                "cardNumber": "4111111111111111",
                "userId": "user-admin-1",
                "amount": 1250.0,
                "currency": "USD",
                "merchantId": "M_8821",
                "features": _valid_features(0.15),
                "status": "PENDING",
                "failureReason": None,
                "createdAt": "2026-12-27T23:30:00",
                "version": 0,
            }
        ).encode("utf-8")

        tp = FakeTopicPartition("transactions", 5)
        msg = FakeKafkaMessage(
            topic="transactions",
            partition=5,
            offset=100,
            key=b"4111111111111111",
            value=java_transaction_payload,
            headers=[("traceparent", b"00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01")],
        )

        model = FakeXGBModel(predictions=[1], probabilities=[[0.07, 0.93]])
        pred = FraudPredictor(
            max_retries=1,
            initial_backoff_seconds=0.0,
            max_backoff_seconds=0.0,
            model_loader=lambda _uri: model,
        )
        pred.ensure_loaded()
        consumer = FakeConsumer()
        producer = FakeProducer()

        ok = process_batch(
            msg_pack={tp: [msg]},
            consumer=consumer,
            producer=producer,
            predictor_instance=pred,
            results_topic="fraud_results",
            dlt_topic="transactions.DLT",
            produce_timeout_seconds=5.0,
        )

        self.assertTrue(ok)
        self.assertEqual(len(producer.sent), 1)
        result_record = producer.sent[0]
        self.assertEqual(result_record["topic"], "fraud_results")
        self.assertEqual(result_record["key"], b"4111111111111111")

        # Verify FraudResultEvent wire contract consumed by Spring FraudResultConsumer
        result_body = json.loads(result_record["value"].decode("utf-8"))
        self.assertEqual(set(result_body.keys()), {"transactionId", "is_fraud", "confidence"})
        self.assertEqual(result_body["transactionId"], "2c8ec16c-3a2d-4d93-b5c1-ef66fcff89b5")
        self.assertIn(result_body["is_fraud"], (0, 1))
        self.assertGreaterEqual(result_body["confidence"], 0.0)
        self.assertLessEqual(result_body["confidence"], 1.0)

        header_map = {k: v.decode("utf-8") for k, v in result_record["headers"]}
        self.assertIn("traceparent", header_map)
        self.assertIn("4bf92f3577b34da6a3ce929d0e0e4736", header_map["traceparent"])


if __name__ == "__main__":
    unittest.main()
