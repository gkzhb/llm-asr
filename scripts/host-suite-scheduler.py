#!/usr/bin/env python3
"""Bounded independent host suites; no cache, shell evaluation or gate reduction.

Caller owns the outer heavy lease. This process does not return until every
observed descendant is reaped. Nested compiler sessions are tracked by ancestry
and PID/start identity, not just one process group. Controlled local tools only;
this is not a sandbox for malicious double-fork/setsid escape.
"""
import argparse
import ctypes
import hashlib
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import time

ROOT = Path(__file__).resolve().parents[1]


def write_json(path, value):
    path.write_text(json.dumps(value, indent=2) + '\n')


def read_process_table():
    table = {}
    for path in Path('/proc').iterdir():
        if not path.name.isdecimal():
            continue
        try:
            fields = (path / 'stat').read_text().rsplit(')', 1)[1].split()
            rss = int((path / 'statm').read_text().split()[1]) * os.sysconf('SC_PAGE_SIZE') // 1024
            table[int(path.name)] = {'pid': int(path.name), 'parent': int(fields[1]),
                                     'session': int(fields[3]), 'start': int(fields[19]), 'rss_kib': rss}
        except (FileNotFoundError, ProcessLookupError):
            continue
    return table


def process_table():
    return read_process_table()


def observe(stage, table, direct_roots=()):
    return observe_owned(stage, table, direct_roots)


def observe_owned(stage, table, direct_roots=()):
    known = stage['known']
    root = table.get(stage['process'].pid)
    # Capture the still-Popen-owned snapshot identity BEFORE poll can reap the
    # root. Its descendants may still be parented to that root in this snapshot.
    if root is not None and stage['process'].returncode is None:
        known.setdefault((root['pid'], root['start']), root)
    stage['process'].poll()  # Direct root status belongs to Popen, never adopted wait.
    parents = {pid for pid, start in known if pid in table and table[pid]['start'] == start}
    changed = True
    while changed:
        changed = False
        for pid, entry in table.items():
            key = (pid, entry['start'])
            if key not in known and entry['parent'] in parents:
                known[key] = entry
                parents.add(pid)
                changed = True
    alive = []
    for key in known:
        pid, start = key
        if pid == stage['process'].pid:
            continue
        entry = table.get(pid)
        # Historical identities remain in the ledger, never in wait ownership.
        # Every direct Popen root must keep its exit status for its own poll/wait.
        if entry is None or entry['start'] != start or pid in direct_roots:
            continue
        try:
            os.waitpid(pid, os.WNOHANG)
        except ChildProcessError:
            pass
        alive.append(entry)
    # A just-reaped zombie may remain in this snapshot, so confirmation uses the
    # next observation. A direct child is complete only after Popen actually wait.
    root = table.get(stage['process'].pid)
    if root is not None and (root['pid'], root['start']) in known:
        alive.append(root)
    stage['alive'] = alive
    stage['peak_rss_kib'] = max(stage['peak_rss_kib'], sum(p['rss_kib'] for p in alive))
    return stage['process'].returncode is not None and not alive


def adopt_orphans(active, table):
    # A descendant can exit/reparent before its first sampling. Subreaper
    # adoption catches even nested setsid descendants without reading cmdline.
    # Attribution is conservative; all stages share the same outer lease.
    known = {key for stage in active for key in stage['known']}
    roots = {stage['process'].pid for stage in active}
    for pid, entry in table.items():
        key = (pid, entry['start'])
        if active and entry['parent'] == os.getpid() and pid not in roots and key not in known:
            active[0]['known'][key] = entry


def signal_owned(stage, number):
    for entry in stage['alive']:
        try:
            fd = os.pidfd_open(entry['pid'])
            try:
                current = read_process_table().get(entry['pid'])
                if current is not None and current['start'] == entry['start']:
                    signal.pidfd_send_signal(fd, number)
            finally:
                os.close(fd)
        except ProcessLookupError:
            pass


def validate_inventory(inventory):
    labels, evidence = set(), []
    for item in inventory:
        label = item['label']
        if not label or any(c not in 'abcdefghijklmnopqrstuvwxyz0123456789-_' for c in label) or label in labels:
            raise ValueError('unique safe stage label required')
        labels.add(label)
        if not item['argv'] or not all(isinstance(x, str) and x for x in item['argv']):
            raise ValueError('nonempty explicit argv required')
        if not isinstance(item['timeout'], (float, int)) or not 0 < item['timeout'] < 86400:
            raise ValueError('finite original stage timeout required')
        directory = Path(item['evidence']).absolute()
        if directory.exists() or any(p.is_symlink() for p in [directory, *directory.parents]):
            raise ValueError('fresh non-symlink suite evidence required')
        if any(directory == p or directory in p.parents or p in directory.parents for p in evidence):
            raise ValueError('independent nonoverlapping suite roots required')
        evidence.append(directory)
    if not inventory:
        raise ValueError('empty inventory is not verification')


