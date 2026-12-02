"""Adapt the unchanged risk evaluator's result for the Android output adapters."""

import json
import sys
from importlib import import_module

from Risk_level_algorithm import config as risk_config


def _load_evaluator():
    # The vendored evaluator imports "config" by its original top-level name.
    missing = object()
    previous = sys.modules.get("config", missing)
    sys.modules["config"] = risk_config
    try:
        return import_module("Risk_level_algorithm.hazard_evaluator").HazardEvaluator
    finally:
        if previous is missing:
            del sys.modules["config"]
        else:
            sys.modules["config"] = previous


class AndroidRiskEvaluator:
    def __init__(self):
        self._evaluator = _load_evaluator()()

    def evaluate_json(self, tracking_data):
        result = self._evaluator.evaluate(tracking_data)
        level = result["risk_level"]
        top_hazard = result["top_hazard"]
        return json.dumps({
            "level": int(level),
            "name": level.name,
            "sentence": result["tts_sentence"],
            "track_id": str(top_hazard["track_id"]) if top_hazard is not None else None,
            "hazard_type": result["hazard_type"],
            "active_track_ids": sorted(str(track_id) for track_id in result["active_track_ids"]),
            "critical_cooldown_ms": round(self._evaluator.config.critical_tts_cooldown_sec * 1000),
        }, ensure_ascii=False)
