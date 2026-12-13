#!/usr/bin/env python3
"""Real scheduler subprocess overlap, inventory, failures and nested-tree cleanup.

Synthetic workers exercise lifecycle only, not production JVM behavior reds.
Both ordinary and -O use unittest assertions (never Python assert statements).
"""
import importlib.util
import json
import os
from pathlib import Path
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from unittest import mock

ROOT = Path(__file__).resolve().parents[1]
SPEC = importlib.util.spec_from_file_location('host_scheduler', ROOT / 'scripts/host-suite-scheduler.py')
scheduler = importlib.util.module_from_spec(SPEC)
SPEC.loader.exec_module(scheduler)

WORKER = r'''
import json, os, signal, subprocess, sys, time
from pathlib import Path
out=Path(sys.argv[1]);out.mkdir(parents=True)
(out/'started').write_text(str(time.monotonic()))
mode=sys.argv[2]
if mode=='tree':
 child=subprocess.Popen([sys.executable,'-c',
  'import os,signal,time;from pathlib import Path;signal.signal(signal.SIGTERM,signal.SIG_IGN);Path('+repr(str(out/'child'))+').write_text(str(os.getpid()));time.sleep(60)'],start_new_session=True)
 while not (out/'child').exists():time.sleep(.01)
 (out/'ready').write_text('yes')
 if len(sys.argv)>3 and sys.argv[3]=='parent-exit':sys.exit(0)
 signal.signal(signal.SIGTERM,signal.SIG_IGN)
 time.sleep(60)
else:
 time.sleep(float(sys.argv[3]))
 (out/'finished').write_text(str(time.monotonic()))
 sys.exit(int(sys.argv[4]))
'''


class InjectedFailure(RuntimeError):
    pass


