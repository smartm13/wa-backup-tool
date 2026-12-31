"""Storage provider registry & factory for reconstructing providers on job resume."""

from __future__ import annotations

import json
from typing import Any

from .base import StorageProvider, StorageProviderError
from .gdrive_rclone import GoogleDriveRcloneProvider
from .local import LocalFileSystemProvider


def build_provider(provider_type: str, config_json: str | dict[str, Any]) -> StorageProvider:
    cfg = json.loads(config_json) if isinstance(config_json, str) else config_json
    if provider_type == "local":
        return LocalFileSystemProvider(root_hint=cfg.get("root_hint", ""))
    if provider_type == "gdrive":
        # Upgrade legacy 16M chunk default to 64M on resume for better Wi-Fi throughput
        chunk_size = cfg.get("chunk_size", "64M")
        if chunk_size == "16M":
            chunk_size = "64M"
        return GoogleDriveRcloneProvider(
            remote_name=cfg["remote_name"],
            chunk_size=chunk_size,
            retries=int(cfg.get("retries", 5)),
            low_level_retries=int(cfg.get("low_level_retries", 10)),
        )
    raise ValueError(f"Unsupported storage provider type: {provider_type!r}")


__all__ = [
    "StorageProvider",
    "StorageProviderError",
    "LocalFileSystemProvider",
    "GoogleDriveRcloneProvider",
    "build_provider",
]
