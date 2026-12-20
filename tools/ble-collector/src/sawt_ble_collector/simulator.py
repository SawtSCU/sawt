"""In-process XIAO-IMU BLE GATT server simulator matching the ArduinoBLE sketch.

Bleak is a BLE central (client) library only, and Windows does not support
loopback BLE connections on a single Bluetooth adapter. This simulator mirrors
the sketch's GATT table, read/notify semantics, LSM6DS3 integer scaling, and
~100 ms notification loop so the collector can be tested end-to-end without
physical hardware.
"""

from __future__ import annotations

import asyncio
from collections.abc import Callable
from dataclasses import dataclass, field
import math
from typing import Literal

from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SEMG_CHAR_UUID,
    DEFAULT_SEMG_SERVICE_UUID,
    DEFAULT_SERVICE_UUID,
    FIRMWARE_REVISION_CHAR_UUID,
    IMU_FRAME_HEADER_SIZE_BYTES,
    IMU_PACKET_SIZE_BYTES,
    ImuSample,
    SEMG_BT11_PAYLOAD_LENGTH,
    SEMG_BT11_SAMPLES_PER_FRAME,
    SEMG_CHANNEL_COUNT,
    SemgBt11Frame,
    SemgSample,
    encode_imu_frame,
    encode_imu_packet,
    encode_semg_bt11_frame,
)

SIMULATED_DEVICE_NAME = "XIAO-IMU"
SIMULATED_DEVICE_ADDRESS = "00:00:00:00:00:00"
SIMULATED_SEMG_DEVICE_NAME = "BT-11(BLE)"
SIMULATED_SEMG_DEVICE_ADDRESS = "00:00:00:00:00:01"

NotifyCallback = Callable[[object, bytearray], None]


@dataclass(frozen=True, slots=True)
class SimulatedGattCharacteristic:
    """Minimal Bleak-compatible GATT characteristic descriptor."""

    uuid: str
    properties: tuple[str, ...]


@dataclass(frozen=True, slots=True)
class SimulatedGattService:
    """Minimal Bleak-compatible GATT service descriptor."""

    uuid: str
    characteristics: tuple[SimulatedGattCharacteristic, ...]


@dataclass
class SimulatedServiceCollection:
    """Minimal Bleak-compatible GATT service collection supporting get_characteristic."""

    _services: list[SimulatedGattService] = field(default_factory=list)

    def get_service(self, uuid: str) -> SimulatedGattService | None:
        target = uuid.lower()
        for service in self._services:
            if service.uuid.lower() == target:
                return service
        return None

    def get_characteristic(self, uuid: str) -> SimulatedGattCharacteristic | None:
        target = uuid.lower()
        for service in self._services:
            for char in service.characteristics:
                if char.uuid.lower() == target:
                    return char
        return None


def synthesize_xiao_imu_sample(tick: int) -> ImuSample:
    """Generate one synthetic 6-axis ImuSample using the XIAO sketch's scaling."""
    phase = tick * 0.25
    # Raw LSM6DS3 counts (0.061 mg/LSB -> ~16393 counts ~= 1000 mg)
    raw_ax = int(round(1200 * math.sin(phase)))
    raw_ay = int(round(-900 * math.cos(phase)))
    raw_az = int(round(16393 + 400 * math.sin(phase * 0.5)))

    # Raw LSM6DS3 gyro counts (70 mdps/LSB -> 10 counts = 0.7 dps = 7 deci-dps)
    raw_gx = int(round(150 * math.cos(phase)))
    raw_gy = int(round(-110 * math.sin(phase)))
    raw_gz = int(round(60 * math.sin(phase * 0.5)))

    # Match C integer truncation toward zero: int(a * 61 / 1000), int(g * 7 / 10)
    return ImuSample(
        accel_x_mg=int(raw_ax * 61 / 1000),
        accel_y_mg=int(raw_ay * 61 / 1000),
        accel_z_mg=int(raw_az * 61 / 1000),
        gyro_x_deci_dps=int(raw_gx * 7 / 10),
        gyro_y_deci_dps=int(raw_gy * 7 / 10),
        gyro_z_deci_dps=int(raw_gz * 7 / 10),
    )


def synthesize_xiao_imu_packet(tick: int) -> bytes:
    """Generate a synthetic legacy 12-byte packet using the ArduinoBLE sketch's scaling."""
    return encode_imu_packet(synthesize_xiao_imu_sample(tick))


def synthesize_xiao_imu_frame(
    *,
    frame_ctr: int,
    first_idx: int,
    t0_us: int,
    batch_size: int = 19,
) -> bytes:
    """Generate a synthetic framed XIAO-IMU notification (12 + 12*N bytes)."""
    samples = tuple(
        synthesize_xiao_imu_sample(first_idx + i) for i in range(batch_size)
    )
    return encode_imu_frame(frame_ctr, first_idx, t0_us, samples)


