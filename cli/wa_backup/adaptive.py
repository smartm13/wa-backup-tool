"""Feedback-driven adaptive concurrency controller for parallel packing and cloud transfers.

Dynamically tunes:
- Packer worker count (1..max_packers) based on queue starvation vs backpressure.
- Transfer worker count (1..max_transfers) via throughput hill-climbing + rate-limit backoff.
- Hard safety cap enforced against live free local scratch disk space.
"""

from __future__ import annotations

import os
import threading
import time
from pathlib import Path
from typing import Callable, Optional

from .scanner import check_local_space

RATE_LIMIT_MARKERS = (
    "429",
    "ratelimitexceeded",
    "userratelimitexceeded",
    "too many requests",
    "quota exceeded",
)


def is_rate_limit_message(text: str) -> bool:
    low = text.lower()
    return any(m in low for m in RATE_LIMIT_MARKERS)


class AdaptiveController:
    """Thread-safe controller gating active packer and transfer workers without killing in-flight shards."""

    def __init__(
        self,
        scratch_root: Path,
        max_shard_bytes: int,
        initial_packers: int = 1,
        max_packers: Optional[int] = None,
        initial_transfers: int = 3,
        max_transfers: int = 6,
        queue_capacity: int = 2,
        eval_interval_s: float = 20.0,
        space_checker: Optional[Callable[[str, int], Optional[int]]] = None,
        clock: Callable[[], float] = time.monotonic,
    ):
        cpu_cap = min(3, max(1, (os.cpu_count() or 4) // 2))
        self.max_packers = max(1, min(cpu_cap, max_packers if max_packers is not None else cpu_cap))
        self.max_transfers = max(1, min(8, max_transfers))
        self.queue_capacity = max(1, queue_capacity)
        self.scratch_root = scratch_root
        self.max_shard_bytes = max(max_shard_bytes, 32 * 1024 * 1024)
        self.eval_interval_s = eval_interval_s
        self._space_checker = space_checker or self._default_free_bytes
        self._clock = clock

        self._cond = threading.Condition()
        self._desired_packers = max(1, min(self.max_packers, initial_packers))
        self._desired_transfers = max(1, min(self.max_transfers, initial_transfers))
        self._active_packers = 0
        self._active_transfers = 0

        # Telemetry for the current evaluation window
        self._window_start = self._clock()
        self._window_bytes = 0
        self._window_shards = 0
        self._window_rate_limits = 0
        self._window_starve_ticks = 0
        self._window_backpressure_ticks = 0

        # Hill-climbing state for transfer workers
        self._last_throughput_bps = 0.0
        self._last_transfer_delta = 0  # +1 if we just probed up, -1 if we stepped down, 0 neutral
        self._cooldown_until = 0.0

        # Enforce disk cap immediately at startup
        self._apply_disk_cap_locked()

    @staticmethod
    def _default_free_bytes(path_str: str, _need: int) -> Optional[int]:
        sc = check_local_space(path_str, 1)
        return sc.available_bytes

    @property
    def desired_packers(self) -> int:
        with self._cond:
            return self._desired_packers

    @property
    def desired_transfers(self) -> int:
        with self._cond:
            return self._desired_transfers

    def snapshot(self) -> tuple[int, int, int, int]:
        """Return (active_packers, desired_packers, active_transfers, desired_transfers)."""
        with self._cond:
            return (
                self._active_packers,
                self._desired_packers,
                self._active_transfers,
                self._desired_transfers,
            )

    def _disk_max_total_slots(self) -> Optional[int]:
        free_b = self._space_checker(str(self.scratch_root), self.max_shard_bytes)
        if free_b is None:
            return None
        headroom = 250 * 1024 * 1024
        usable = max(0, free_b - headroom)
        # Need room for active_packers + queued + active_transfers shards on scratch disk
        return max(1, usable // self.max_shard_bytes)

    def _apply_disk_cap_locked(self) -> None:
        total_slots = self._disk_max_total_slots()
        if total_slots is None:
            return
        # Reserve at least 1 slot for a packer if possible; queue takes up to queue_capacity
        max_allowed_transfers = max(1, total_slots - 1)
        if self._desired_transfers > max_allowed_transfers:
            self._desired_transfers = max_allowed_transfers
        remaining_for_packers = max(1, total_slots - self._desired_transfers)
        if self._desired_packers > remaining_for_packers:
            self._desired_packers = remaining_for_packers

    def acquire_packer_slot(self, stop_event: threading.Event) -> bool:
        with self._cond:
            while not stop_event.is_set():
                if self._active_packers < self._desired_packers:
                    self._active_packers += 1
                    return True
                self._cond.wait(timeout=0.2)
            return False

    def release_packer_slot(self) -> None:
        with self._cond:
            self._active_packers = max(0, self._active_packers - 1)
            self._cond.notify_all()

    def acquire_transfer_slot(self, stop_event: threading.Event) -> bool:
        with self._cond:
            while not stop_event.is_set():
                if self._active_transfers < self._desired_transfers:
                    self._active_transfers += 1
                    return True
                self._cond.wait(timeout=0.2)
            return False

    def release_transfer_slot(self) -> None:
        with self._cond:
            self._active_transfers = max(0, self._active_transfers - 1)
            self._cond.notify_all()

    def notify_all(self) -> None:
        with self._cond:
            self._cond.notify_all()

    def record_starvation(self) -> None:
        """Called when a transfer worker had to wait because the pre-packed queue was empty."""
        with self._cond:
            self._window_starve_ticks += 1

    def record_backpressure(self) -> None:
        """Called when a packer had to wait because the pre-packed queue was full."""
        with self._cond:
            self._window_backpressure_ticks += 1

    def record_rate_limit(self) -> None:
        """Called on HTTP 429 / Drive rateLimitExceeded / transient throttling."""
        with self._cond:
            self._window_rate_limits += 1
            now = self._clock()
            if self._desired_transfers > 1:
                self._desired_transfers -= 1
                self._last_transfer_delta = -1
            self._cooldown_until = now + max(45.0, self.eval_interval_s * 2.5)
            self._cond.notify_all()

    def record_shard_transferred(self, raw_bytes: int) -> None:
        """Record a completed shard transfer and trigger periodic auto-scaling evaluation."""
        with self._cond:
            self._window_bytes += raw_bytes
            self._window_shards += 1
            now = self._clock()
            elapsed = now - self._window_start
            if elapsed >= self.eval_interval_s and self._window_shards >= 2:
                self._evaluate_locked(now, elapsed)

    def force_evaluate(self) -> None:
        """Trigger an immediate evaluation window (useful for timers & deterministic tests)."""
        with self._cond:
            now = self._clock()
            elapsed = max(0.001, now - self._window_start)
            self._evaluate_locked(now, elapsed)

    def _evaluate_locked(self, now: float, elapsed: float) -> None:
        throughput = self._window_bytes / max(0.001, elapsed)
        starved = self._window_starve_ticks > max(2, self._window_backpressure_ticks * 2)
        backpressured = self._window_backpressure_ticks > max(2, self._window_starve_ticks * 2)
        had_rate_limits = self._window_rate_limits > 0

        # 1. Auto-scale packer workers based on starvation vs backpressure
        if starved and self._desired_packers < self.max_packers:
            self._desired_packers += 1
        elif backpressured and self._desired_packers > 1:
            self._desired_packers -= 1

        # 2. Auto-scale transfer workers via hill-climbing (unless in rate-limit cooldown or starved)
        if not had_rate_limits and now >= self._cooldown_until and self._window_bytes > 0:
            if self._last_transfer_delta > 0:
                # We probed UP in the previous window — verify it actually gave >= 8% gain
                if self._last_throughput_bps > 0 and throughput < self._last_throughput_bps * 1.08:
                    # Plateau or regression: step back down and rest for 2 windows
                    if self._desired_transfers > 1:
                        self._desired_transfers -= 1
                    self._last_transfer_delta = -1
                    self._cooldown_until = now + (self.eval_interval_s * 2.0)
                else:
                    # Meaningful speedup! Update baseline and probe +1 again if not starved
                    self._last_throughput_bps = throughput
                    if not starved and self._desired_transfers < self.max_transfers:
                        self._desired_transfers += 1
                        self._last_transfer_delta = 1
                    else:
                        self._last_transfer_delta = 0
            else:
                # Establish baseline and probe +1 if uploaders are being fed
                self._last_throughput_bps = throughput
                if not starved and self._desired_transfers < self.max_transfers:
                    self._desired_transfers += 1
                    self._last_transfer_delta = 1
                else:
                    self._last_transfer_delta = 0

        # 3. Always re-enforce live free-disk safety cap
        self._apply_disk_cap_locked()

        # Reset telemetry window
        self._window_start = now
        self._window_bytes = 0
        self._window_shards = 0
        self._window_rate_limits = 0
        self._window_starve_ticks = 0
        self._window_backpressure_ticks = 0
        self._cond.notify_all()
