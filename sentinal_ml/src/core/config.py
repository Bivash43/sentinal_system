import os
from pathlib import Path

from dotenv import load_dotenv

load_dotenv()


def _get_int_env(name: str, default: int, *, minimum: int = 1) -> int:
    raw = os.getenv(name)
    value = default if raw is None or not raw.strip() else int(raw)
    if value < minimum:
        raise ValueError(f"Environment variable {name} must be >= {minimum}, got {value}")
    return value


def _get_float_env(name: str, default: float, *, minimum: float = 0.0) -> float:
    raw = os.getenv(name)
    value = default if raw is None or not raw.strip() else float(raw)
    if value < minimum:
        raise ValueError(f"Environment variable {name} must be >= {minimum}, got {value}")
    return value


class Settings:
    PROJECT_NAME: str = os.getenv("PROJECT_NAME", "Sentinal AI")
    SERVICE_NAME: str = os.getenv("OTEL_SERVICE_NAME", "sentinal-ml-worker")

    # Logging
    LOG_LEVEL: str = os.getenv("LOG_LEVEL", "INFO").upper()
    LOG_FORMAT: str = os.getenv("LOG_FORMAT", "json").lower()

    # Legacy fallback model path
    DEFAULT_MODEL_PATH: str = os.path.join(
        Path(__file__).resolve().parent.parent.parent, "models", "sentinel_model.joblib"
    )
    MODEL_PATH: str = os.getenv("MODEL_PATH", DEFAULT_MODEL_PATH)

    # MLflow Configs
    MLFLOW_TRACKING_URI: str = os.getenv("MLFLOW_TRACKING_URI", "http://localhost:5000")
    MLFLOW_MODEL_NAME: str = os.getenv("MLFLOW_MODEL_NAME", "Sentinal_Fraud_Model")
    MODEL_STAGE: str = os.getenv("MODEL_STAGE", "Production")
    MODEL_LOAD_MAX_RETRIES: int = _get_int_env("MODEL_LOAD_MAX_RETRIES", 10, minimum=1)
    MODEL_LOAD_INITIAL_BACKOFF_SECONDS: float = _get_float_env(
        "MODEL_LOAD_INITIAL_BACKOFF_SECONDS", 2.0, minimum=0.0
    )
    MODEL_LOAD_MAX_BACKOFF_SECONDS: float = _get_float_env(
        "MODEL_LOAD_MAX_BACKOFF_SECONDS", 30.0, minimum=0.0
    )

    # OpenTelemetry Configs
    OTEL_EXPORTER_OTLP_ENDPOINT: str = os.getenv("OTEL_EXPORTER_OTLP_ENDPOINT", "http://localhost:4318/v1/traces")

    # Kafka Configs
    KAFKA_SERVERS: str = os.getenv("KAFKA_BOOTSTRAP_SERVERS", "localhost:9092")
    TOPIC_TRANSACTIONS: str = os.getenv("KAFKA_TRANSACTIONS_TOPIC", "transactions")
    TOPIC_TRANSACTIONS_DLT: str = os.getenv("KAFKA_TRANSACTIONS_DLT_TOPIC", f"{TOPIC_TRANSACTIONS}.DLT")
    TOPIC_RESULTS: str = os.getenv("KAFKA_RESULTS_TOPIC", "fraud_results")
    CONSUMER_GROUP: str = os.getenv("KAFKA_CONSUMER_GROUP_ID", "sentinal-group")
    KAFKA_POLL_TIMEOUT_MS: int = _get_int_env("KAFKA_POLL_TIMEOUT_MS", 1000, minimum=100)
    KAFKA_MAX_POLL_RECORDS: int = _get_int_env("KAFKA_MAX_POLL_RECORDS", 500, minimum=1)
    KAFKA_PRODUCE_TIMEOUT_SECONDS: float = _get_float_env("KAFKA_PRODUCE_TIMEOUT_SECONDS", 10.0, minimum=0.1)
    KAFKA_CONNECT_MAX_RETRIES: int = _get_int_env("KAFKA_CONNECT_MAX_RETRIES", 10, minimum=1)
    KAFKA_CONNECT_INITIAL_BACKOFF_SECONDS: float = _get_float_env(
        "KAFKA_CONNECT_INITIAL_BACKOFF_SECONDS", 2.0, minimum=0.0
    )
    KAFKA_CONNECT_MAX_BACKOFF_SECONDS: float = _get_float_env(
        "KAFKA_CONNECT_MAX_BACKOFF_SECONDS", 30.0, minimum=0.0
    )
    KAFKA_ERROR_BACKOFF_SECONDS: float = _get_float_env("KAFKA_ERROR_BACKOFF_SECONDS", 2.0, minimum=0.0)

    # Lightweight Health & Metrics HTTP Server Configs
    HEALTH_SERVER_HOST: str = os.getenv("HEALTH_SERVER_HOST", "0.0.0.0")
    HEALTH_SERVER_PORT: int = _get_int_env("HEALTH_SERVER_PORT", 8000, minimum=1)

    # Backend API + Auth config (used by test/utility scripts)
    BACKEND_BASE_URL: str = os.getenv("BACKEND_BASE_URL", "http://localhost:8080")
    BACKEND_LOGIN_PATH: str = os.getenv("BACKEND_LOGIN_PATH", "/api/auth/login")
    BACKEND_ANALYZE_PATH: str = os.getenv("BACKEND_ANALYZE_PATH", "/api/transactions/analyze")
    BACKEND_USERNAME: str = os.getenv("BACKEND_USERNAME", "admin")
    BACKEND_PASSWORD: str = os.getenv("BACKEND_PASSWORD", "change-me-admin")

    @property
    def kafka_bootstrap_servers(self) -> list[str]:
        servers = [server.strip() for server in self.KAFKA_SERVERS.split(",") if server.strip()]
        return servers or ["localhost:9092"]


settings = Settings()