class LifecycleFaultContract(unittest.TestCase):
    """Assertions are recorded before independent emergency cleanup/lease release."""

    def fault_case(self, fault):
        with tempfile.TemporaryDirectory(prefix='scheduler-injection-') as temp:
            directory = Path(temp)
            worker = directory / 'worker.py'
            worker.write_text(WORKER)
            processes, identities, waits, stages = [], {}, [], []
            real_popen, real_table = subprocess.Popen, scheduler.process_table
            real_observe, real_print = scheduler.observe, print
            ready = False
            cleanup = False
            primary = InjectedFailure('PRIMARY-' + fault)

            def launch(*args, **kwargs):
                nonlocal ready
                process = real_popen(*args, **kwargs)
                processes.append(process)
                actual_wait = process.wait

                def wait(*a, **k):
                    result = actual_wait(*a, **k)
                    waits.append(process.pid)
                    return result

                process.wait = wait
                end = time.monotonic() + 5
                out = Path(args[0][2])
                while not (out / 'ready').exists():
                    self.assertLess(time.monotonic(), end, 'synthetic nested worker readiness')
                    time.sleep(.01)
                table = real_table()
                for pid in (process.pid, int((out / 'child').read_text())):
                    identities[pid] = table[pid]
                ready = True
                return process

            def table():
                nonlocal cleanup
                if ready and fault in ('post-observation', 'secondary-observer', 'secondary-evidence'):
                    cleanup = True
                    raise primary
                return real_table()

            def announce(*args, **kwargs):
                nonlocal cleanup
                if args and str(args[0]).startswith('HOST_STAGE_START'):
                    # For secondary failures both trees must be started first.
                    if fault == 'announcement' or len(processes) == 2:
                        cleanup = True
                        raise primary
                return real_print(*args, **kwargs)

            def observe(stage, *args, **kwargs):
                stages.append(stage)
                if cleanup and fault == 'secondary-observer':
                    raise OSError('SECONDARY observer unavailable')
                return real_observe(stage, *args, **kwargs)

            original_write = scheduler.write_json

            def evidence(path, value):
                if cleanup and path.name != 'inventory.json':
                    raise OSError('SECONDARY evidence unavailable')
                return original_write(path, value)

            # Secondary cases fail on second announcement, after two owned trees.
            def observation():
                if fault.startswith('secondary-'):
                    return real_table()
                return table()

            inventory = [{'label': name, 'argv': [sys.executable, str(worker), str(directory / name), 'tree'],
                          'evidence': str(directory / name), 'timeout': 10} for name in ('a', 'b')]
            output = directory / 'schedule'
            report = {'fault': fault, 'emergency_cleanup_started': False, 'lease_released': False}
            try:
                # These synthetic faults must exercise two cleanup slots even
                # inside the production single-CPU cabinet.
                with mock.patch.object(scheduler.os, 'sched_getaffinity', return_value={0, 1}), \
                     mock.patch.object(scheduler.subprocess, 'Popen', side_effect=launch), \
                     mock.patch.object(scheduler, 'process_table', side_effect=observation), \
                     mock.patch.object(scheduler, 'observe', side_effect=observe), \
                     mock.patch.object(scheduler, 'print', side_effect=announce, create=True), \
                     mock.patch.object(scheduler, 'write_json', side_effect=evidence):
                    try:
                        scheduler.run(inventory, output, 2)
                    except BaseException as error:
                        report['primary_preserved'] = error is primary
                    else:
                        report['primary_preserved'] = False
                current = real_table()
                alive = [entry for pid, entry in identities.items()
                         if pid in current and current[pid]['start'] == entry['start']]
                report.update(known=list(identities.values()), alive_before_emergency=alive,
                              direct_root_statuses=[p.returncode for p in processes],
                              wait_confirmed=[p.pid in waits for p in processes],
                              success_summary=(output / 'result.json').exists())
                # Snapshot is saved even for a red, BEFORE any emergency finalizer.
                evidence_root = os.environ.get('SCHEDULER_FAULT_EVIDENCE')
                if evidence_root:
                    path = Path(evidence_root) / ('ordinary' if __debug__ else 'optimized')
                    path.mkdir(parents=True, exist_ok=True)
                    (path / (fault + '.json')).write_text(json.dumps(report, indent=2) + '\n')
                self.assertFalse(alive, 'R1_OWNED_EXIT_BEFORE_EMERGENCY_AND_LEASE_RELEASE')
                self.assertTrue(all(p.returncode is not None for p in processes), 'R1_DIRECT_ROOT_REAPED')
                self.assertTrue(all(p.pid in waits for p in processes), 'R1_DIRECT_ROOT_WAIT_CONFIRMED')
                self.assertTrue(report['primary_preserved'], 'R1_PRIMARY_ERROR_PRESERVED')
                self.assertFalse(report['success_summary'], 'R1_NO_SUCCESS_SUMMARY')
                report['lease_released'] = True  # simulated lease release, AFTER assertions
                if evidence_root:
                    (path / (fault + '.json')).write_text(json.dumps(report, indent=2) + '\n')
            finally:
                # Emergency cleanup is intentionally NOT acceptance evidence.
                for pid, entry in identities.items():
                    current = real_table().get(pid)
                    if current is not None and current['start'] == entry['start']:
                        try:
                            os.kill(pid, signal.SIGKILL)
                        except ProcessLookupError:
                            pass
                for process in processes:
                    process.wait(timeout=5)
                end = time.monotonic() + 5
                while any(pid in real_table() and real_table()[pid]['start'] == e['start'] for pid, e in identities.items()):
                    for pid in identities:
                        try:
                            os.waitpid(pid, os.WNOHANG)
                        except ChildProcessError:
                            pass
                    self.assertLess(time.monotonic(), end, 'emergency fixture reap timeout')
                    time.sleep(.01)

    def test_post_launch_observation_failure(self):
        self.fault_case('post-observation')

    def test_post_launch_announcement_failure(self):
        self.fault_case('announcement')

    def test_secondary_observer_failure_cleans_all_trees(self):
        self.fault_case('secondary-observer')

    def test_secondary_evidence_failure_cleans_all_trees(self):
        self.fault_case('secondary-evidence')

    def test_stale_identity_never_waits_other_stage_status(self):
        process = mock.Mock(pid=101, returncode=0)
        stage = {'process': process, 'known': {(202, 11): {'pid': 202, 'start': 11}},
                 'alive': [], 'peak_rss_kib': 0}
        table = {202: {'pid': 202, 'start': 22, 'parent': 999, 'rss_kib': 0}}
        with mock.patch.object(scheduler.os, 'waitpid', return_value=(202, 7 << 8)) as wait:
            scheduler.observe(stage, table)
        self.assertEqual(wait.call_args_list, [], 'R2_STALE_IDENTITY_MUST_NOT_CONSUME_OTHER_ROOT_STATUS')
        self.assertEqual(stage['alive'], [])

    def test_nonzero_other_root_preserves_first_failure_no_refill(self):
        with tempfile.TemporaryDirectory(prefix='scheduler-status-') as temp:
            base = Path(temp)
            inventory = [{'label': name, 'argv': [sys.executable, '-c',
                          'import time,sys;time.sleep(' + ('.3' if name == 'a' else '.15') + ');sys.exit(' + str(code) + ')'],
                          'evidence': str(base / name), 'timeout': 10}
                         for name, code in [('a', 0), ('bad', 7), ('never', 0)]]
            real_observe = scheduler.observe
            real_start = scheduler.start_stage
            roots, stolen = [], []
            import inspect
            real_wait = os.waitpid

            def start(*args, **kwargs):
                result = real_start(*args, **kwargs)
                stage = args[3][-1] if len(args) > 3 else result
                roots.append(stage)
                return result

            def observe(stage, table, *args):
                if stage['item']['label'] == 'a' and len(roots) > 1:
                    other = roots[1]['process']
                    stage['known'][(other.pid, -1)] = {'pid': other.pid, 'start': -1}
                return real_observe(stage, table, *args)

            def wait(pid, flags):
                # Controlled reused-PID seam: wrong observer consumes status.
                if inspect.currentframe().f_back.f_code.co_name not in ('observe', 'observe_owned'):
                    # mock's call frames intervene; only calls with an observer in
                    # the stack and without Popen's _try_wait are fault targets.
                    names = [f.function for f in inspect.stack()]
                    if '_try_wait' in names or not any(n in ('observe', 'observe_owned') for n in names):
                        return real_wait(pid, flags)
                other = next((s['process'] for s in roots if s['process'].pid == pid), None)
                if other is not None:
                    stolen.append(pid)
                    other.wait(timeout=5)
                    other.returncode = 0
                return pid, 7 << 8

            with mock.patch.object(scheduler.os, 'sched_getaffinity', return_value={0, 1}), \
                 mock.patch.object(scheduler, 'start_stage', side_effect=start), \
                 mock.patch.object(scheduler, 'observe', side_effect=observe), \
                 mock.patch.object(scheduler.os, 'waitpid', side_effect=wait):
                code = scheduler.run(inventory, base / 'schedule', 2)
            self.assertEqual(stolen, [], 'R2_STALE_WAIT_STOLE_NONZERO_AND_ALLOWED_REFILL')
            self.assertEqual(code, 7)
            summary = json.loads((base / 'schedule/result.json').read_text())
            self.assertEqual(sorted(s['label'] for s in summary['stages']), ['a', 'bad'])
            self.assertEqual(next(s['exit'] for s in summary['stages'] if s['label'] == 'bad'), 7)
            self.assertEqual(summary['reason'], 'first-failure')

    def test_direct_popen_root_status_reserved_even_if_known(self):
        process = mock.Mock(pid=101, returncode=0)
        other = mock.Mock(pid=202, returncode=None)
        entry = {'pid': 202, 'start': 22, 'parent': 999, 'rss_kib': 0}
        stage = {'process': process, 'known': {(202, 22): entry}, 'alive': [], 'peak_rss_kib': 0}
        # Old-copy compatibility keeps the red at the wait/status assertion.
        import inspect
        options = {'direct_roots': {101, 202}} if 'direct_roots' in inspect.signature(scheduler.observe).parameters else {}
        def consume(pid, flag):
            other.returncode = 0  # Popen would lose its actual nonzero exit.
            return pid, 7 << 8
        with mock.patch.object(scheduler.os, 'waitpid', side_effect=consume) as wait:
            scheduler.observe(stage, {202: entry}, **options)
        self.assertEqual(wait.call_args_list, [], 'R2_DIRECT_ROOT_STATUS_MUST_STAY_WITH_POPEN')
        other.returncode = 7
        self.assertEqual(other.returncode, 7)


