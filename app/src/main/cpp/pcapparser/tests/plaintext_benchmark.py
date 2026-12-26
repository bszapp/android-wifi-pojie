#!/usr/bin/env python3
"""Measure local plaintext UDP imports and bounded queries using stress_test.py generate fixtures."""

import argparse
import base64
from concurrent.futures import ThreadPoolExecutor, wait
import json
import math
import os
from pathlib import Path
import resource
import sqlite3
import statistics
import struct
import time

from native_reference import Native, load_library
from stress_test import allocated


def stats(samples):
    if not samples:
        return None
    return dict(n=len(samples), medianMs=round(statistics.median(samples), 4),
                p95Ms=round(sorted(samples)[math.ceil(.95 * len(samples)) - 1], 4), maxMs=round(max(samples), 4))


def timed(samples, function, **kwargs):
    start = time.perf_counter_ns()
    result = function(**kwargs)
    samples.append((time.perf_counter_ns() - start) / 1e6)
    return result


def frame(stream, multiplier):
    sec, fraction, size, original = struct.unpack('<IIII', stream.read(16))
    data = stream.read(size)
    assert len(data) == size
    return sec, fraction * multiplier, original, data


def validate(session, directory, fixture, manifest, health):
    count = health['retainedPackets']
    skipped = health['evictedPackets']
    size = manifest['payloadBytes']
    assert count and count + skipped == manifest['packets'] == health['packets']
    assert not health['droppedPackets'] and health['capturedBytes'] == manifest['capturedBytes']
    assert health['retainedCaptureBytes'] == health['nonHandshakeBytes'] == count * (size + 76)
    assert health['diskBytes'] <= health['diskLimitBytes'] and allocated(directory / 'db') <= health['diskLimitBytes']
    assert health['recordCount'] == min(manifest['devices'], count)
    assert session.query(op='integrity') == dict(integrity='ok', foreignKeyViolations=0)
    output = directory / 'export.pcap'
    session.export(output)
    assert output.stat().st_size == health['retainedCaptureBytes'] + 24
    with fixture.open('rb') as original, output.open('rb') as saved:
        assert original.read(4) == bytes.fromhex('d4c3b2a1') and saved.read(4) == bytes.fromhex('4d3cb2a1')
        assert original.read(20)[-4:] == saved.read(20)[-4:] == struct.pack('<I', 105)
        original.seek(skipped * (size + 76), 1)
        for _ in range(count):
            assert frame(original, 1000) == frame(saved, 1)
        assert not original.read(1) and not saved.read(1)
    db = sqlite3.connect(f"file:{directory / 'db' / 'capture.sqlite'}?mode=ro", uri=True)
    try:
        # Native chunks may be shorter than a datagram. Compare them in channel order, one frame at a time.
        rows = db.execute("SELECT packet,data FROM chunks WHERE channel='rawUpload' ORDER BY packet,start")
        with fixture.open('rb') as source:
            source.seek(24 + skipped * (size + 76))
            for number in range(skipped + 1, manifest['packets'] + 1):
                data = frame(source, 1000)[-1][60:]
                offset = 0
                while offset < size:
                    packet, part = next(rows)
                    assert packet == number and part and data[offset:offset + len(part)] == part
                    offset += len(part)
            assert next(rows, None) is None
    finally:
        db.close()


def measure_tail(session, fixture, manifest, record, queries):
    # The generator rotates device IDs in order, starting at 02:f1:00:00:00:01.
    device = int(record['deviceMac'].replace(':', '')[-8:], 16) - 1
    assert 0 <= device < manifest['devices']
    last = manifest['packets'] - 1
    index = last - (last - device) % manifest['devices']
    size = manifest['payloadBytes']
    limit = min(256, size)
    with fixture.open('rb') as source:
        source.seek(24 + index * (size + 76))
        expected = frame(source, 1000)[-1][-limit:]
    request = dict(op='detail', id=record['id'], channel='rawUpload')
    total = session.query(**request, limit=1)['totalBytes']
    assert total >= size
    samples = []
    for _ in range(queries):
        result = timed(samples, session.query, **request, cursor=total - limit, limit=limit)
        assert result['complete'] and result['nextCursor'] == total and result['cursor'] == total - limit
        assert base64.b64decode(result['dataBase64'], validate=True) == expected
    return stats(samples)


def measure_bridge(session, page, queries):
    records = page['values']
    ids = [int(row['id']) for row in records]
    cursor = session.query(op='recordUpdates', after=-1)['cursor']
    by_id, updates = [], []
    for _ in range(queries):
        result = timed(by_id, session.query, op='communicationRecords', ids=ids, keyword='',
                       sessionGeneration=page['sessionGeneration'])
        assert not result['reset'] and result['processedIds'] == ids
        assert result['records'] == [dict(row, matchesSearch=True) for row in records]
        update = timed(updates, session.query, op='recordUpdates', after=cursor)
        assert not update['reset'] and not update['ids'] and update['cursor'] == cursor
    return stats(by_id), stats(updates)


