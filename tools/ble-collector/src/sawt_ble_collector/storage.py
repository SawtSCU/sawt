"""Session directory writer for CSV IMU packets and honest session metadata.

This module intentionally does not collect or store participant names or other
direct personal identifiers.
"""

from __future__ import annotations

import csv
from dataclasses import dataclass
from datetime import datetime, timezone
import json
from pathlib import Path
import re
from typing import Literal, TextIO
import uuid

from sawt_ble_collector.protocol import (
    CONTRACT_VERSION,
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
)

DATA_FILENAME = "imu_packets.csv"
METADATA_FILENAME = "metadata.json"
INDEX_FILENAME = "index.csv"

OrganizeBy = Literal["flat", "sentence", "dataset"]
QualityStatus = Literal["valid", "discarded"]
_UNSAFE_FILENAME_RE = re.compile(r"[^A-Za-z0-9._-]+")
_TAKE_DIR_RE = re.compile(r"(?:^|_)take-(\d+)(?:_|$)")

INDEX_COLUMNS: tuple[str, ...] = (
    "session_dir",
    "data_file",
    "sentence_id",
    "gloss",
    "sentence_text",
    "participant_code",
    "wearing_session",
    "take",
    "quality_status",
    "packets_received",
    "malformed_packets_dropped",
    "simulated",
    "session_start_utc",
    "session_end_utc",
)

CSV_COLUMNS: tuple[str, ...] = (
    "host_receive_utc",
    "host_receive_monotonic_ns",
    "accel_x_mg",
    "accel_y_mg",
    "accel_z_mg",
    "gyro_x_deci_dps",
    "gyro_y_deci_dps",
    "gyro_z_deci_dps",
    "accel_x_g",
    "accel_y_g",
    "accel_z_g",
    "gyro_x_dps",
    "gyro_y_dps",
    "gyro_z_dps",
)

MODALITY_NOTE = (
    "IMU-only prototype stream (6-axis accelerometer + gyroscope). "
    "sEMG BLE format is not yet specified and is not collected."
)
TIMING_NOTE = (
    "Timestamps (host_receive_utc, host_receive_monotonic_ns) are host-side BLE "
    "notification receive times, NOT sensor sample times. Current firmware packets "
    "contain no device timestamp or sequence number; exact sample timing and "
    "packet loss cannot be determined."
)


def utc_now_iso() -> str:
    """Return the current UTC time as an ISO-8601 string with Z suffix."""
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


@dataclass(frozen=True, slots=True)
class SigningLabel:
    """Optional sentence/sign annotation relating a recording to what was signed.

    participant_code and wearing_session use anonymous codes (e.g. P01, W01)
    and never participant names or direct personal identifiers.
    """

    sentence_text: str | None = None
    sentence_id: str | None = None
    gloss: str | None = None
    participant_code: str | None = None
    wearing_session: str | None = None
    take: int | None = None

    @classmethod
    def from_inputs(
        cls,
        *,
        sentence_text: str | None = None,
        sentence_id: str | None = None,
        gloss: str | None = None,
        participant_code: str | None = None,
        wearing_session: str | None = None,
        take: int | None = None,
    ) -> SigningLabel | None:
        """Normalize whitespace and return None if all fields are empty."""
        norm_text = sentence_text.strip() if sentence_text else None
        norm_id = sentence_id.strip() if sentence_id else None
        norm_gloss = gloss.strip() if gloss else None
        norm_participant = participant_code.strip() if participant_code else None
        norm_wearing = wearing_session.strip() if wearing_session else None
        if take is not None and take <= 0:
            raise ValueError("take must be a positive integer")
        if not any(
            (
                norm_text,
                norm_id,
                norm_gloss,
                norm_participant,
                norm_wearing,
                take is not None,
            )
        ):
            return None
        return cls(
            sentence_text=norm_text or None,
            sentence_id=norm_id or None,
            gloss=norm_gloss or None,
            participant_code=norm_participant or None,
            wearing_session=norm_wearing or None,
            take=take,
        )

    def to_dict(self) -> dict[str, str | int | None]:
        return {
            "sentence_id": self.sentence_id,
            "sentence_text": self.sentence_text,
            "gloss": self.gloss,
            "participant_code": self.participant_code,
            "wearing_session": self.wearing_session,
            "take": self.take,
        }


