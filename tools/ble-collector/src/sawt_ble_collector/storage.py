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
    BadPacketRecord,
    IMU_CONTRACT_VERSION,
    IMU_FRAME_HEADER_SIZE_BYTES,
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
    SEMG_BT11_FRAME_SIZE_BYTES,
    SEMG_CONTRACT_STATUS,
    SEMG_CONTRACT_VERSION,
    SEMG_PACKET_SIZE_BYTES,
    SemgSample,
)

DATA_FILENAME = "imu_packets.csv"
SEMG_DATA_FILENAME = "semg_packets.csv"
BAD_PACKETS_FILENAME = "bad_packets.jsonl"
METADATA_FILENAME = "metadata.json"
INDEX_FILENAME = "index.csv"
PERSONS_FILENAME = "persons.csv"

PERSON_GENDERS: tuple[str, ...] = ("Male", "Female")
PERSON_SIZE_CATEGORIES: tuple[str, ...] = ("Small", "Medium", "Large")
PERSON_COLUMNS: tuple[str, ...] = (
    "participant_code",
    "name",
    "gender",
    "height_cm",
    "size_category",
    "age",
    "created_at_utc",
    "updated_at_utc",
)

QualityStatus = Literal["pending", "valid", "discarded"]
FolderStructure = Literal["sentence_person_takes", "person_sentence_takes"]
FOLDER_STRUCTURE_LABELS: dict[str, FolderStructure] = {
    "Sentence > Person > Takes": "sentence_person_takes",
    "Person > Sentence > Takes": "person_sentence_takes",
}
_UNSAFE_FILENAME_RE = re.compile(r"[^A-Za-z0-9._-]+")
_TAKE_DIR_RE = re.compile(r"(?:^|_)take-(\d+)(?:_|$)")

SEMG_CSV_COLUMNS: tuple[str, ...] = (
    "host_receive_utc",
    "host_receive_monotonic_ns",
    "device_timestamp_ms",
    "ch1",
    "ch2",
    "ch3",
    "ch4",
    "ch5",
    "ch6",
    "ch7",
    "ch8",
    "accel_x",
    "accel_y",
    "accel_z",
    "gyro_x",
    "gyro_y",
    "gyro_z",
    "pitch",
    "roll",
    "yaw",
    "host_time_est_ns",
)

INDEX_COLUMNS: tuple[str, ...] = (
    "session_dir",
    "data_file",
    "semg_file",
    "sentence_id",
    "gloss",
    "sentence_text",
    "participant_code",
    "take",
    "quality_status",
    "packets_received",
    "semg_packets_received",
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
    "frame_ctr",
    "sample_index",
    "device_time_us",
    "host_time_est_ns",
)

MODALITY_NOTE = (
    "IMU-only prototype stream (6-axis accelerometer + gyroscope). "
    "sEMG BLE format is not yet specified and is not collected."
)
TIMING_NOTE = (
    "IMU uses batched framed notifications with board micros() timestamps and "
    "dual frame_ctr / sample_index counters. host_time_est_ns maps both IMU and "
    "BT-11 sEMG onto the PC monotonic clock via 1 s min-offset linear fit."
)


def utc_now_iso() -> str:
    """Return the current UTC time as an ISO-8601 string with Z suffix."""
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def format_person_code(value: int | str | None) -> str | None:
    """Format an integer or string person counter as an anonymous code (e.g. 1 -> 'P01')."""
    if value is None:
        return None
    if isinstance(value, int):
        if value <= 0:
            raise ValueError("person id counter must be a positive integer")
        return f"P{value:02d}"
    text = value.strip()
    if not text:
        return None
    if text.isdigit():
        num = int(text)
        if num <= 0:
            raise ValueError("person id counter must be a positive integer")
        return f"P{num:02d}"
    return text