class R1FollowupContract(unittest.TestCase):
    """Controlled no-process seams: no real PID reuse or emergency cleanup needed."""

    def test_empty_known_snapshot_root_exit_transfers_child_before_release(self):
        root = {'pid': 501, 'start': 51, 'parent': os.getpid(), 'rss_kib': 1}
        child = {'pid': 502, 'start': 52, 'parent': 501, 'rss_kib': 1}
        process = mock.Mock(pid=501, returncode=None)
        alive, waited, lease = [True], [], [False]
        snapshots = []

        def poll():
            # Root exits only AFTER cleanup took the root+child snapshot.
            process.returncode = 0
            return 0

        def table():
            if not snapshots:
                value = {501: root, 502: child}
            else:
                value = {502: dict(child, parent=os.getpid())} if alive[0] else {}
            snapshots.append(value)
            return value

        def signal_tree(stage, number):
            if any(p['pid'] == 502 for p in stage['alive']):
                alive[0] = False

        def wait(**kwargs):
            waited.append(501)
            return 0

        process.poll.side_effect = poll
        process.wait.side_effect = wait
        stage = {'process': process, 'known': {}, 'alive': [], 'streams': [], 'peak_rss_kib': 0}
        active = [stage]
        with mock.patch.object(scheduler, 'process_table', side_effect=table), \
             mock.patch.object(scheduler, 'signal_owned', side_effect=signal_tree), \
             mock.patch.object(scheduler, 'close_stage'), \
             mock.patch.object(scheduler.os, 'waitpid', return_value=(0, 0)), \
             mock.patch.object(scheduler.time, 'sleep'):
            scheduler.cleanup_stages(active, Path('/unused-seam'), 0, InjectedFailure('first-observer'))
            # Simulated lease releases only after externally checked child exit.
            self.assertFalse(alive[0], 'R1A_SNAPSHOT_CHILD_MUST_EXIT_BEFORE_CLEANUP_RETURN_AND_LEASE_RELEASE')
            self.assertIn((502, 52), stage['known'], 'R1A_SNAPSHOT_DESCENDANT_HANDOVER')
            self.assertEqual(waited, [501], 'R1A_DIRECT_ROOT_WAIT')
            self.assertFalse(active)
            lease[0] = True
        self.assertTrue(lease[0])

    def stream_failure(self, fail_open):
        primary = InjectedFailure('PRIMARY open' if fail_open else 'PRIMARY Popen')
        first, second = mock.Mock(), mock.Mock()
        first.close.side_effect = OSError('SECONDARY close')
        acquired = [first] if fail_open else [first, second]
        active = []
        effects = [first, primary] if fail_open else acquired
        item = {'label': 'stream', 'argv': ['not-launched']}
        with mock.patch.object(Path, 'open', side_effect=effects), \
             mock.patch.object(scheduler.subprocess, 'Popen', side_effect=primary):
            try:
                scheduler.start_stage(item, Path('/unused-seam'), 0, active)
            except BaseException as error:
                observed = error
            else:
                self.fail('launch/open fault must fail')
        # Capture launch-handler result BEFORE compensation by outer cleanup.
        preserved = observed is primary
        attempted = [stream.close.call_count > 0 for stream in acquired]
        scheduler.cleanup_stages(active, Path('/unused-seam'), 0, primary)
        self.assertTrue(preserved, 'R1B_OPEN_OR_LAUNCH_PRIMARY_MUST_SURVIVE_SECONDARY_CLOSE')
        self.assertTrue(all(attempted), 'R1B_EVERY_ACQUIRED_STREAM_MUST_BE_ATTEMPTED')
        self.assertFalse(active, 'R1B_UNLAUNCHED_SLOT_RETIRED_AFTER_IO_COMPENSATION')

    def test_open_failure_preserves_primary_despite_close_failure(self):
        self.stream_failure(True)

    def test_launch_failure_preserves_primary_and_attempts_both_streams(self):
        self.stream_failure(False)

    def test_unlaunched_slot_compensates_each_stream(self):
        first, second = mock.Mock(), mock.Mock()
        first.close.side_effect = OSError('SECONDARY close')
        primary = InjectedFailure('PRIMARY launch')
        active = [{'process': None, 'streams': [first, second]}]
        scheduler.cleanup_stages(active, Path('/unused-seam'), 0, primary)
        self.assertEqual([first.close.call_count, second.close.call_count], [1, 1],
                         'R1B_UNLAUNCHED_SLOT_MUST_ATTEMPT_ALL_STREAM_CLOSES')
        self.assertFalse(active)