class SimulatedXiaoImuGattServer:
    """Async Bleak-compatible client interface backed by a simulated XIAO-IMU server."""

    def __init__(
        self,
        *,
        name: str = SIMULATED_DEVICE_NAME,
        address: str = SIMULATED_DEVICE_ADDRESS,
        service_uuid: str = DEFAULT_SERVICE_UUID,
        char_uuid: str = DEFAULT_IMU_CHAR_UUID,
        sample_rate_hz: float = 1000.0,
        batch_size: int = 19,
        mtu_size: int = 247,
        interval_s: float | None = None,
        firmware_revision: str | None = None,
        malformed_every_n: int | None = None,
        malformed_payload: bytes = b"\x01\x02\x03\x04\x05",
        drop_frame_every_n: int | None = None,
        skip_ticks_every_n: int | None = None,
        skip_ticks_count: int = 3,
        clock_drift_ppm: float = 0.0,
    ) -> None:
        if sample_rate_hz <= 0:
            raise ValueError("sample_rate_hz must be positive")
        if batch_size <= 0:
            raise ValueError("batch_size must be positive")
        if interval_s is not None and interval_s <= 0:
            raise ValueError("interval_s must be positive")
        if malformed_every_n is not None and malformed_every_n <= 0:
            raise ValueError("malformed_every_n must be positive when set")

        self.name = name
        self.address = address
        self.service_uuid = service_uuid
        self.char_uuid = char_uuid
        self.sample_rate_hz = sample_rate_hz
        self.batch_size = batch_size
        self.mtu_size = mtu_size
        self.interval_s = (
            interval_s if interval_s is not None else batch_size / sample_rate_hz
        )
        self.firmware_revision = firmware_revision
        self.malformed_every_n = malformed_every_n
        self.malformed_payload = malformed_payload
        self.drop_frame_every_n = drop_frame_every_n
        self.skip_ticks_every_n = skip_ticks_every_n
        self.skip_ticks_count = max(1, skip_ticks_count)
        self.clock_drift_ppm = clock_drift_ppm

        self._connected = False
        self._tick = 0
        self._latest_value = synthesize_xiao_imu_frame(
            frame_ctr=0, first_idx=0, t0_us=0, batch_size=batch_size
        )
        self._notify_task: asyncio.Task[None] | None = None
        self._services = self._build_services()

    def _build_services(self) -> SimulatedServiceCollection:
        services = [
            SimulatedGattService(
                uuid=self.service_uuid,
                characteristics=(
                    SimulatedGattCharacteristic(
                        uuid=self.char_uuid,
                        properties=("read", "notify"),
                    ),
                ),
            )
        ]
        if self.firmware_revision is not None:
            services.append(
                SimulatedGattService(
                    uuid="0000180A-0000-1000-8000-00805F9B34FB",
                    characteristics=(
                        SimulatedGattCharacteristic(
                            uuid=FIRMWARE_REVISION_CHAR_UUID,
                            properties=("read",),
                        ),
                    ),
                )
            )
        return SimulatedServiceCollection(services)

    @property
    def is_connected(self) -> bool:
        return self._connected

    @property
    def services(self) -> SimulatedServiceCollection:
        if not self._connected:
            raise RuntimeError("Simulated peripheral is not connected")
        return self._services

    async def connect(self) -> bool:
        self._connected = True
        return True

    async def disconnect(self) -> bool:
        await self._cancel_notify_task()
        self._connected = False
        return True

    async def __aenter__(self) -> SimulatedXiaoImuGattServer:
        await self.connect()
        return self

    async def __aexit__(self, exc_type, exc, tb) -> None:
        await self.disconnect()

    async def read_gatt_char(self, char_specifier: str) -> bytearray:
        if not self._connected:
            raise RuntimeError("Simulated peripheral is not connected")

        target = char_specifier.lower()
        if target == self.char_uuid.lower():
            return bytearray(self._latest_value)
        if (
            self.firmware_revision is not None
            and target == FIRMWARE_REVISION_CHAR_UUID.lower()
        ):
            return bytearray(self.firmware_revision.encode("utf-8"))
        raise KeyError(f"Characteristic {char_specifier} not found")

    async def start_notify(
        self,
        char_specifier: str,
        callback: NotifyCallback,
    ) -> None:
        if not self._connected:
            raise RuntimeError("Simulated peripheral is not connected")

        char = self._services.get_characteristic(char_specifier)
        if char is None or "notify" not in char.properties:
            raise KeyError(f"Characteristic {char_specifier} does not support notify")

        await self._cancel_notify_task()
        self._notify_task = asyncio.create_task(self._notify_loop(char, callback))

    async def stop_notify(self, char_specifier: str) -> None:
        _ = char_specifier
        await self._cancel_notify_task()

    async def _cancel_notify_task(self) -> None:
        task = self._notify_task
        self._notify_task = None
        if task is not None:
            task.cancel()
            try:
                await task
            except asyncio.CancelledError:
                pass

    async def _notify_loop(
        self,
        char: SimulatedGattCharacteristic,
        callback: NotifyCallback,
    ) -> None:
        # Emit N=0 probe frame on subscribe and reset counters.
        usable_payload = max(IMU_FRAME_HEADER_SIZE_BYTES, min(244, self.mtu_size - 3))
        max_n = max(1, (usable_payload - IMU_FRAME_HEADER_SIZE_BYTES) // IMU_PACKET_SIZE_BYTES)
        effective_n = min(self.batch_size, max_n)
        probe = encode_imu_frame(0, 0, 0, (), probe_length=usable_payload)
        callback(char, bytearray(probe))

        frame_ctr = 0
        sample_idx = 0
        tick_us = 1_000_000.0 / self.sample_rate_hz
        drift_scale = 1.0 + self.clock_drift_ppm * 1e-6

        while self._connected:
            self._tick += 1
            if (
                self.malformed_every_n is not None
                and self._tick % self.malformed_every_n == 0
            ):
                callback(char, bytearray(self.malformed_payload))
                await asyncio.sleep(self.interval_s)
                continue

            if (
                self.skip_ticks_every_n is not None
                and self._tick > 1
                and self._tick % self.skip_ticks_every_n == 0
            ):
                sample_idx = (sample_idx + self.skip_ticks_count) & 0xFFFFFFFF

            t0_us = int(round(sample_idx * tick_us * drift_scale)) & 0xFFFFFFFF
            self._latest_value = synthesize_xiao_imu_frame(
                frame_ctr=frame_ctr,
                first_idx=sample_idx,
                t0_us=t0_us,
                batch_size=effective_n,
            )

            drop_this = (
                self.drop_frame_every_n is not None
                and self._tick > 1
                and self._tick % self.drop_frame_every_n == 0
            )
            if not drop_this:
                callback(char, bytearray(self._latest_value))

            frame_ctr = (frame_ctr + 1) & 0xFFFF
            sample_idx = (sample_idx + effective_n) & 0xFFFFFFFF
            await asyncio.sleep(self.interval_s)


def synthesize_semg_pro_packet(tick: int) -> bytes:
    """Generate a synthetic 98-byte BT-11(BLE) FFE2 frame matching Pages 9-10 HEX protocol."""
    timestamp_ms = (tick * 20) & 0xFFFFFFFF
    samples: list[SemgSample] = []
    for sample_idx in range(SEMG_BT11_SAMPLES_PER_FRAME):
        phase = (tick * SEMG_BT11_SAMPLES_PER_FRAME + sample_idx) * 0.12
        channels = tuple(
            max(0, min(255, int(round(125 + 18 * math.sin(phase * (1.0 + 0.12 * ch) + ch)))))
            for ch in range(SEMG_CHANNEL_COUNT)
        )
        samples.append(SemgSample(channels=channels))  # type: ignore[arg-type]
    frame = SemgBt11Frame(
        length=SEMG_BT11_PAYLOAD_LENGTH,
        timestamp_ms=timestamp_ms,
        accel_xyz=(0x01, 0x6F, 0x79),
        gyro_xyz=(0x7F, 0x7F, 0x7F),
        angles_pry=(0xCD, 0x47, 0x0A),
        samples=tuple(samples),
        battery_level=82,
    )
    return encode_semg_bt11_frame(frame)


class SimulatedSemgProGattServer(SimulatedXiaoImuGattServer):
    """Async Bleak-compatible simulator for the 8-Channel SEMG PRO placeholder."""

    def __init__(
        self,
        *,
        name: str = SIMULATED_SEMG_DEVICE_NAME,
        address: str = SIMULATED_SEMG_DEVICE_ADDRESS,
        service_uuid: str = DEFAULT_SEMG_SERVICE_UUID,
        char_uuid: str = DEFAULT_SEMG_CHAR_UUID,
        interval_s: float = 0.02,
        firmware_revision: str | None = None,
        malformed_every_n: int | None = None,
        malformed_payload: bytes = b"\x01\x02\x03",
    ) -> None:
        super().__init__(
            name=name,
            address=address,
            service_uuid=service_uuid,
            char_uuid=char_uuid,
            mtu_size=23,
            interval_s=interval_s,
            firmware_revision=firmware_revision,
            malformed_every_n=malformed_every_n,
            malformed_payload=malformed_payload,
        )
        self._latest_value = synthesize_semg_pro_packet(0)

    async def _notify_loop(
        self,
        char: SimulatedGattCharacteristic,
        callback: NotifyCallback,
    ) -> None:
        while self._connected:
            self._tick += 1
            if (
                self.malformed_every_n is not None
                and self._tick % self.malformed_every_n == 0
            ):
                payload = bytearray(self.malformed_payload)
            else:
                self._latest_value = synthesize_semg_pro_packet(self._tick)
                payload = bytearray(self._latest_value)

            callback(char, payload)
            await asyncio.sleep(self.interval_s)