def bva_inventory(directory):
    return [{'label': name + '-' + mode, 'timeout': 4200,
             'evidence': str(directory / (name + '-' + mode)),
             'argv': [sys.executable, flag, str(ROOT / 'tests' / script), '--evidence-dir',
                      str(directory / (name + '-' + mode))]}
            for mode, flag in [('ordinary', '-B'), ('optimized', '-O')]
            for name, script in [('navigation', 'app_navigation_contract_test.py'),
                                 ('ime', 'ime_ui_contract_test.py'), ('floating', 'ime_floating_contract_test.py')]]


def close_streams(streams, primary):
    """Attempt each acquired stream without replacing the triggering failure."""
    for stream in streams:
        try:
            stream.close()
        except BaseException as error:
            primary.add_note('stream close secondary: ' + type(error).__name__ + ': ' + str(error))


def start_stage(item, directory, origin, active):
    label = item['label']
    streams = []
    try:
        for suffix in ('.stdout', '.stderr'):
            streams.append((directory / (label + suffix)).open('wb'))
        started = time.monotonic()
        stage = {'item': item, 'process': None, 'streams': streams, 'started': started,
                 'known': {}, 'alive': [], 'peak_rss_kib': 0, 'start_seconds': started - origin}
        # Publish the ownership slot BEFORE launch; after successful Popen the
        # assignment is the only operation before this tree is cleanup-owned.
        active.append(stage)
        stage['process'] = subprocess.Popen(item['argv'], cwd=ROOT, stdout=streams[0], stderr=streams[1], start_new_session=True)
    except BaseException as primary:
        close_streams(streams, primary)
        raise
    table = process_table()
    entry = table.get(stage['process'].pid)
    if entry is not None:
        stage['known'][(entry['pid'], entry['start'])] = entry
    print('HOST_STAGE_START ' + label + ' timeout=' + str(item['timeout']) + ' evidence=' + item['evidence'], flush=True)
    return stage


def close_stage(stage, directory, origin, reason):
    for stream in stage['streams']:
        stream.close()
    label = stage['item']['label']
    result = {**stage['item'], 'exit': stage['process'].returncode, 'reason': reason,
              'owned_exited': True, 'root_reaped': True, 'known': list(stage['known'].values()),
              'start_seconds': stage['start_seconds'], 'end_seconds': time.monotonic() - origin,
              'elapsed_seconds': time.monotonic() - stage['started'], 'peak_rss_kib': stage['peak_rss_kib']}
    for suffix in ('stdout', 'stderr'):
        result[suffix + '_sha256'] = hashlib.sha256((directory / (label + '.' + suffix)).read_bytes()).hexdigest()
    write_json(directory / (label + '.json'), result)
    print('HOST_STAGE_END ' + label + ' exit=' + str(result['exit']) + ' elapsed=' + str(round(result['elapsed_seconds'], 3)), flush=True)
    return result


def cleanup_stages(active, directory, origin, primary):
    """Fail closed: evidence/observer faults cannot abandon a remaining tree.

    On scan/OS uncertainty keep ownership and retry; never return to the caller's
    lease finalizer until an empty identity scan and actual Popen wait agree.
    Secondary failures are notes on the original exception, not replacement errors.
    """
    errors = set()

    def secondary(error):
        detail = type(error).__name__ + ': ' + str(error)
        if detail not in errors:
            errors.add(detail)
            primary.add_note('cleanup secondary: ' + detail)

    while active:
        # Failed launches own streams but no process. No fallible evidence is
        # required to forget such an empty slot.
        for stage in list(active):
            if stage['process'] is None:
                close_streams(stage['streams'], primary)
                active.remove(stage)
        if not active:
            break
        try:
            try:
                table = process_table()
            except BaseException as error:
                secondary(error)
                table = read_process_table()
            adopt_orphans(active, table)
        except BaseException as error:
            secondary(error)
            # Direct roots are still owned by Popen even if scanning fails.
            for stage in active:
                try:
                    stage['process'].kill()
                except BaseException as kill_error:
                    secondary(kill_error)
            time.sleep(0.05)
            continue
        roots = {stage['process'].pid for stage in active}
        for stage in list(active):
            try:
                done = observe(stage, table, roots)
            except BaseException as error:
                secondary(error)
                try:
                    done = observe_owned(stage, table, roots)
                except BaseException as fallback_error:
                    secondary(fallback_error)
                    continue
            if done:
                # Confirm the direct root with wait, not just an inferred ledger.
                try:
                    stage['process'].wait(timeout=0)
                except BaseException as error:
                    secondary(error)
                    continue
                active.remove(stage)
                try:
                    close_stage(stage, directory, origin, 'scheduler-error')
                except BaseException as error:
                    secondary(error)
                finally:
                    for stream in stage['streams']:
                        try:
                            stream.close()
                        except BaseException as error:
                            secondary(error)
            else:
                # One broken pidfd/identity read must not starve other members
                # or the remaining stages. Unknown OS failures retain ownership.
                for entry in stage['alive']:
                    try:
                        signal_owned({'alive': [entry]}, signal.SIGKILL)
                    except BaseException as error:
                        secondary(error)
        if active:
            time.sleep(0.05)


