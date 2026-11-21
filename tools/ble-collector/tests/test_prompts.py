"""Tests for JSON and CSV sentence prompt list loading."""

from __future__ import annotations

import json
from pathlib import Path

import pytest

from sawt_ble_collector.prompts import PromptSentence, load_prompt_list


def test_load_json_prompt_list(tmp_path: Path) -> None:
    prompt_file = tmp_path / "sentences.json"
    prompt_file.write_text(
        json.dumps(
            [
                {
                    "sentence_id": "esl-001",
                    "gloss": "SALAM_ALAYKUM",
                    "sentence_text": "السلام عليكم",
                },
                {
                    "id": "esl-002",
                    "text": "صباح الخير",
                },
            ],
            ensure_ascii=False,
        ),
        encoding="utf-8",
    )

    prompts = load_prompt_list(prompt_file)
    assert prompts == [
        PromptSentence("esl-001", "السلام عليكم", "SALAM_ALAYKUM"),
        PromptSentence("esl-002", "صباح الخير", None),
    ]


def test_load_csv_prompt_list(tmp_path: Path) -> None:
    prompt_file = tmp_path / "sentences.csv"
    prompt_file.write_text(
        "sentence_id,gloss,sentence_text\nesl-001,SALAM,السلام عليكم\n",
        encoding="utf-8",
    )

    prompts = load_prompt_list(prompt_file)
    assert prompts == [PromptSentence("esl-001", "السلام عليكم", "SALAM")]


def test_load_prompt_list_rejects_unsupported_extension(tmp_path: Path) -> None:
    bad = tmp_path / "sentences.txt"
    bad.write_text("hello", encoding="utf-8")
    with pytest.raises(ValueError, match="Unsupported prompt file format"):
        load_prompt_list(bad)