class HostCompilerScope(unittest.TestCase):
    """Observe real driver selection up to the first owned compile, not JVM behavior."""

    def test_untrusted_compiler_cannot_supply_the_private_entry(self):
        import host_kotlin

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            (root / 'bin').mkdir()
            fake = root / 'bin/kotlinc'
            fake.write_text('exit 0\n')
            fake.chmod(0o700)
            with mock.patch.dict(os.environ, KOTLIN_HOME=tmp, PATH=str(fake.parent)):
                with self.assertRaisesRegex(ValueError, 'recorded Nix tool'):
                    host_kotlin.c1_compiler(root, {'kotlinc': {'resolved': str(fake)}})
                self.assertFalse((root / 'host-compiler-bin').exists())

    def test_only_positive_switches_and_focused_poison_opt_in(self):
        import backend_settings_activity_test as settings
        import ime_ui_contract_test as ui

        default = ['bash', str(ROOT / 'scripts/compile-jvm-sources.sh')]
        cases = [
            (settings.nav, settings.suite, (), False),
            (settings.nav, settings.switches, (), True),
            (settings.nav, settings.switches, (True, False), False),
            (settings.nav, settings.switches, (False, True), False),
            (ui, ui.run_suite, (), False),
            (ui, ui.run_suite, ({'UI-R2-tools', 'UI-R2-action', 'Enter-render-order'},), False),
            (ui, ui.run_suite, ({'UI-poison'},), True),
        ]
        for owner, run, args, enabled in cases:
            with self.subTest(driver=run.__name__, args=args), tempfile.TemporaryDirectory() as tmp:
                out = Path(tmp) / 'poison-only'
                adapter = mock.Mock()
                adapter.c1_compiler.return_value = ['c1']
                with mock.patch.object(owner.owned, 'tool_identity', return_value={}), \
                        mock.patch.object(owner, 'load', return_value=adapter), \
                        mock.patch.object(owner.lifecycle, 'run', side_effect=InjectedFailure) as launch:
                    with self.assertRaises(InjectedFailure):
                        run(out, *args)
                prefix = ['c1'] if enabled else default
                self.assertEqual(launch.call_args.args[0][:len(prefix)], prefix)
                self.assertEqual(launch.call_args.args[-1], 270)
                self.assertEqual(adapter.c1_compiler.call_count, int(enabled))