def measure_search(session, queries):
    if not queries:
        return None
    window = session.query(op='communicationRange')
    through = window['latestId']
    result = {}
    # These single terms only match the generated payload. Use the separate records
    # query as a reference, including when rolling has removed a prefix of the file.
    for label, keyword in [('absent', 'noSuchFixtureWord'), ('rare', 'block-1'), ('common', 'payload')]:
        reference = session.query(op='records', keyword=keyword, limit=100, includeCount=False)['values']
        expected = [dict(id=int(row['id']), version=row['revision']) for row in reference]
        samples = []
        for _ in range(queries):
            value = timed(samples, session.query, op='communicationSearch', keyword=keyword, after=0,
                          through=through, sessionGeneration=window['sessionGeneration'])
            end = value['nextId']
            assert not value['reset'] and 0 < end <= through and value['throughId'] == through
            assert value['hits'] == [row for row in expected if row['id'] <= end]
            if len(value['hits']) == 100:
                assert end == value['hits'][-1]['id']
            elif through <= 512:
                assert end == through
        result[label] = dict(keyword=keyword, hits=len(value['hits']), nextId=end, **stats(samples))
    return result


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('library', type=Path)
    parser.add_argument('fixture', type=Path)
    parser.add_argument('directory', type=Path)
    parser.add_argument('--disk-mib', type=int, default=256)
    parser.add_argument('--memory-mib', type=int, default=32)
    parser.add_argument('--poll-ms', type=int, default=60, help='Zero disables queries during import')
    parser.add_argument('--queries', type=int, default=100)
    parser.add_argument('--search-queries', type=int, default=0, help='Repetitions per generated search term')
    args = parser.parse_args()
    if not __debug__ or args.poll_ms < 0 or args.queries <= 0 or args.search_queries < 0 or args.directory.exists():
        parser.error('Use assertions, a fresh output directory and valid sampling settings')
    manifest = json.loads((args.fixture / 'manifest.json').read_text())
    path = args.fixture / 'stress.pcap'
    assert path.stat().st_size == manifest['fileBytes']
    args.directory.mkdir(parents=True)
    lib = load_library(args.library)
    opening = time.perf_counter()
    session = Native(lib, args.directory / 'db', args.disk_mib << 20, args.memory_mib << 20)
    opened_ms = (time.perf_counter() - opening) * 1000
    polling, idle, pages = [], [], []
    try:
        def ingest():
            session.invoke(lib.pcapparser_import, 1, os.fsencode(path))
            return session.wait_history()

        with ThreadPoolExecutor(max_workers=1) as pool:
            started = time.perf_counter()
            job = pool.submit(ingest)
            if args.poll_ms:
                while not wait([job], timeout=args.poll_ms / 1000).done:
                    state = timed(polling, session.query, op='health')
                    assert state['retainedCaptureBytes'] == state['nonHandshakeBytes'] == state['retainedPackets'] * (manifest['payloadBytes'] + 76)
                    assert state['diskBytes'] <= state['diskLimitBytes']
            health = job.result()
            elapsed = time.perf_counter() - started
        for _ in range(args.queries):
            timed(idle, session.query, op='health')
        for _ in range(args.queries):
            page = timed(pages, session.query, op='records', kind='udp', limit=20, includeCount=False)
            assert len(page['values']) == min(health['recordCount'], 20)
        tail = measure_tail(session, path, manifest, page['values'][0], args.queries)
        by_id, updates = measure_bridge(session, page, args.queries)
        search = measure_search(session, args.search_queries)
        peak = resource.getrusage(resource.RUSAGE_SELF).ru_maxrss
        validate(session, args.directory, path, manifest, health)
        print(json.dumps(dict(status='passed', fixture=manifest, pollMs=args.poll_ms, diskMiB=args.disk_mib,
            memoryMiB=args.memory_mib, openMs=round(opened_ms, 3), elapsedSeconds=round(elapsed, 5), packetsPerSecond=round(health['packets'] / elapsed, 2),
            inputMiBPerSecond=round(health['capturedBytes'] / elapsed / 1048576, 4), duringImport=stats(polling),
            idleHealth=stats(idle), recordsPage=stats(pages), rawUploadTail=tail, communicationRecords=by_id,
            recordUpdates=updates, communicationSearch=search, peakRssKiB=peak, records=health['recordCount'],
            diskBytes=health['diskBytes'], retained=health['retainedPackets'], evicted=health['evictedPackets'])))
    finally:
        session.close()


if __name__ == '__main__':
    main()