def sanitize_name_component(value: str, *, fallback: str = "sample") -> str:
    """Convert an arbitrary label into a safe, portable folder/file name segment."""
    cleaned = _UNSAFE_FILENAME_RE.sub("_", value.strip()).strip("._-")
    return cleaned or fallback


def _participant_wearing_segment(signing_label: SigningLabel | None) -> str:
    if signing_label is None:
        return "session"
    p = (
        sanitize_name_component(signing_label.participant_code)
        if signing_label.participant_code
        else None
    )
    w = (
        sanitize_name_component(signing_label.wearing_session)
        if signing_label.wearing_session
        else None
    )
    if p and w:
        return f"{p}_{w}"
    return p or w or "session"


def resolve_target_parent(
    output_root: Path,
    *,
    organize_by: OrganizeBy,
    signing_label: SigningLabel | None,
) -> Path:
    """Resolve the parent directory where the session folder will be created."""
    base_root = Path(output_root)
    if organize_by == "flat":
        return base_root

    group_raw = (
        signing_label.sentence_id or signing_label.gloss
        if signing_label is not None
        else None
    )
    sentence_dir = (
        sanitize_name_component(group_raw, fallback="unlabeled")
        if group_raw
        else "unlabeled"
    )
    if organize_by == "sentence":
        return base_root / sentence_dir

    if organize_by == "dataset":
        pw_dir = _participant_wearing_segment(signing_label)
        return base_root / sentence_dir / pw_dir

    raise ValueError("organize_by must be 'flat', 'sentence', or 'dataset'")


def next_take_number(
    output_root: Path,
    *,
    sentence_id: str | None = None,
    gloss: str | None = None,
    participant_code: str | None = None,
    wearing_session: str | None = None,
    organize_by: OrganizeBy = "dataset",
) -> int:
    """Return the next 1-based Take # for the given sentence/participant/wearing group."""
    probe_label = SigningLabel.from_inputs(
        sentence_id=sentence_id,
        gloss=gloss,
        participant_code=participant_code,
        wearing_session=wearing_session,
    )
    target_parent = resolve_target_parent(
        output_root, organize_by=organize_by, signing_label=probe_label
    )
    if not target_parent.is_dir():
        return 1

    max_take = 0
    for child in target_parent.iterdir():
        if not child.is_dir():
            continue
        meta_path = child / METADATA_FILENAME
        if meta_path.is_file():
            try:
                meta = json.loads(meta_path.read_text(encoding="utf-8"))
                lbl = meta.get("signing_label") or {}
                take_val = lbl.get("take")
                if isinstance(take_val, int) and take_val > max_take:
                    max_take = take_val
                    continue
            except Exception:  # noqa: BLE001 - fall back to folder name parsing
                pass
        match = _TAKE_DIR_RE.search(child.name)
        if match:
            max_take = max(max_take, int(match.group(1)))

    return max_take + 1


