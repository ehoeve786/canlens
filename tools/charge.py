#!/usr/bin/env python3
"""Charging analysis of a CANLens comma recording (candump, plain or .zst).

    tools/charge.py <can-log-comma-*.log[.zst]> [bin_seconds] [--bus can1] [--utc-offset -7]

Reads the vehicle bus (can1 in comma recordings) and prints one row per time bin:
pack voltage/current/power (0x132), SoC and charge power capability (0x292),
chgPowerAvailable (0x212), 0x312 BMS_thermalStatus (multiplexed: page 0 min/max
pack and inlet heat target, page 1 heat-cell target), 0x332 brick TMin/TMax,
0x3A1 heater target and 0x472 BMS_chargeInfo. Then every change of the two
0x472 limit-mode enums, and the distinct raw 0x27D / 0x29D / 0x472 frames.
Layouts and why: HANDOFF.md > Charging-limit findings.

Needs the `zstandard` module for .zst (pip install zstandard), else the `zstd` CLI.
"""
import argparse
import collections
import datetime
import io
import shutil
import subprocess
import sys


def open_log(path):
    """Text lines of a candump log, decompressing .zst on the fly."""
    if not path.endswith('.zst'):
        return open(path, encoding='ascii', errors='replace')
    try:
        import zstandard
        raw = zstandard.ZstdDecompressor().stream_reader(open(path, 'rb'), read_across_frames=True)
        return io.TextIOWrapper(raw, encoding='ascii', errors='replace')
    except ImportError:
        if not shutil.which('zstd'):
            sys.exit('reading .zst needs `pip install zstandard` or the zstd command')
        proc = subprocess.Popen(['zstd', '-dc', path], stdout=subprocess.PIPE)
        return io.TextIOWrapper(proc.stdout, encoding='ascii', errors='replace')


def bits(data, start, length, signed=False):
    """Intel (little-endian, DBC @1) field: [start] is the lowest bit."""
    value = (int.from_bytes(data, 'little') >> start) & ((1 << length) - 1)
    if signed and value >> (length - 1):
        value -= 1 << length
    return value


# Each decoder returns {column: value} for one frame, or {} when the frame has none of them.
def d132(d):  # HVBattAmpVolt: BattVoltage132 0|16 ×0.01, SmoothBattCurrent132 16|16- ×-0.1
    if len(d) < 4:
        return {}
    v = bits(d, 0, 16) * 0.01
    a = bits(d, 16, 16, True) * -0.1
    return {'packV': v, 'packA': a, 'kW': v * a / 1000}


def d212(d):  # BMS_chgPowerAvailable 39|12 ×0.125 kW (the joshwardell 40|11 reads half)
    return {'chgAvail_kW': bits(d, 39, 12) * 0.125} if len(d) >= 7 else {}


def d292(d):  # SOCUI292 0|10 ×0.1 %, BMS_instantChargePowerCapability 48|16 ×0.05 kW
    out = {'SoC': bits(d, 0, 10) * 0.1}
    if len(d) >= 8:
        out['instCap_kW'] = bits(d, 48, 16) * 0.05
    return out


def d312(d):  # BMS_thermalStatus, mux 0|2 (the flat public layouts are wrong on this car)
    if len(d) < 8:
        return {}
    page = bits(d, 0, 2)
    if page == 0:
        return {'minPack': bits(d, 32, 10) * 0.2 - 40, 'maxPack': bits(d, 43, 11) * 0.1 - 40,
                'inletHeatT': bits(d, 20, 9) * 0.25 - 25}
    if page == 1:
        return {'cellHeatT': bits(d, 41, 9) * 0.25 - 25}
    return {}


def d332(d):  # BMS_bmbMinMax, mux 0|2 page 0: brick TMax 16|8, TMin 24|8, ×0.5 −40
    if len(d) < 4 or bits(d, 0, 2) != 0:
        return {}
    return {'brickTMin': bits(d, 24, 8) * 0.5 - 40, 'brickTMax': bits(d, 16, 8) * 0.5 - 40}