@dataclass(frozen=True, slots=True)
class SigningLabel:
    """Optional sentence/sign annotation relating a recording to what was signed.

    participant_code uses an anonymous code (e.g. P01) and never participant
    names or direct personal identifiers.
    """

    sentence_text: str | None = None
    sentence_id: str | None = None
    gloss: str | None = None
    participant_code: str | None = None
    take: int | None = None

    @classmethod
    def from_inputs(
        cls,
        *,
        sentence_text: str | None = None,
        sentence_id: str | None = None,
        gloss: str | None = None,
        participant_code: int | str | None = None,
        take: int | None = None,
    ) -> SigningLabel | None:
        """Normalize whitespace and return None if all fields are empty."""
        norm_text = sentence_text.strip() if sentence_text else None
        norm_id = sentence_id.strip() if sentence_id else None
        norm_gloss = gloss.strip() if gloss else None
        norm_participant = format_person_code(participant_code)
        if take is not None and take <= 0:
            raise ValueError("take must be a positive integer")
        if not any(
            (
                norm_text,
                norm_id,
                norm_gloss,
                norm_participant,
                take is not None,
            )
        ):
            return None
        return cls(
            sentence_text=norm_text or None,
            sentence_id=norm_id or None,
            gloss=norm_gloss or None,
            participant_code=norm_participant or None,
            take=take,
        )

    def to_dict(self) -> dict[str, str | int | None]:
        return {
            "sentence_id": self.sentence_id,
            "sentence_text": self.sentence_text,
            "gloss": self.gloss,
            "participant_code": self.participant_code,
            "take": self.take,
        }


def sanitize_name_component(value: str, *, fallback: str = "sample") -> str:
    """Convert an arbitrary label into a safe, portable folder/file name segment."""
    cleaned = _UNSAFE_FILENAME_RE.sub("_", value.strip()).strip("._-")
    return cleaned or fallback


def _participant_segment(signing_label: SigningLabel | None) -> str:
    if signing_label is None or not signing_label.participant_code:
        return "session"
    return sanitize_name_component(signing_label.participant_code)


def resolve_target_parent(
    output_root: Path,
    *,
    signing_label: SigningLabel | None,
    folder_structure: FolderStructure = "sentence_person_takes",
) -> Path:
    """Resolve the parent directory for a session using the selected folder hierarchy."""
    base_root = Path(output_root)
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
    p_dir = _participant_segment(signing_label)
    if folder_structure == "person_sentence_takes":
        return base_root / p_dir / sentence_dir
    if folder_structure == "sentence_person_takes":
        return base_root / sentence_dir / p_dir
    raise ValueError(f"Unsupported folder_structure: {folder_structure!r}")


