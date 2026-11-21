"""Session directory writer for CSV IMU packets and honest session metadata.

This module intentionally does not collect or store participant names or other
direct personal identifiers.
"""

from __future__ import annotations

import csv
from datetime import datetime, timezone
import json
from pathlib import Path
from typing import TextIO
import uuid

from sawt_ble_collector.protocol import (
    CONTRACT_VERSION,
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
)

DATA_FILENAME = "imu_packets.csv"
METADATA_FILENAME = "metadata.json"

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
        flush_every: int = 10,
    ) -> None:
        self.started_at = datetime.now(timezone.utc)
        self.session_start_utc = self.started_at.isoformat().replace("+00:00", "Z")
        self.session_end_utc: str | None = None

        stamp = self.started_at.strftime("%Y%m%dT%H%M%SZ")
        short_id = uuid.uuid4().hex[:8]
        self.session_dir = Path(output_root) / f"session_{stamp}_{short_id}"
        self.session_dir.mkdir(parents=True, exist_ok=False)

        self.csv_path = self.session_dir / DATA_FILENAME
        self.metadata_path = self.session_dir / METADATA_FILENAME

        self.service_uuid = service_uuid
        self.characteristic_uuid = characteristic_uuid
        self.device_name = device_name
        self.device_address = device_address
        self.firmware_version = firmware_version
        self.contract_version = contract_version
        self.simulated = simulated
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
            "data_file": DATA_FILENAME,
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
                json.dumps(metadata, indent=2) + "\n",
                encoding="utf-8",
            )
            return metadata

        return self.build_metadata()

    def __enter__(self) -> SessionWriter:
        return self

    def __exit__(self, exc_type, exc, tb) -> None:
        self.close()
