"""Prompt list loader (JSON / CSV) for structured sign-language data collection."""

from __future__ import annotations

import csv
from dataclasses import dataclass
import json
from pathlib import Path


@dataclass(frozen=True, slots=True)
class PromptSentence:
    """One target sentence in a data-collection prompt list."""

    sentence_id: str
    sentence_text: str
    gloss: str | None = None

    def display_label(self) -> str:
        if self.gloss:
            return f"{self.sentence_id} | {self.gloss} | {self.sentence_text}"
        return f"{self.sentence_id} | {self.sentence_text}"


def load_prompt_list(path: Path) -> list[PromptSentence]:
    """Load target sentences from a .json or .csv prompt file.

    JSON format: list of objects with `sentence_id` (or `id`), `sentence_text`
    (or `text`), and optional `gloss`.
    CSV format: header row with `sentence_id`, `sentence_text`, and optional `gloss`.
    """
    source = Path(path)
    if not source.is_file():
        raise FileNotFoundError(f"Prompt file not found: {source}")

    suffix = source.suffix.lower()
    if suffix == ".json":
        raw = json.loads(source.read_text(encoding="utf-8"))
        if not isinstance(raw, list):
            raise ValueError("JSON prompt file must contain a top-level list")
        prompts: list[PromptSentence] = []
        for idx, item in enumerate(raw):
            if not isinstance(item, dict):
                raise ValueError(f"Prompt entry at index {idx} must be an object")
            sid = str(item.get("sentence_id") or item.get("id") or "").strip()
            text = str(item.get("sentence_text") or item.get("text") or "").strip()
            gloss_raw = item.get("gloss")
            gloss = str(gloss_raw).strip() if gloss_raw is not None else ""
            if not sid or not text:
                raise ValueError(
                    f"Prompt entry at index {idx} requires non-empty sentence_id and sentence_text"
                )
            prompts.append(
                PromptSentence(
                    sentence_id=sid,
                    sentence_text=text,
                    gloss=gloss or None,
                )
            )
        return prompts

    if suffix == ".csv":
        with source.open("r", encoding="utf-8-sig", newline="") as f:
            reader = csv.DictReader(f)
            prompts = []
            for idx, row in enumerate(reader, start=1):
                sid = (row.get("sentence_id") or row.get("id") or "").strip()
                text = (row.get("sentence_text") or row.get("text") or "").strip()
                gloss = (row.get("gloss") or "").strip()
                if not sid or not text:
                    raise ValueError(
                        f"CSV prompt row {idx} requires non-empty sentence_id and sentence_text"
                    )
                prompts.append(
                    PromptSentence(
                        sentence_id=sid,
                        sentence_text=text,
                        gloss=gloss or None,
                    )
                )
            return prompts

    raise ValueError(f"Unsupported prompt file format '{source.suffix}'; use .json or .csv")