class SchedulerContract(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory(prefix='host-scheduler-contract-')
        self.directory = Path(self.temp.name)
        self.worker = self.directory / 'worker.py'
        self.worker.write_text(WORKER)
        self.processes = []

    def tearDown(self):
        # Emergency test-only cleanup on failure, never acceptance evidence.
        for process in self.processes:
            if process.poll() is None:
                process.kill()
                process.wait(timeout=5)
        for path in self.directory.rglob('child'):
            try:
                os.kill(int(path.read_text()), signal.SIGKILL)
            except ProcessLookupError:
                pass
        self.temp.cleanup()

    def item(self, label, delay=.3, code=0, tree=False, parent_exit=False, timeout=10):
        out = self.directory / (label + '-suite')
        argv = [sys.executable, str(self.worker), str(out)]
        argv += ['tree'] + (['parent-exit'] if parent_exit else []) if tree else ['sleep', str(delay), str(code)]
        return {'label': label, 'evidence': str(out), 'timeout': timeout, 'argv': argv}

    def launch(self, items, jobs=2, *, affinity=None, two_slot_fault_fixture=False):
        manifest = self.directory / 'manifest.json'
        manifest.write_text(json.dumps(items))
        output = self.directory / 'schedule'
        command = [sys.executable, '-O' if not __debug__ else '-B']
        script = str(ROOT / 'scripts/host-suite-scheduler.py')
        if two_slot_fault_fixture:
            # Keep the real subprocess/cleanup faults on two slots, without
            # expanding the cabinet affinity or masking the real-cap tests.
            command += ['-c', 'import os,runpy,sys; os.sched_getaffinity=lambda _: {0,1}; '
                        'sys.argv=sys.argv[1:]; runpy.run_path(sys.argv[0],run_name="__main__")']
        command += [script, '--manifest', str(manifest), '--jobs', str(jobs), '--evidence-dir', str(output)]
        pin = None if affinity is None else lambda: os.sched_setaffinity(0, affinity)
        process = subprocess.Popen(command, stdout=subprocess.PIPE, stderr=subprocess.PIPE, preexec_fn=pin)
        self.processes.append(process)
        return process, output

    def finish(self, process, output, code):
        stdout, stderr = process.communicate(timeout=20)
        self.assertEqual(process.returncode, code, (stdout + stderr).decode())
        result = json.loads((output / 'result.json').read_text())
        self.assertEqual(result['exit'], code)
        self.assertTrue(result['all_owned_exited'])
        for stage in result['stages']:
            self.assertTrue(stage['owned_exited'])
            self.assertTrue(stage['root_reaped'])
            self.assertEqual(len(stage['stdout_sha256']), 64)
            for entry in stage['known']:
                current = scheduler.process_table().get(entry['pid'])
                self.assertTrue(current is None or current['start'] != entry['start'], 'owned PID/start still present')
        return result, stdout

    def test_parallel_overlap_and_complete_inventory(self):
        items = [self.item('a', .6), self.item('b', .6), self.item('c', .2), self.item('d', .2)]
        process, output = self.launch(items)
        result, stdout = self.finish(process, output, 0)
        self.assertEqual(result['inventory_count'], 4)
        self.assertEqual(result['completed_count'], 4)
        stages = {s['label']: s for s in result['stages']}
        if len(os.sched_getaffinity(0)) >= 2:
            self.assertLess(stages['b']['start_seconds'], stages['a']['end_seconds'])
            self.assertGreaterEqual(stages['c']['start_seconds'], min(stages[x]['end_seconds'] for x in ('a', 'b')))
        else:
            self.assertGreaterEqual(stages['b']['start_seconds'], stages['a']['end_seconds'])
            self.assertGreaterEqual(stages['c']['start_seconds'], stages['b']['end_seconds'])
        self.assertEqual(len({s['evidence'] for s in result['stages']}), 4)
        self.assertIn(b'HOST_STAGE_START', stdout)
        self.assertIn(b'HOST_STAGE_END', stdout)
        self.assertTrue(all(s['elapsed_seconds'] > 0 for s in result['stages']))
        self.assertGreater(result['peak_sampled_tree_rss_kib'], 0)

    def test_serial_same_inventory(self):
        process, output = self.launch([self.item('a'), self.item('b')], jobs=1)
        result, _ = self.finish(process, output, 0)
        a, b = result['stages']
        self.assertGreaterEqual(b['start_seconds'], a['end_seconds'])

    def test_requested_workers_respect_one_cpu(self):
        cpu = {min(os.sched_getaffinity(0))}
        process, output = self.launch([self.item('a', .4), self.item('b', .4)], jobs=2, affinity=cpu)
        result, _ = self.finish(process, output, 0)
        self.assertEqual(result['completed_count'], 2)
        stages = {stage['label']: stage for stage in result['stages']}
        self.assertGreaterEqual(stages['b']['start_seconds'], stages['a']['end_seconds'], 'AFFINITY_WORKER_CAP')
        self.assertEqual(result['jobs'], 1)
        self.assertEqual(result['requested_jobs'], 2)

    def test_first_failure_cancels_nested_session_and_stops_queue(self):
        process, output = self.launch([self.item('tree', tree=True), self.item('bad', .5, 7), self.item('never')],
                                      two_slot_fault_fixture=True)
        result, _ = self.finish(process, output, 7)
        self.assertEqual(result['reason'], 'first-failure')
        self.assertEqual(result['completed_count'], 2)
        self.assertFalse((self.directory / 'never-suite').exists())
        tree = next(s for s in result['stages'] if s['label'] == 'tree')
        self.assertGreater(len({p['session'] for p in tree['known']}), 1, 'nested setsid child must be owned')

    def test_launch_failure_cleans_already_running_tree(self):
        items = [self.item('tree', tree=True), self.item('missing')]
        items[1]['argv'] = ['/definitely-absent-host-suite-tool']
        process, output = self.launch(items, two_slot_fault_fixture=True)
        stdout, stderr = process.communicate(timeout=15)
        self.assertNotEqual(process.returncode, 0)
        self.assertIn(b'FileNotFoundError', stderr)
        # Launch failures must still seal the already-started owned stage.
        state = json.loads((output / 'tree.json').read_text())
        self.assertTrue(state['owned_exited'])
        self.assertTrue(state['root_reaped'])
        for entry in state['known']:
            current = scheduler.process_table().get(entry['pid'])
            self.assertTrue(current is None or current['start'] != entry['start'])

    def test_timeout_cancels_and_reaps(self):
        process, output = self.launch([self.item('tree', tree=True, timeout=.6)])
        result, _ = self.finish(process, output, 124)
        self.assertEqual(result['reason'], 'timeout-tree')

    def test_signal_cancels_all_owned_trees(self):
        process, output = self.launch([self.item('tree', tree=True), self.item('other', tree=True)],
                                      two_slot_fault_fixture=True)
        deadline = time.monotonic() + 5
        while not all((self.directory / (x + '-suite/ready')).exists() for x in ('tree', 'other')):
            self.assertLess(time.monotonic(), deadline, 'workers did not start')
            time.sleep(.02)
        process.send_signal(signal.SIGTERM)
        result, _ = self.finish(process, output, 143)
        self.assertEqual(result['reason'], 'signal-15')
        self.assertEqual(result['completed_count'], 2)

    def test_parent_exits_first_descendant_still_owned(self):
        process, output = self.launch([self.item('tree', tree=True, parent_exit=True, timeout=.6)])
        result, _ = self.finish(process, output, 124)
        self.assertEqual(len(result['stages']), 1)
        self.assertGreaterEqual(len(result['stages'][0]['known']), 2)

    def test_reject_overlapping_or_existing_roots_and_duplicate_labels(self):
        a, b = self.item('a'), self.item('b')
        b['evidence'] = a['evidence'] + '/child'
        with self.assertRaisesRegex(ValueError, 'nonoverlapping'):
            scheduler.validate_inventory([a, b])
        with self.assertRaisesRegex(ValueError, 'unique'):
            scheduler.validate_inventory([a, a])
        Path(a['evidence']).mkdir()
        with self.assertRaisesRegex(ValueError, 'fresh'):
            scheduler.validate_inventory([a])

    def test_actual_outer_runner_reaps_nested_scheduler_before_return(self):
        spec = importlib.util.spec_from_file_location('outer_owned', ROOT / 'tests/logs_activity_picker_test.py')
        outer = importlib.util.module_from_spec(spec)
        spec.loader.exec_module(outer)
        item = self.item('nested', tree=True)
        manifest = self.directory / 'outer-manifest.json'
        manifest.write_text(json.dumps([item]))
        output = self.directory / 'outer-records'
        output.mkdir()
        command = [sys.executable, str(ROOT / 'scripts/host-suite-scheduler.py'), '--manifest',
                   str(manifest), '--evidence-dir', str(self.directory / 'nested-schedule')]
        with self.assertRaises(subprocess.TimeoutExpired):
            outer.execute(command, output, 'outer', .8)
        ledger = json.loads((output / 'outer.json').read_text())
        self.assertTrue(ledger['owned_exited'])
        self.assertTrue(ledger['root_reaped'])
        self.assertTrue((self.directory / 'nested-suite/child').exists(), 'nested TERM-resistant child actually started')
        child = int((self.directory / 'nested-suite/child').read_text())
        self.assertIsNone(outer.process_identity(child), 'OUTER_CANCEL_MUST_REAP_NESTED_SESSION_BEFORE_LEASE_RELEASE')
        self.assertIn(child, [entry['pid'] for entry in ledger['known']])
        for entry in ledger['known']:
            current = outer.process_identity(entry['pid'])
            self.assertTrue(current is None or current['start'] != entry['start'])

    def test_host_checks_activity_and_real_graph_before_shared_compile(self):
        lines = (ROOT / 'scripts/test-minimal-apk.sh').read_text().splitlines()
        early = [
            'timeout 15 python3 tests/activity_window_source_test.py',
            'backend_evidence=$(mktemp -d .work/backend-contracts-XXXXXX)',
            'timeout 1200 python3 -B tests/backend_settings_activity_test.py --evidence-dir "$backend_evidence/settings-ordinary"',
            'timeout 1200 python3 -O tests/backend_settings_activity_test.py --evidence-dir "$backend_evidence/settings-optimized"',
        ]
        # The default settings driver includes switches; a focused flag is not a full gate.
        self.assertEqual([line for line in lines if 'tests/activity_window_source_test.py' in line
                          or 'tests/backend_settings_activity_test.py' in line or line.startswith('backend_evidence=')], early)
        compile_at, = [i for i, line in enumerate(lines) if line.startswith('bash scripts/compile-jvm-sources.sh ')]
        self.assertLess(lines.index(early[-1]), compile_at)

    def test_production_inventory_keeps_all_modes_commands_and_budgets(self):
        inventory = scheduler.bva_inventory(self.directory / 'bva')
        self.assertEqual(len(inventory), 6)
        self.assertEqual([i['timeout'] for i in inventory], [4200] * 6)
        self.assertEqual([i['argv'][1] for i in inventory], ['-B'] * 3 + ['-O'] * 3)
        self.assertEqual([Path(i['argv'][2]).name for i in inventory],
                         list(('app_navigation_contract_test.py', 'ime_ui_contract_test.py', 'ime_floating_contract_test.py')) * 2)
        self.assertTrue(all(len(i['argv']) == 5 for i in inventory))
        scheduler.validate_inventory(inventory)
        script = (ROOT / 'scripts/test-minimal-apk.sh').read_text()
        self.assertIn('scripts/host-suite-scheduler.py --jobs 2', script)
        self.assertIn('tests/host_suite_scheduler_test.py', script)


if __name__ == '__main__':
    unittest.main(verbosity=2)