def d3a1(d):  # VCFRONT_hpBattHeatingPowerTrgt, mux bit 0 = 1, 41|7 ×100 W
    if len(d) < 7 or bits(d, 0, 1) != 1:
        return {}
    return {'heater_W': bits(d, 41, 7) * 100}


def d472(d):  # BMS_chargeInfo: voltageRegCurrentTarget 8|12 ×0.5 A, user mode 32|3, mode 35|5
    if len(d) < 5:
        return {}
    return {'regTarget_A': bits(d, 8, 12) * 0.5, 'userMode': bits(d, 32, 3), 'mode': bits(d, 35, 5)}


DECODERS = {0x132: d132, 0x212: d212, 0x292: d292, 0x312: d312, 0x332: d332, 0x3A1: d3a1, 0x472: d472}
COLUMNS = ['SoC', 'packV', 'packA', 'kW', 'regTarget_A', 'mode', 'userMode', 'chgAvail_kW', 'instCap_kW',
           'minPack', 'maxPack', 'inletHeatT', 'cellHeatT', 'brickTMin', 'brickTMax', 'heater_W']
ENUMS = ('mode', 'userMode')
RAW_IDS = (0x27D, 0x29D, 0x472)


def local(t, offset_h):
    return datetime.datetime.fromtimestamp(t, datetime.timezone(datetime.timedelta(hours=offset_h))).strftime('%H:%M:%S')


def main():
    ap = argparse.ArgumentParser(description=__doc__.split('\n\n')[0])
    ap.add_argument('log')
    ap.add_argument('bin_seconds', nargs='?', type=float, default=10.0)
    ap.add_argument('--bus', default='can1', help='vehicle bus name in the log (can1 in comma recordings)')
    ap.add_argument('--utc-offset', type=float, default=-7.0, help='hours, for the time column (phone was MST)')
    args = ap.parse_args()
    if args.bin_seconds <= 0:
        sys.exit('bin_seconds must be > 0')

    bins = collections.OrderedDict()  # bin start -> {column: [sum, n]}
    last = {}                         # latest value per column, for the enum change list
    changes = []
    raw = {i: collections.Counter() for i in RAW_IDS}
    frames = 0
    try:
        lines = open_log(args.log)
    except OSError as e:
        sys.exit(f'cannot read {args.log}: {e.strerror}')
    for line in lines:
        if not line.startswith('('):
            continue  # markers (#) and anything else
        close = line.find(')')
        parts = line[close + 1:].split()
        if close < 2 or len(parts) < 2 or parts[0] != args.bus:
            continue
        ident, _, payload = parts[1].partition('#')
        try:
            t = float(line[1:close])
            fid = int(ident, 16)
            data = bytes.fromhex(payload)
        except ValueError:
            continue  # a cut-off last line or a CAN FD flag field
        frames += 1
        if fid in raw:
            raw[fid][payload.upper()] += 1
        decode = DECODERS.get(fid)
        if not decode:
            continue
        start = t - t % args.bin_seconds
        row = bins.setdefault(start, {})
        for col, val in decode(data).items():
            acc = row.setdefault(col, [0.0, 0])
            acc[0] += val
            acc[1] += 1
            if col in ENUMS and last.get(col) != val:
                changes.append((t, col, last.get(col), val))
            last[col] = val
    if not frames:
        sys.exit(f'no frames on {args.bus} in {args.log}')

    print('time      ' + ' '.join(f'{c:>11}' for c in COLUMNS))
    for start, row in bins.items():
        cells = []
        for c in COLUMNS:
            acc = row.get(c)
            cells.append(f'{acc[0] / acc[1]:11.2f}' if acc else f'{"":>11}')
        print(local(start, args.utc_offset) + '  ' + ' '.join(cells))
    print('\nLimit-mode changes (0x472):')
    for t, col, old, new in changes:
        print(f'  {local(t, args.utc_offset)} ({t:.3f})  {col}: {old} -> {new}')
    for fid, counter in raw.items():
        print(f'\n0x{fid:03X} distinct frames on {args.bus}: {len(counter)}')
        for payload, n in counter.most_common(5):
            print(f'  {payload}  x{n}')


if __name__ == '__main__':
    main()