def run(inventory, directory, jobs):
    validate_inventory(inventory)
    if jobs not in (1, 2):
        raise ValueError('host concurrency must be 1 or 2')
    requested_jobs = jobs
    # The enclosing cabinet may pin all children to a single CPU.
    jobs = min(requested_jobs, len(os.sched_getaffinity(0)))
    if ctypes.CDLL(None, use_errno=True).prctl(36, 1, 0, 0, 0) != 0:
        raise RuntimeError('Linux child subreaper unavailable')
    directory.mkdir(parents=True, exist_ok=False)
    write_json(directory / 'inventory.json', inventory)
    origin = time.monotonic()
    pending, active, results = list(inventory), [], []
    cancellation = []
    previous = {}
    for number in (signal.SIGTERM, signal.SIGINT, signal.SIGHUP):
        previous[number] = signal.signal(number, lambda n, _f: cancellation.append(n))
    code, reason, stopping, peak_rss, next_progress = 0, 'completed', None, 0, origin + 30
    try:
        while pending or active:
            now = time.monotonic()
            if cancellation and stopping is None:
                code, reason, stopping = 128 + cancellation[0], 'signal-' + str(cancellation[0]), now
            table = process_table()
            adopt_orphans(active, table)
            for stage in list(active):
                done = observe(stage, table, {s['process'].pid for s in active})
                if done:
                    active.remove(stage)
                    result = close_stage(stage, directory, origin, reason if stopping is not None else 'exited')
                    results.append(result)
                    if result['exit'] != 0 and stopping is None:
                        code, reason, stopping = result['exit'] if result['exit'] > 0 else 128 - result['exit'], 'first-failure', now
                elif stage['process'].returncode not in (None, 0) and stopping is None:
                    status = stage['process'].returncode
                    code, reason, stopping = status if status > 0 else 128 - status, 'first-failure', now
                elif now - stage['started'] >= stage['item']['timeout'] and stopping is None:
                    code, reason, stopping = 124, 'timeout-' + stage['item']['label'], now
            peak_rss = max(peak_rss, sum(sum(p['rss_kib'] for p in s['alive']) for s in active))
            if stopping is not None:
                # Notify every known descendant, including compiler-owned nested
                # sessions; after bounded grace escalate, then keep observing/reaping.
                # Never return/release caller's heavy lease with an owned tree alive.
                for stage in active:
                    signal_owned(stage, signal.SIGTERM if now - stopping < 5 else signal.SIGKILL)
                pending.clear()
            while pending and len(active) < jobs and stopping is None:
                start_stage(pending.pop(0), directory, origin, active)
            if now >= next_progress:
                print('HOST_PROGRESS elapsed=' + str(round(now - origin, 1)) + ' active=' + ','.join(s['item']['label'] for s in active) + ' completed=' + str(len(results)) + ' state=' + reason, flush=True)
                next_progress = now + 30
            if active:
                time.sleep(0.05)
    except BaseException as primary:
        cleanup_stages(active, directory, origin, primary)
        raise
    finally:
        for number, handler in previous.items():
            signal.signal(number, handler)
    summary = {'exit': code, 'reason': reason, 'jobs': jobs, 'requested_jobs': requested_jobs,
               'elapsed_seconds': time.monotonic() - origin,
               'peak_sampled_tree_rss_kib': peak_rss, 'sample_interval_seconds': 0.05,
               'inventory_count': len(inventory), 'completed_count': len(results),
               'all_owned_exited': True, 'stages': results}
    write_json(directory / 'result.json', summary)
    return code


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--jobs', type=int, choices=(1, 2), default=2)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--manifest', type=Path, help='explicit independent host stage inventory; default is complete BVA normal/-O')
    args = parser.parse_args()
    directory = args.evidence_dir.absolute()
    inventory = json.loads(args.manifest.read_text()) if args.manifest else bva_inventory(directory / 'suites')
    return run(inventory, directory, args.jobs)


if __name__ == '__main__':
    raise SystemExit(main())
