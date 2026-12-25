import logging
import math
import threading
import time
from collections.abc import Callable, Sequence
from typing import Any, TypedDict

import mlflow
import mlflow.xgboost
import pandas as pd

from src.core.config import settings
from src.core.metrics import MODEL_LOADED, WORKER_ERRORS_TOTAL

logger = logging.getLogger(__name__)

# These MUST match the exact order and column names used during XGBoost training.
FEATURE_NAMES: tuple[str, ...] = (
    "V1",
    "V2",
    "V3",
    "V4",
    "V5",
    "V6",
    "V7",
    "V8",
    "V9",
    "V10",
    "V11",
    "V12",
    "V13",
    "V14",
    "V15",
    "V16",
    "V17",
    "V18",
    "V19",
    "V20",
    "V21",
    "V22",
    "V23",
    "V24",
    "V25",
    "V26",
    "V27",
    "V28",
    "normAmount",
    "normTime",
)
EXPECTED_FEATURE_COUNT = len(FEATURE_NAMES)


class PredictionResult(TypedDict):
    is_fraud: int
    confidence: float


class ModelLoadError(RuntimeError):
    """Raised when the fraud detection model cannot be loaded from MLflow."""


class FraudPredictor:
    """Lazy, thread-safe MLflow XGBoost predictor with exponential backoff retries."""

    def __init__(
        self,
        *,
        tracking_uri: str | None = None,
        model_name: str | None = None,
        model_stage: str | None = None,
        max_retries: int | None = None,
        initial_backoff_seconds: float | None = None,
        max_backoff_seconds: float | None = None,
        model_loader: Callable[[str], Any] | None = None,
    ) -> None:
        self._tracking_uri = tracking_uri if tracking_uri is not None else settings.MLFLOW_TRACKING_URI
        self._model_name = model_name if model_name is not None else settings.MLFLOW_MODEL_NAME
        self._model_stage = model_stage if model_stage is not None else settings.MODEL_STAGE
        self._max_retries = max_retries if max_retries is not None else settings.MODEL_LOAD_MAX_RETRIES
        self._initial_backoff_seconds = (
            initial_backoff_seconds
            if initial_backoff_seconds is not None
            else settings.MODEL_LOAD_INITIAL_BACKOFF_SECONDS
        )
        self._max_backoff_seconds = (
            max_backoff_seconds if max_backoff_seconds is not None else settings.MODEL_LOAD_MAX_BACKOFF_SECONDS
        )
        self._model_loader = model_loader

        self._lock = threading.Lock()
        self._model: Any | None = None
        self._last_error: str | None = None
        self.feature_names: list[str] = list(FEATURE_NAMES)

        if self._max_retries < 1:
            raise ValueError(f"max_retries must be >= 1, got {self._max_retries}")

    @property
    def model_uri(self) -> str:
        return f"models:/{self._model_name}/{self._model_stage}"

    @property
    def is_ready(self) -> bool:
        return self._model is not None

    @property
    def last_error(self) -> str | None:
        return self._last_error

    def _load_from_registry(self) -> Any:
        if self._model_loader is not None:
            return self._model_loader(self.model_uri)
        mlflow.set_tracking_uri(self._tracking_uri)
        return mlflow.xgboost.load_model(self.model_uri)

    def ensure_loaded(self, stop_event: threading.Event | None = None) -> Any:
        """Lazily load the model from MLflow with bounded exponential backoff retries."""
        if self._model is not None:
            return self._model

        with self._lock:
            if self._model is not None:
                return self._model

            for attempt in range(1, self._max_retries + 1):
                if stop_event is not None and stop_event.is_set():
                    self._last_error = "Model loading aborted due to shutdown signal"
                    raise ModelLoadError(self._last_error)

                logger.info(
                    "Loading fraud model from MLflow",
                    extra={
                        "event": "model_load_attempt",
                        "model_uri": self.model_uri,
                        "tracking_uri": self._tracking_uri,
                        "attempt": attempt,
                        "max_retries": self._max_retries,
                    },
                )

                try:
                    loaded_model = self._load_from_registry()
                    self._model = loaded_model
                    self._last_error = None
                    MODEL_LOADED.set(1)
                    logger.info(
                        "Fraud model loaded successfully",
                        extra={
                            "event": "model_load_success",
                            "model_uri": self.model_uri,
                            "attempt": attempt,
                        },
                    )
                    return loaded_model
                except Exception as exc:
                    self._last_error = f"{type(exc).__name__}: {exc}"
                    MODEL_LOADED.set(0)
                    WORKER_ERRORS_TOTAL.labels(stage="model_load").inc()

                    if attempt >= self._max_retries:
                        logger.error(
                            "Exhausted retries loading fraud model from MLflow",
                            extra={
                                "event": "model_load_failed",
                                "model_uri": self.model_uri,
                                "attempt": attempt,
                                "max_retries": self._max_retries,
                                "error": self._last_error,
                            },
                            exc_info=True,
                        )
                        raise ModelLoadError(
                            f"Failed to load MLflow model {self.model_uri} after {attempt} attempt(s): {exc}"
                        ) from exc

                    delay = min(
                        self._initial_backoff_seconds * (2 ** (attempt - 1)),
                        self._max_backoff_seconds,
                    )
                    logger.warning(
                        "Failed to load fraud model; retrying after backoff",
                        extra={
                            "event": "model_load_retry",
                            "model_uri": self.model_uri,
                            "attempt": attempt,
                            "max_retries": self._max_retries,
                            "retry_in_seconds": delay,
                            "error": self._last_error,
                        },
                    )

                    if stop_event is not None:
                        if stop_event.wait(delay):
                            self._last_error = "Model loading aborted due to shutdown signal"
                            raise ModelLoadError(self._last_error) from exc
                    elif delay > 0:
                        time.sleep(delay)

            raise ModelLoadError(f"Failed to load MLflow model {self.model_uri}")

    def predict(self, batch_features: Sequence[Sequence[float]]) -> list[PredictionResult]:
        """Run vectorized fraud scoring on a 2D batch of 30-feature transaction vectors."""
        if not batch_features:
            return []

        for idx, row in enumerate(batch_features):
            if len(row) != EXPECTED_FEATURE_COUNT:
                raise ValueError(
                    f"Row {idx} expected {EXPECTED_FEATURE_COUNT} features, got {len(row)}"
                )

        model = self.ensure_loaded()
        input_df = pd.DataFrame(batch_features, columns=self.feature_names)

        predictions = model.predict(input_df)
        probabilities = model.predict_proba(input_df)

        results: list[PredictionResult] = []
        for i in range(len(predictions)):
            raw_confidence = float(max(probabilities[i]))
            if not math.isfinite(raw_confidence):
                raise ValueError(f"Model produced non-finite confidence score at batch index {i}: {raw_confidence}")
            confidence = min(1.0, max(0.0, raw_confidence))
            results.append(
                {
                    "is_fraud": 1 if int(predictions[i]) == 1 else 0,
                    "confidence": confidence,
                }
            )

        return results


# Module-level singleton is strictly lazy; no MLflow network call happens at import time.
predictor = FraudPredictor()