def build_session_names(
    *,
    started_at: datetime,
    short_id: str,
    sample_name: str | None = None,
    signing_label: SigningLabel | None = None,
    organize_by: OrganizeBy = "flat",
) -> tuple[str, str]:
    """Build (folder_name, csv_filename) using the data-collection naming convention."""
    stamp = started_at.strftime("%Y%m%dT%H%M%SZ")

    if sample_name and sample_name.strip():
        base = sanitize_name_component(sample_name, fallback="sample")
        return base, f"{base}_imu.csv"

    if organize_by == "dataset" and signing_label is not None:
        take_str = (
            f"take-{signing_label.take:02d}"
            if signing_label.take is not None
            else "take-01"
        )
        csv_parts: list[str] = []
        if signing_label.sentence_id:
            csv_parts.append(sanitize_name_component(signing_label.sentence_id))
        elif signing_label.gloss:
            csv_parts.append(sanitize_name_component(signing_label.gloss))
        pw = _participant_wearing_segment(signing_label)
        if pw != "session":
            csv_parts.append(pw)
        csv_parts.append(take_str)
        csv_stem = "_".join(csv_parts)
        return f"{take_str}_{stamp}_{short_id}", f"{csv_stem}_imu.csv"

    parts: list[str] = []
    if signing_label is not None:
        if signing_label.sentence_id:
            parts.append(sanitize_name_component(signing_label.sentence_id))
        if signing_label.gloss:
            parts.append(sanitize_name_component(signing_label.gloss))
        if signing_label.participant_code:
            parts.append(sanitize_name_component(signing_label.participant_code))
        if signing_label.wearing_session:
            parts.append(sanitize_name_component(signing_label.wearing_session))
        if signing_label.take is not None:
            parts.append(f"take-{signing_label.take:02d}")

    if parts:
        stem = "_".join(parts)
        return f"{stem}_{stamp}_{short_id}", f"{stem}_{stamp}_imu.csv"

    return f"session_{stamp}_{short_id}", DATA_FILENAME


def _allocate_unique_dir(parent_dir: Path, folder_name: str) -> Path:
    """Create a unique session directory under parent_dir without overwriting."""
    parent_dir.mkdir(parents=True, exist_ok=True)
    candidate = parent_dir / folder_name
    if not candidate.exists():
        candidate.mkdir(parents=False, exist_ok=False)
        return candidate

    suffix = 2
    while True:
        numbered = parent_dir / f"{folder_name}_{suffix:02d}"
        if not numbered.exists():
            numbered.mkdir(parents=False, exist_ok=False)
            return numbered
        suffix += 1


def _find_index_root(session_dir: Path, output_root: Path | None) -> Path | None:
    if output_root is not None:
        return Path(output_root)
    resolved = Path(session_dir).resolve()
    for ancestor in (resolved.parent, resolved.parent.parent, resolved.parent.parent.parent):
        if (ancestor / INDEX_FILENAME).is_file():
            return ancestor
    return None


def upsert_index_row(
    output_root: Path,
    session_dir: Path,
    metadata: dict[str, object],
) -> Path:
    """Insert or update one row for session_dir in <output_root>/index.csv."""
    root = Path(output_root)
    root.mkdir(parents=True, exist_ok=True)
    index_path = root / INDEX_FILENAME

    try:
        rel_dir = Path(session_dir).resolve().relative_to(root.resolve()).as_posix()
    except ValueError:
        rel_dir = Path(session_dir).as_posix()

    label = metadata.get("signing_label")
    label_dict = label if isinstance(label, dict) else {}

    new_row: dict[str, str] = {
        "session_dir": rel_dir,
        "data_file": str(metadata.get("data_file") or ""),
        "sentence_id": str(label_dict.get("sentence_id") or ""),
        "gloss": str(label_dict.get("gloss") or ""),
        "sentence_text": str(label_dict.get("sentence_text") or ""),
        "participant_code": str(label_dict.get("participant_code") or ""),
        "wearing_session": str(label_dict.get("wearing_session") or ""),
        "take": str(label_dict.get("take") if label_dict.get("take") is not None else ""),
        "quality_status": str(metadata.get("quality_status") or "valid"),
        "packets_received": str(metadata.get("packets_received") or 0),
        "malformed_packets_dropped": str(metadata.get("malformed_packets_dropped") or 0),
        "simulated": str(bool(metadata.get("simulated", False))).lower(),
        "session_start_utc": str(metadata.get("session_start_utc") or ""),
        "session_end_utc": str(metadata.get("session_end_utc") or ""),
    }

    rows: list[dict[str, str]] = []
    replaced = False
    if index_path.is_file():
        with index_path.open("r", encoding="utf-8-sig", newline="") as f:
            reader = csv.DictReader(f)
            for existing in reader:
                row_clean = {col: existing.get(col, "") for col in INDEX_COLUMNS}
                if row_clean["session_dir"] == rel_dir:
                    rows.append(new_row)
                    replaced = True
                else:
                    rows.append(row_clean)

    if not replaced:
        rows.append(new_row)

    with index_path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=INDEX_COLUMNS)
        writer.writeheader()
        writer.writerows(rows)

    return index_path