def next_take_number(
    output_root: Path,
    *,
    sentence_id: str | None = None,
    gloss: str | None = None,
    participant_code: int | str | None = None,
    folder_structure: FolderStructure = "sentence_person_takes",
) -> int:
    """Return the next 1-based Take # for the given sentence/person group."""
    probe_label = SigningLabel.from_inputs(
        sentence_id=sentence_id,
        gloss=gloss,
        participant_code=participant_code,
    )
    target_parent = resolve_target_parent(
        output_root,
        signing_label=probe_label,
        folder_structure=folder_structure,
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
) -> tuple[str, str]:
    """Build (folder_name, csv_filename) using the dataset naming convention."""
    stamp = started_at.strftime("%Y%m%dT%H%M%SZ")

    if sample_name and sample_name.strip():
        base = sanitize_name_component(sample_name, fallback="sample")
        return base, f"{base}_imu.csv"

    if signing_label is not None:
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
        p = _participant_segment(signing_label)
        if p != "session":
            csv_parts.append(p)
        csv_parts.append(take_str)
        csv_stem = "_".join(csv_parts)
        return f"{take_str}_{stamp}_{short_id}", f"{csv_stem}_imu.csv"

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
        "semg_file": str(metadata.get("semg_file") or ""),
        "sentence_id": str(label_dict.get("sentence_id") or ""),
        "gloss": str(label_dict.get("gloss") or ""),
        "sentence_text": str(label_dict.get("sentence_text") or ""),
        "participant_code": str(label_dict.get("participant_code") or ""),
        "take": str(label_dict.get("take") if label_dict.get("take") is not None else ""),
        "quality_status": str(metadata.get("quality_status") or "valid"),
        "packets_received": str(metadata.get("packets_received") or 0),
        "semg_packets_received": str(metadata.get("semg_packets_received") or 0),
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
    """Update quality_status ('pending', 'valid', or 'discarded') in metadata.json and index.csv."""
    if quality_status not in ("pending", "valid", "discarded"):
        raise ValueError("quality_status must be 'pending', 'valid', or 'discarded'")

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
        contract_version: str = IMU_CONTRACT_VERSION,
        simulated: bool = False,
        signing_label: SigningLabel | None = None,
        sample_name: str | None = None,
        quality_status: QualityStatus = "valid",
        folder_structure: FolderStructure = "sentence_person_takes",
        enable_semg: bool = False,
        semg_service_uuid: str | None = None,
        semg_characteristic_uuid: str | None = None,
        semg_device_name: str | None = None,
        semg_device_address: str | None = None,
        semg_firmware_version: str | None = None,
        mtu_size: int | None = None,
        semg_mtu_size: int | None = None,
        flush_every: int = 1000,
    ) -> None:
        if quality_status not in ("pending", "valid", "discarded"):
            raise ValueError("quality_status must be 'pending', 'valid', or 'discarded'")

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
        )

        target_parent = resolve_target_parent(
            self.output_root,
            signing_label=signing_label,
            folder_structure=folder_structure,
        )

        self.session_dir = _allocate_unique_dir(target_parent, folder_name)
        self.data_filename = csv_filename
        self.csv_path = self.session_dir / csv_filename
        self.metadata_path = self.session_dir / METADATA_FILENAME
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

        self.enable_semg = enable_semg
        self.semg_service_uuid = semg_service_uuid
        self.semg_characteristic_uuid = semg_characteristic_uuid
        self.semg_device_name = semg_device_name
        self.semg_device_address = semg_device_address
        self.semg_firmware_version = semg_firmware_version
        self.mtu_size = mtu_size
        self.semg_mtu_size = semg_mtu_size
        self.semg_filename: str | None = None
        self.semg_csv_path: Path | None = None
        self._semg_csv_file: TextIO | None = None
        self._semg_writer = None
        self.bad_packets_path: Path | None = None
        self._bad_packets_file: TextIO | None = None

        self.packets_received = 0
        self.malformed_packets_dropped = 0
        self.semg_packets_received = 0
        self.semg_malformed_packets_dropped = 0
        self.imu_frames_received = 0
        self.imu_frames_lost = 0
        self.imu_samples_skipped = 0
        self.imu_samples_lost_in_frames = 0
        self.imu_usable_payload_bytes: int | None = None
        self.imu_measured_hz: float | None = None
        self.imu_clock_drift_ppm: float | None = None
        self.semg_clock_drift_ppm: float | None = None
        self.queue_peak_depth: int = 0
        self._closed = False

        self._csv_file: TextIO = self.csv_path.open("w", encoding="utf-8", newline="")
        self._writer = csv.writer(self._csv_file)
        self._writer.writerow(CSV_COLUMNS)
        self._csv_file.flush()

        if self.enable_semg:
            if csv_filename.endswith("_imu.csv"):
                self.semg_filename = csv_filename[:-8] + "_semg.csv"
            else:
                self.semg_filename = SEMG_DATA_FILENAME
            self.semg_csv_path = self.session_dir / self.semg_filename
            self._semg_csv_file = self.semg_csv_path.open(
                "w", encoding="utf-8", newline=""
            )
            self._semg_writer = csv.writer(self._semg_csv_file)
            self._semg_writer.writerow(SEMG_CSV_COLUMNS)
            self._semg_csv_file.flush()

    def write_sample(
        self,
        sample: ImuSample,
        *,
        host_receive_utc: str,
        host_receive_monotonic_ns: int,
        frame_ctr: int | None = None,
        sample_index: int | None = None,
        device_time_us: int | None = None,
        host_time_est_ns: int | None = None,
    ) -> None:
        """Append one decoded IMU packet with its host-side and optional device timestamps."""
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
                "" if frame_ctr is None else frame_ctr,
                "" if sample_index is None else sample_index,
                "" if device_time_us is None else device_time_us,
                "" if host_time_est_ns is None else host_time_est_ns,
            )
        )
        self.packets_received += 1
        if self.packets_received % self._flush_every == 0:
            self._csv_file.flush()

    def record_malformed_packet(self) -> None:
        """Increment the counter of malformed payloads rejected during collection."""
        self.malformed_packets_dropped += 1

    def write_semg_sample(
        self,
        sample: SemgSample,
        *,
        host_receive_utc: str,
        host_receive_monotonic_ns: int,
        device_timestamp_ms: int | None = None,
        accel_xyz: tuple[int, int, int] | None = None,
        gyro_xyz: tuple[int, int, int] | None = None,
        angles_pry: tuple[int, int, int] | None = None,
        host_time_est_ns: int | None = None,
    ) -> None:
        """Append one decoded 8-channel sEMG sample with host receive and BT-11 frame fields."""
        if self._closed:
            raise RuntimeError("Cannot write to a closed SessionWriter")
        if self._semg_writer is None or self._semg_csv_file is None:
            raise RuntimeError("SessionWriter was not initialized with enable_semg=True")

        ax, ay, az = accel_xyz if accel_xyz is not None else ("", "", "")
        gx, gy, gz = gyro_xyz if gyro_xyz is not None else ("", "", "")
        pitch, roll, yaw = angles_pry if angles_pry is not None else ("", "", "")
        self._semg_writer.writerow(
            (
                host_receive_utc,
                host_receive_monotonic_ns,
                "" if device_timestamp_ms is None else device_timestamp_ms,
                *sample.channels,
                ax,
                ay,
                az,
                gx,
                gy,
                gz,
                pitch,
                roll,
                yaw,
                "" if host_time_est_ns is None else host_time_est_ns,
            )
        )
        self.semg_packets_received += 1
        if self.semg_packets_received % self._flush_every == 0:
            self._semg_csv_file.flush()

    def record_bad_packet(self, record: BadPacketRecord) -> None:
        """Persist a bad/discarded packet record to bad_packets.jsonl and update counters."""
        if self._closed:
            raise RuntimeError("Cannot write to a closed SessionWriter")
        if record.device == "imu":
            self.malformed_packets_dropped += 1
        else:
            self.semg_malformed_packets_dropped += 1

        if self._bad_packets_file is None:
            self.bad_packets_path = self.session_dir / BAD_PACKETS_FILENAME
            self._bad_packets_file = self.bad_packets_path.open(
                "w", encoding="utf-8", newline="\n"
            )
        line = json.dumps(
            {
                "device": record.device,
                "host_receive_utc": record.host_receive_utc,
                "host_receive_monotonic_ns": record.host_receive_monotonic_ns,
                "length": record.length,
                "reason": record.reason,
                "raw_hex": record.raw_hex,
            },
            ensure_ascii=False,
        )
        self._bad_packets_file.write(line + "\n")
        total_bad = self.malformed_packets_dropped + self.semg_malformed_packets_dropped
        if total_bad % 10 == 0 or total_bad == 1:
            self._bad_packets_file.flush()

    def build_metadata(self) -> dict[str, object]:
        """Build the metadata dictionary written to metadata.json."""
        device_info: dict[str, str | None] = {}
        if self.device_name is not None:
            device_info["name"] = self.device_name
        if self.device_address is not None:
            device_info["address"] = self.device_address

        semg_device_info: dict[str, str | None] = {}
        if self.semg_device_name is not None:
            semg_device_info["name"] = self.semg_device_name
        if self.semg_device_address is not None:
            semg_device_info["address"] = self.semg_device_address

        modality = "imu_and_semg" if self.enable_semg else "imu_only"
        modality_note = (
            "Dual-sensor recording: 6-axis XIAO-IMU (xiao-imu-v1) + "
            "8-channel SEMG PRO BT-11 (semg-pro-bt11-v1, 500 Hz sEMG + 50 Hz IMU)."
            if self.enable_semg
            else MODALITY_NOTE
        )

        meta: dict[str, object] = {
            "contract_version": self.contract_version,
            "modality": modality,
            "modality_note": modality_note,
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
            "signing_label": (
                self.signing_label.to_dict() if self.signing_label is not None else None
            ),
            "payload_format": {
                "size_bytes": IMU_PACKET_SIZE_BYTES,
                "header_bytes": IMU_FRAME_HEADER_SIZE_BYTES,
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
                "device_timestamp_present": True,
                "sequence_number_present": True,
            },
            "data_file": self.data_filename,
            "csv_columns": list(CSV_COLUMNS),
            "imu_frames_received": self.imu_frames_received,
            "imu_frames_lost": self.imu_frames_lost,
            "imu_samples_skipped": self.imu_samples_skipped,
            "imu_samples_lost_in_frames": self.imu_samples_lost_in_frames,
            "queue_peak_depth": self.queue_peak_depth,
        }

        if self.imu_usable_payload_bytes is not None:
            meta["imu_usable_payload_bytes"] = self.imu_usable_payload_bytes
        if self.imu_measured_hz is not None:
            meta["imu_measured_hz"] = round(self.imu_measured_hz, 3)

        duration_s: float | None = None
        if self.session_start_utc and self.session_end_utc:
            try:
                t_start = datetime.fromisoformat(
                    self.session_start_utc.replace("Z", "+00:00")
                )
                t_end = datetime.fromisoformat(
                    self.session_end_utc.replace("Z", "+00:00")
                )
                dt = (t_end - t_start).total_seconds()
                if dt > 0:
                    duration_s = dt
            except ValueError:
                duration_s = None

        if duration_s is not None:
            meta["session_duration_s"] = round(duration_s, 3)
            meta["imu_effective_hz"] = round(self.packets_received / duration_s, 3)

        missing_imu = self.imu_samples_skipped + self.imu_samples_lost_in_frames
        total_imu = self.packets_received + missing_imu
        if total_imu > 0:
            meta["imu_loss_pct"] = round((missing_imu / total_imu) * 100.0, 3)

        if self.imu_clock_drift_ppm is not None:
            meta["imu_clock_drift_ppm"] = round(self.imu_clock_drift_ppm, 3)
        if self.mtu_size is not None:
            meta["mtu_size"] = self.mtu_size
        if self.bad_packets_path is not None:
            meta["bad_packets_file"] = self.bad_packets_path.name

        if self.enable_semg:
            semg_meta: dict[str, object] = {
                "contract_version": SEMG_CONTRACT_VERSION,
                "contract_status": SEMG_CONTRACT_STATUS,
                "service_uuid": self.semg_service_uuid,
                "characteristic_uuid": self.semg_characteristic_uuid,
                "device": semg_device_info,
                "firmware_version": self.semg_firmware_version,
                "packets_received": self.semg_packets_received,
                "malformed_packets_dropped": self.semg_malformed_packets_dropped,
                "payload_format": {
                    "bt11_frame_size_bytes": SEMG_BT11_FRAME_SIZE_BYTES,
                    "legacy_placeholder_size_bytes": SEMG_PACKET_SIZE_BYTES,
                    "timestamp_endianness": "big",
                    "sample_encoding": "uint8_offset_binary",
                    "samples_per_frame": 10,
                    "channels": 8,
                    "unit": "raw_uint8_counts_0_255",
                },
                "data_file": self.semg_filename,
                "csv_columns": list(SEMG_CSV_COLUMNS),
            }
            if duration_s is not None:
                semg_meta["effective_hz"] = round(
                    self.semg_packets_received / duration_s, 3
                )
            if self.semg_mtu_size is not None:
                semg_meta["mtu_size"] = self.semg_mtu_size
            if self.semg_clock_drift_ppm is not None:
                semg_meta["clock_drift_ppm"] = round(self.semg_clock_drift_ppm, 3)
            meta["semg"] = semg_meta
            meta["semg_file"] = self.semg_filename
            meta["semg_packets_received"] = self.semg_packets_received

        return meta

    def close(self) -> dict[str, object]:
        """Flush/close the CSV file and write metadata.json. Idempotent."""
        if not self._closed:
            self.session_end_utc = utc_now_iso()
            try:
                self._csv_file.flush()
                if self._semg_csv_file is not None:
                    self._semg_csv_file.flush()
                if self._bad_packets_file is not None:
                    self._bad_packets_file.flush()
            finally:
                self._csv_file.close()
                if self._semg_csv_file is not None:
                    self._semg_csv_file.close()
                if self._bad_packets_file is not None:
                    self._bad_packets_file.close()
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


