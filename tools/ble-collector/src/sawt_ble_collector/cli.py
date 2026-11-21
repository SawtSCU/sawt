"""Command-line interface for the Sawt PC BLE data collector."""

from __future__ import annotations

import argparse
import asyncio
import logging
from pathlib import Path
import signal
import sys

from sawt_ble_collector.ble_client import (
    CollectionSummary,
    collect_from_client,
    collect_session,
    scan_devices,
)
from sawt_ble_collector.protocol import (
    DEFAULT_IMU_CHAR_UUID,
    DEFAULT_SERVICE_UUID,
)
from sawt_ble_collector.simulator import (
    SIMULATED_DEVICE_ADDRESS,
    SIMULATED_DEVICE_NAME,
    SimulatedXiaoImuGattServer,
)


def build_parser() -> argparse.ArgumentParser:
    """Construct the top-level CLI argument parser."""
    parser = argparse.ArgumentParser(
        prog="sawt-ble-collector",
        description=(
            "PC BLE data collector for the Sawt XIAO-IMU prototype firmware "
            "(IMU-only; timestamps are host-side receive times)."
        ),
    )
    parser.add_argument(
        "-v",
        "--verbose",
        action="store_true",
        help="Enable debug logging.",
    )

    subparsers = parser.add_subparsers(dest="command", required=True)

    scan_parser = subparsers.add_parser(
        "scan",
        help="Scan for nearby Sawt / XIAO-IMU BLE devices.",
    )
    scan_parser.add_argument(
        "--timeout",
        type=float,
        default=5.0,
        help="BLE scan timeout in seconds (default: 5.0).",
    )
    scan_parser.add_argument(
        "--service-uuid",
        default=DEFAULT_SERVICE_UUID,
        help=f"BLE service UUID filter (default: {DEFAULT_SERVICE_UUID}).",
    )
    scan_parser.add_argument(
        "--all",
        action="store_true",
        dest="include_all",
        help="List all nearby BLE devices, not just Sawt/XIAO-IMU matches.",
    )
    scan_parser.add_argument(
        "--simulate",
        action="store_true",
        help="Return the built-in simulated XIAO-IMU device without using Bluetooth.",
    )

    collect_parser = subparsers.add_parser(
        "collect",
        help="Connect to a XIAO-IMU device and record IMU notifications to a session directory.",
    )
    collect_parser.add_argument(
        "--device",
        default=None,
        help="Target BLE address or advertised name (auto-selects if only one match).",
    )
    collect_parser.add_argument(
        "--output-dir",
        type=Path,
        default=Path("sessions"),
        help="Directory where session folders will be created (default: ./sessions).",
    )
    collect_parser.add_argument(
        "--duration",
        type=float,
        default=None,
        help="Collection duration in seconds. Omit to collect until Ctrl+C.",
    )
    collect_parser.add_argument(
        "--scan-timeout",
        type=float,
        default=5.0,
        help="BLE scan timeout in seconds when resolving --device (default: 5.0).",
    )
    collect_parser.add_argument(
        "--service-uuid",
        default=DEFAULT_SERVICE_UUID,
        help=f"BLE service UUID (default: {DEFAULT_SERVICE_UUID}).",
    )
    collect_parser.add_argument(
        "--char-uuid",
        default=DEFAULT_IMU_CHAR_UUID,
        help=f"BLE IMU characteristic UUID (default: {DEFAULT_IMU_CHAR_UUID}).",
    )
    collect_parser.add_argument(
        "--simulate",
        action="store_true",
        help="Use the built-in in-process XIAO-IMU GATT server simulator instead of real BLE.",
    )
    collect_parser.add_argument(
        "--sim-interval",
        type=float,
        default=0.1,
        help="Notification interval in seconds for --simulate (default: 0.1).",
    )

    subparsers.add_parser(
        "gui",
        help="Launch the built-in Tkinter desktop GUI.",
    )

    return parser


def _install_sigint_handler(stop_event: asyncio.Event) -> None:
    """Wire SIGINT so Ctrl+C triggers graceful async shutdown on POSIX and Windows."""
    loop = asyncio.get_running_loop()

    def _request_stop(*_args) -> None:
        loop.call_soon_threadsafe(stop_event.set)

    try:
        loop.add_signal_handler(signal.SIGINT, stop_event.set)
    except NotImplementedError:
        # Windows ProactorEventLoop does not support loop.add_signal_handler.
        signal.signal(signal.SIGINT, _request_stop)


async def _run_scan(args: argparse.Namespace) -> int:
    if args.simulate:
        print(
            f"{SIMULATED_DEVICE_NAME}\t{SIMULATED_DEVICE_ADDRESS}\t"
            f"RSSI=N/A\tservices=[{args.service_uuid}] (simulated)"
        )
        return 0

    devices = await scan_devices(
        timeout=args.timeout,
        service_uuid=args.service_uuid,
        include_all=args.include_all,
    )
    if not devices:
        print("No matching BLE devices found.")
        return 0

    for dev in devices:
        rssi_str = f"{dev.rssi} dBm" if dev.rssi is not None else "N/A"
        services_str = ", ".join(dev.service_uuids) if dev.service_uuids else "none"
        print(
            f"{dev.name or '<unnamed>'}\t{dev.address}\t"
            f"RSSI={rssi_str}\tservices=[{services_str}]"
        )
    return 0


async def _run_collect(args: argparse.Namespace) -> int:
    stop_event = asyncio.Event()
    _install_sigint_handler(stop_event)

    summary: CollectionSummary
    if args.simulate:
        device_name = args.device or SIMULATED_DEVICE_NAME
        async with SimulatedXiaoImuGattServer(
            name=device_name,
            service_uuid=args.service_uuid,
            char_uuid=args.char_uuid,
            interval_s=args.sim_interval,
        ) as server:
            summary = await collect_from_client(
                server,
                output_dir=args.output_dir,
                service_uuid=args.service_uuid,
                char_uuid=args.char_uuid,
                device_name=server.name,
                device_address=server.address,
                duration_s=args.duration,
                stop_event=stop_event,
                simulated=True,
            )
    else:
        summary = await collect_session(
            device_query=args.device,
            output_dir=args.output_dir,
            duration_s=args.duration,
            scan_timeout=args.scan_timeout,
            service_uuid=args.service_uuid,
            char_uuid=args.char_uuid,
            stop_event=stop_event,
        )

    print(f"Session saved to: {summary.session_dir}")
    print(f"  Data CSV:           {summary.csv_path.name}")
    print(f"  Metadata JSON:      {summary.metadata_path.name}")
    print(f"  Packets received:   {summary.packets_received}")
    print(f"  Malformed dropped:  {summary.malformed_packets_dropped}")
    return 0


def main(argv: list[str] | None = None) -> int:
    """CLI entry point."""
    parser = build_parser()
    args = parser.parse_args(argv)

    logging.basicConfig(
        level=logging.DEBUG if args.verbose else logging.INFO,
        format="%(asctime)s [%(levelname)s] %(name)s: %(message)s",
    )

    try:
        if args.command == "scan":
            return asyncio.run(_run_scan(args))
        if args.command == "collect":
            return asyncio.run(_run_collect(args))
        if args.command == "gui":
            from sawt_ble_collector.gui import main as gui_main

            return gui_main()
        parser.error(f"Unknown command: {args.command}")
        return 2
    except KeyboardInterrupt:
        print("\nInterrupted.", file=sys.stderr)
        return 130
    except Exception as exc:  # noqa: BLE001 - clean CLI error reporting
        print(f"Error: {exc}", file=sys.stderr)
        return 1


if __name__ == "__main__":
    raise SystemExit(main())