def update_session_label(
    session_dir: Path,
    label: SigningLabel,
    *,
    output_root: Path | None = None,
) -> dict[str, object]:
    """Attach or update the signing_label in an existing session's metadata.json."""
    metadata_path = Path(session_dir) / METADATA_FILENAME
    if not metadata_path.is_file():
        raise FileNotFoundError(f"Session metadata not found: {metadata_path}")

    metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
    metadata["signing_label"] = label.to_dict()
    metadata_path.write_text(
        json.dumps(metadata, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    index_root = _find_index_root(Path(session_dir), output_root)
    if index_root is not None:
        upsert_index_row(index_root, Path(session_dir), metadata)
    return metadata


def update_session_quality(
    session_dir: Path,
    quality_status: QualityStatus,
    *,
    output_root: Path | None = None,
) -> dict[str, object]:
    """Update quality_status ('valid' or 'discarded') in metadata.json and index.csv."""
    if quality_status not in ("valid", "discarded"):
        raise ValueError("quality_status must be 'valid' or 'discarded'")

    metadata_path = Path(session_dir) / METADATA_FILENAME
    if not metadata_path.is_file():
        raise FileNotFoundError(f"Session metadata not found: {metadata_path}")

    metadata = json.loads(metadata_path.read_text(encoding="utf-8"))
    metadata["quality_status"] = quality_status
    metadata_path.write_text(
        json.dumps(metadata, indent=2, ensure_ascii=False) + "\n",
        encoding="utf-8",
    )
    index_root = _find_index_root(Path(session_dir), output_root)
    if index_root is not None:
        upsert_index_row(index_root, Path(session_dir), metadata)
    return metadata


class SessionWriter:
    """Writes received IMU packets to CSV and finalizes session metadata on close.

    Safe to use as a context manager; calling close() multiple times is a no-op.
    """

    def __init__(
        self,
        output_root: Path,
        *,
        service_uuid: str,
        characteristic_uuid: str,
        device_name: str | None = None,
        device_address: str | None = None,
        firmware_version: str | None = None,
        contract_version: str = CONTRACT_VERSION,
        simulated: bool = False,
        signing_label: SigningLabel | None = None,
        sample_name: str | None = None,
        organize_by: OrganizeBy = "flat",
        quality_status: QualityStatus = "valid",
        flush_every: int = 10,
    ) -> None:
        if organize_by not in ("flat", "sentence", "dataset"):
            raise ValueError("organize_by must be 'flat', 'sentence', or 'dataset'")
        if quality_status not in ("valid", "discarded"):
            raise ValueError("quality_status must be 'valid' or 'discarded'")

        self.output_root = Path(output_root)
        self.started_at = datetime.now(timezone.utc)
        self.session_start_utc = self.started_at.isoformat().replace("+00:00", "Z")
        self.session_end_utc: str | None = None

        short_id = uuid.uuid4().hex[:8]
        folder_name, csv_filename = build_session_names(
            started_at=self.started_at,
            short_id=short_id,
            sample_name=sample_name,
            signing_label=signing_label,
            organize_by=organize_by,
        )

        target_parent = resolve_target_parent(
            self.output_root,
            organize_by=organize_by,
            signing_label=signing_label,
        )

        self.session_dir = _allocate_unique_dir(target_parent, folder_name)
        self.data_filename = csv_filename
        self.csv_path = self.session_dir / csv_filename
        self.metadata_path = self.session_dir / METADATA_FILENAME
        self.organize_by = organize_by
        self.quality_status: QualityStatus = quality_status
        self.sample_name = sample_name.strip() if sample_name and sample_name.strip() else None

        self.service_uuid = service_uuid
        self.characteristic_uuid = characteristic_uuid
        self.device_name = device_name
        self.device_address = device_address
        self.firmware_version = firmware_version
        self.contract_version = contract_version
        self.simulated = simulated
        self.signing_label = signing_label
        self._flush_every = max(1, flush_every)

        self.packets_received = 0
        self.malformed_packets_dropped = 0
        self._closed = False

        self._csv_file: TextIO = self.csv_path.open("w", encoding="utf-8", newline="")
        self._writer = csv.writer(self._csv_file)
        self._writer.writerow(CSV_COLUMNS)
        self._csv_file.flush()

    def write_sample(
        self,
        sample: ImuSample,
        *,
        host_receive_utc: str,
        host_receive_monotonic_ns: int,
    ) -> None:
        """Append one decoded IMU packet with its host-side receive timestamps."""
        if self._closed:
            raise RuntimeError("Cannot write to a closed SessionWriter")

        self._writer.writerow(
            (
                host_receive_utc,
                host_receive_monotonic_ns,
                sample.accel_x_mg,
                sample.accel_y_mg,
                sample.accel_z_mg,
                sample.gyro_x_deci_dps,
                sample.gyro_y_deci_dps,
                sample.gyro_z_deci_dps,
                f"{sample.accel_x_g:.6f}",
                f"{sample.accel_y_g:.6f}",
                f"{sample.accel_z_g:.6f}",
                f"{sample.gyro_x_dps:.3f}",
                f"{sample.gyro_y_dps:.3f}",
                f"{sample.gyro_z_dps:.3f}",
            )
        )
        self.packets_received += 1
        if self.packets_received % self._flush_every == 0:
            self._csv_file.flush()

    def record_malformed_packet(self) -> None:
        """Increment the counter of malformed payloads rejected during collection."""
        self.malformed_packets_dropped += 1

    def build_metadata(self) -> dict[str, object]:
        """Build the metadata dictionary written to metadata.json."""
        device_info: dict[str, str | None] = {}
        if self.device_name is not None:
            device_info["name"] = self.device_name
        if self.device_address is not None:
            device_info["address"] = self.device_address

        return {
            "contract_version": self.contract_version,
            "modality": "imu_only",
            "modality_note": MODALITY_NOTE,
            "timing_note": TIMING_NOTE,
            "simulated": self.simulated,
            "service_uuid": self.service_uuid,
            "characteristic_uuid": self.characteristic_uuid,
            "device": device_info,
            "firmware_version": self.firmware_version,
            "session_start_utc": self.session_start_utc,
            "session_end_utc": self.session_end_utc,
            "packets_received": self.packets_received,
            "malformed_packets_dropped": self.malformed_packets_dropped,
            "quality_status": self.quality_status,
            "sample_name": self.sample_name,
            "organize_by": self.organize_by,
            "signing_label": (
                self.signing_label.to_dict() if self.signing_label is not None else None
            ),
            "payload_format": {
                "size_bytes": IMU_PACKET_SIZE_BYTES,
                "endianness": "little",
                "struct_format": "<6h",
                "fields": [
                    {"name": "accel_x_mg", "type": "int16", "unit": "mg"},
                    {"name": "accel_y_mg", "type": "int16", "unit": "mg"},
                    {"name": "accel_z_mg", "type": "int16", "unit": "mg"},
                    {"name": "gyro_x_deci_dps", "type": "int16", "unit": "0.1 deg/s"},
                    {"name": "gyro_y_deci_dps", "type": "int16", "unit": "0.1 deg/s"},
                    {"name": "gyro_z_deci_dps", "type": "int16", "unit": "0.1 deg/s"},
                ],
                "device_timestamp_present": False,
                "sequence_number_present": False,
            },
            "data_file": self.data_filename,
            "csv_columns": list(CSV_COLUMNS),
        }

    def close(self) -> dict[str, object]:
        """Flush/close the CSV file and write metadata.json. Idempotent."""
        if not self._closed:
            self.session_end_utc = utc_now_iso()
            try:
                self._csv_file.flush()
            finally:
                self._csv_file.close()
                self._closed = True

            metadata = self.build_metadata()
            self.metadata_path.write_text(
                json.dumps(metadata, indent=2, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
            upsert_index_row(self.output_root, self.session_dir, metadata)
            return metadata

        return self.build_metadata()

    def __enter__(self) -> SessionWriter:
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()