@dataclass(frozen=True, slots=True)
class PersonProfile:
    """Participant profile stored in <output_root>/persons.csv."""

    participant_code: str
    name: str
    gender: str
    height_cm: float
    size_category: str
    age: int
    created_at_utc: str = ""
    updated_at_utc: str = ""

    @classmethod
    def from_inputs(
        cls,
        *,
        participant: int | str,
        name: str,
        gender: str,
        height_cm: float | str,
        size_category: str,
        age: int | str,
    ) -> PersonProfile:
        code = format_person_code(participant)
        if not code:
            raise ValueError("Person # must be a positive integer.")
        clean_name = name.strip()
        if not clean_name:
            raise ValueError("Name is required.")
        clean_gender = gender.strip()
        if clean_gender not in PERSON_GENDERS:
            raise ValueError(f"Gender must be one of: {', '.join(PERSON_GENDERS)}.")
        try:
            height_val = float(height_cm)
        except (TypeError, ValueError) as exc:
            raise ValueError("Height (cm) must be a positive number.") from exc
        if height_val <= 0:
            raise ValueError("Height (cm) must be a positive number.")
        clean_size = size_category.strip()
        if clean_size not in PERSON_SIZE_CATEGORIES:
            raise ValueError(
                f"Size must be one of: {', '.join(PERSON_SIZE_CATEGORIES)}."
            )
        try:
            age_val = int(str(age).strip())
        except ValueError as exc:
            raise ValueError("Age must be a positive integer.") from exc
        if age_val <= 0:
            raise ValueError("Age must be a positive integer.")

        return cls(
            participant_code=code,
            name=clean_name,
            gender=clean_gender,
            height_cm=height_val,
            size_category=clean_size,
            age=age_val,
        )


def _format_height(height_cm: float) -> str:
    return str(int(height_cm)) if float(height_cm).is_integer() else f"{height_cm:g}"


def load_person_profiles(output_root: Path) -> list[PersonProfile]:
    """Load all participant profiles from <output_root>/persons.csv."""
    persons_path = Path(output_root) / PERSONS_FILENAME
    if not persons_path.is_file():
        return []

    profiles: list[PersonProfile] = []
    with persons_path.open("r", encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        for row in reader:
            code = format_person_code(row.get("participant_code"))
            if not code:
                continue
            try:
                height_val = float(row.get("height_cm") or 0)
                age_val = int(float(row.get("age") or 0))
            except ValueError:
                continue
            profiles.append(
                PersonProfile(
                    participant_code=code,
                    name=(row.get("name") or "").strip(),
                    gender=(row.get("gender") or "").strip(),
                    height_cm=height_val,
                    size_category=(row.get("size_category") or "").strip(),
                    age=age_val,
                    created_at_utc=(row.get("created_at_utc") or "").strip(),
                    updated_at_utc=(row.get("updated_at_utc") or "").strip(),
                )
            )
    return profiles


def next_person_number(output_root: Path) -> int:
    """Return the next unused integer Person # based on <output_root>/persons.csv."""
    max_num = 0
    for profile in load_person_profiles(output_root):
        match = re.fullmatch(r"P(\d+)", profile.participant_code)
        if match:
            max_num = max(max_num, int(match.group(1)))
    return max_num + 1


def upsert_person_profile(output_root: Path, profile: PersonProfile) -> Path:
    """Insert or update a participant profile in <output_root>/persons.csv."""
    root = Path(output_root)
    root.mkdir(parents=True, exist_ok=True)
    persons_path = root / PERSONS_FILENAME
    now = utc_now_iso()

    rows: list[dict[str, str]] = []
    replaced = False
    if persons_path.is_file():
        with persons_path.open("r", encoding="utf-8-sig", newline="") as f:
            reader = csv.DictReader(f)
            for existing in reader:
                row_clean = {col: existing.get(col, "") for col in PERSON_COLUMNS}
                if row_clean["participant_code"] == profile.participant_code:
                    created_at = row_clean["created_at_utc"] or now
                    rows.append(
                        {
                            "participant_code": profile.participant_code,
                            "name": profile.name,
                            "gender": profile.gender,
                            "height_cm": _format_height(profile.height_cm),
                            "size_category": profile.size_category,
                            "age": str(profile.age),
                            "created_at_utc": created_at,
                            "updated_at_utc": now,
                        }
                    )
                    replaced = True
                else:
                    rows.append(row_clean)

    if not replaced:
        rows.append(
            {
                "participant_code": profile.participant_code,
                "name": profile.name,
                "gender": profile.gender,
                "height_cm": _format_height(profile.height_cm),
                "size_category": profile.size_category,
                "age": str(profile.age),
                "created_at_utc": profile.created_at_utc or now,
                "updated_at_utc": now,
            }
        )

    rows.sort(key=lambda r: r["participant_code"])
    with persons_path.open("w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=PERSON_COLUMNS)
        writer.writeheader()
        writer.writerows(rows)

    return persons_path
