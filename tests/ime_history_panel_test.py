#!/usr/bin/env python3
"""History-only Service layout/cold-process regression, host fakes are not Android acceptance."""
import argparse
import hashlib
import json
from pathlib import Path
import signal
import struct
import subprocess
import time
import ime_history_contract_test as history
import kotlin_next_migration_test as mixed
import mixed_compiler_lifecycle as lifecycle


def suite(out, cards_red_only=False, cards_only=False, editing_only=False, repair_red=False, repair_only=False, swipe_red_only=False, header_red_only=False):
    mixed.require(not out.exists(), 'fresh history panel evidence directory required')
    out.mkdir(parents=True)
    # Synthetic App data includes runtime-logs.json (not a runner evidence JSON document).
    # Keep owned data outside recursive command-ledger parsing; retain it after actual workers exit.
    fixtures = out.with_name(out.name + '-fixtures')
    mixed.require(not fixtures.exists(), 'fresh owned synthetic App directory required')
    fixtures.mkdir()
    started = time.monotonic()
    attempts = []
    compiles = 0
    jvms = 0
    sources = mixed.prepare_current(out)
    fixture = mixed.ROOT / 'tests/fixtures/kotlin-next/ImeHistoryContractTest.java'
    target = out / 'callers' / fixture.name
    target.write_bytes(fixture.read_bytes())
    sources.append(target)
    mixed.owned.write_json(out / 'inputs.json', [mixed.identity(p) for p in sources])
    mixed.owned.write_json(out / 'driver-inputs.json', [mixed.identity(p) for p in
        [Path(__file__).resolve(), *history.driver_inputs()]])
    mixed.owned.write_json(out / 'tool-inputs.json', history.trusted_tools())

    def execute(argv, label, budget, diagnostic=None):
        nonlocal compiles, jvms
        if argv[0] == 'java':
            jvms += 1
        else:
            compiles += 1
        mixed.require(compiles <= 4 and jvms <= 8 and time.monotonic() - started < 1800,
                      'bounded history panel compile/JVM/total budget')
        attempts.append(label)
        mixed.owned.write_json(out / 'attempted.json', attempts)
        result = lifecycle.run(argv, out, label, budget)
        if diagnostic is None:
            mixed.require(result.returncode == 0, 'tool/compile/runtime failure NOT target red: ' + label + '\n' + result.stderr.decode())
        else:
            mixed.require(result.returncode == 1 and ('java.lang.AssertionError: ' + diagnostic).encode() in result.stderr,
                          'not exact compiled behavioral red: ' + label + '\n' + result.stderr.decode())
        return result

    def quiescent():
        for label in attempts:
            try:
                record = json.loads((out / (label + '.json')).read_text())
            except (OSError, ValueError):
                return False
            if record.get('owned_exited') is not True or record.get('root_reaped') is not True or type(record.get('exit')) is not int:
                return False
        return True

    def compile_sources(label, historical_views=False):
        inputs = sources
        if historical_views:
            inputs = mixed.frozen_view_callers(out, [p for p in sources if p != out / 'fakes' / mixed.PANEL_FAKE_PATH])
            mixed.owned.write_json(out / (label + '-view-inputs.json'), [mixed.identity(p) for p in inputs])
        classes = out / ('classes-' + label)
        execute(['bash', str(mixed.ROOT / 'scripts/compile-jvm-sources.sh'), str(classes), '', *map(str, inputs)], label + '-compile', 270)
        return history.trusted_classpath(classes)

    def run(cp, label, *args, diagnostic=None):
        execute(['java', '-Xmx256m', '-cp', cp, 'ImeHistoryContractTest', *args], label, 45, diagnostic)

    primary = None
    try:
        service, = [p for p in sources if p.name == 'AsrImeService.kt']
        current = service.read_bytes()
        if cards_red_only:
            # Always replay the frozen pre-card production input, even after the implementation exists.
            service.write_bytes(subprocess.check_output(['git', 'show', 'e3ac34736050548a714c52779ce777bff59e079f:android/app/src/org/llmasr/minimal/AsrImeService.kt'], cwd=mixed.ROOT))
            cp = compile_sources('cards-old', historical_views=True)
            run(cp, 'cards-old-red', 'cards-target', diagnostic='history cards must use two equal columns')
            run(cp, 'tap-old-red', 'tap-target', diagnostic='history card explicitly commits once without replacing preview')
            mixed.owned.write_json(out / 'result.json', {'target_red': True, 'attempts': attempts, 'device': 'NOT RUN'})
            return
        if swipe_red_only or header_red_only:
            old_cases = [('old-history-header-red', 'history-ui', 'history must have a dedicated fixed toolbar above its list'),
                         ('old-menu-label-red', 'history-popover', 'history menu options must be text-only and grow with their labels')] if header_red_only else [
                            ('old-card-text-red', 'cards-text', 'history cards must show text without a checkmark'),
                            ('old-card-motion-red', 'cards-slide-target', 'card must follow horizontal finger movement')]
            base = 'de728439e04ce4caabd3a7d1e2fcf1dd6007a307' if header_red_only else 'd9f34dec92cd8fbfd5667b5e5ecc9e36c80eb88f'
            try:
                source = f'{base}:android/app/src/org/llmasr/minimal/AsrImeService.kt'
                old = subprocess.check_output(['git', 'show', source], cwd=mixed.ROOT)
                service.write_bytes(old)
                mixed.owned.write_json(out / 'prior-service-source.json', {'source': source, 'sha256': hashlib.sha256(old).hexdigest()})
                old_cp = compile_sources('prior-service', historical_views=True)
                for label, route, diagnostic in old_cases:
                    run(old_cp, label, route, diagnostic=diagnostic)
            finally:
                lifecycle.guard(out)
                mixed.require(quiescent(), 'unknown old card visual process exit retains source')
                service.write_bytes(current)
            mixed.owned.write_json(out / 'result.json', {'swipe_red': swipe_red_only, 'header_red': header_red_only, 'attempts': attempts, 'device': 'NOT RUN'})
            return
        if repair_red or repair_only:
            if repair_red:
                # Replay exact previously frozen product bytes, never the repaired main tree.
                frozen = mixed.ROOT / '.work/zo2-ime-cards/editor-final-normal/production'
                product = []
                for target in sources:
                    if 'production' not in target.parts:
                        continue
                    relative = target.relative_to(out / 'production')
                    prior = frozen / relative
                    mixed.require(prior.is_file(), 'missing exact pre-review product input')
                    target.write_bytes(prior.read_bytes()); product.append(mixed.identity(prior))
                mixed.owned.write_json(out / 'pre-review-product.json', product)
            cp = compile_sources('review-repair', historical_views=repair_red)
            if repair_red:
                for mode, diagnostic in [('r1', 'R1 own no-learn editor must preserve live editing ticket'), ('r2', 'R2 locked retained history click must not input'), ('r3', 'R3 saved draft Back must cancel source-owned pending'), ('r4', 'R4 picker then ordinary stop must revoke editor'), ('r5', 'R5 new non-touch click after menu cancel must work')]:
                    run(cp, mode + '-old-red', mode, diagnostic=diagnostic)
            else:
                run(cp, 'review-repairs-green', 'review-repair')
            mixed.owned.write_json(out / 'result.json', {'review_repair': True, 'old_red': repair_red, 'attempts': attempts, 'device': 'NOT RUN'})
            return
        if editing_only:
            cp = compile_sources('editor-current')
            run(cp, 'editor-policy-green', 'editing-and-cards')
            cold = fixtures / 'editor-cold'; cold.mkdir()
            run(cp, 'editor-cold-write', 'editor-cold-write', str(cold))
            run(cp, 'editor-cold-read', 'editor-cold-read', str(cold))
            mutations = [
                ('ImeHistoryStore', 'current.originalText.equals(original.originalText)', 'true', 'editing-store', 'stale old-value edit refused without rewrite'),
                ('ImeTextEditDraft', 'ticket.owner == owner && !ticket.saving', 'true', 'editing-draft', 'draft claim requires exact single Activity owner'),
                ('ImeTextEditActivity', 'editor.requestFocus();', '/* omit initial focus */', 'editor-keyboard', 'modal editor must autofocus with the cursor at the end'),
                ('AsrImeService', 'historyMenu = ImeHistoryMenuUi(epoch, entry.id, dismiss, listOf(', 'historyBodyVersion++\n        historyMenu = ImeHistoryMenuUi(epoch, entry.id, dismiss, listOf(', 'history-popover', 'history actions must open a menu without replacing rows'),
            ]
            saved = {}
            try:
                for owner, before, after, _, _ in mutations:
                    target, = [p for p in sources if p.stem == owner]
                    saved.setdefault(target, target.read_bytes())
                    text = target.read_text()
                    mixed.require(text.count(before) == 1, 'unique editor mutation anchor')
                    target.write_text(text.replace(before, after, 1))
                mutant = compile_sources('editor-mutants')
                for number, (_, _, _, mode, diagnostic) in enumerate(mutations):
                    run(mutant, 'editor-mutant-' + str(number), mode, diagnostic=diagnostic)
            finally:
                lifecycle.guard(out); mixed.require(quiescent(), 'unknown editor mutant exit retains inputs')
                for target, original in saved.items(): target.write_bytes(original)
            restored = compile_sources('editor-restored')
            run(restored, 'editor-restored-green', 'editing-policy')
            mixed.owned.write_json(out / 'result.json', {'editor_checkpoint': True, 'attempts': attempts, 'device': 'NOT RUN'})
            return
        if cards_only:
            cp = compile_sources('cards-current')
            run(cp, 'cards-current-green', 'cards-target')
            run(cp, 'tap-current-green', 'tap-target')
            run(cp, 'cards-policy-green', 'cards-policy')
            run(cp, 'panel-regression-green', 'panel-restart')
            mutations = [
                ('ImeHistoryCardUi(entry, index + 1, true,', 'ImeHistoryCardUi(entry, index, true,', 'cards-target', 'history cards project exact order and sequence'),
                ('{ if (admitted()) confirmHistory(entry, expected, revision, epoch) }',
                 '{ if (admitted() && historyMenu != null) confirmHistory(entry, expected, revision, epoch) }',
                 'tap-target', 'history card explicitly commits once without replacing preview'),
                ('{ if (admitted()) requestHistory(entry.id) }', '{ if (admitted()) requestHistory("") }',
                 'cards-policy', 'card removal uses stable selected ID'),
            ]
            mutated = current.decode()
            for before, after, _, _ in mutations:
                mixed.require(mutated.count(before) == 1, 'unique card mutant anchor: ' + before)
                mutated = mutated.replace(before, after, 1)
            try:
                service.write_text(mutated)
                mixed.owned.write_json(out / 'card-mutations.json', {'source_sha256': hashlib.sha256(current).hexdigest(),
                    'mutant_sha256': hashlib.sha256(mutated.encode()).hexdigest(), 'mutations': mutations})
                mutant = compile_sources('cards-mutants')
                for number, (_, _, mode, diagnostic) in enumerate(mutations):
                    run(mutant, 'cards-mutant-' + str(number), mode, diagnostic=diagnostic)
            finally:
                lifecycle.guard(out)
                mixed.require(quiescent(), 'unknown card mutant process exit retains source')
                service.write_bytes(current)
            restored = compile_sources('cards-restored')
            run(restored, 'cards-restored-green', 'cards-policy')
            mixed.owned.write_json(out / 'result.json', {'cards_partial': True, 'attempts': attempts,
                'max_compiles': 4, 'max_jvm': 8, 'device': 'NOT RUN'})
            return
        try:
            old = subprocess.check_output(['git', 'show', '87a8a1e2fab8ec48d61609a1843ea86d0545f458:android/app/src/org/llmasr/minimal/AsrImeService.kt'], cwd=mixed.ROOT)
            service.write_bytes(old)
            mixed.owned.write_json(out / 'old-layout-source.json', {'base': '87a8a1e2fab8ec48d61609a1843ea86d0545f458', 'sha256': hashlib.sha256(old).hexdigest()})
            cp = compile_sources('old-layout', historical_views=True)
            run(cp, 'old-layout-red', 'layout-target', diagnostic='history viewport must replace root content below toolbar')
        finally:
            lifecycle.guard(out)
            mixed.require(quiescent(), 'unknown process exit retains old source')
            service.write_bytes(current)
        cp = compile_sources('current')
        run(cp, 'current-panel-green', 'panel-restart')
        # Independent JVMs, no existing singleton, snapshot, or store warmup before the first action.
        root = fixtures / 'cold-app'; root.mkdir()
        run(cp, 'cold-service-write', 'restart-write', str(root))
        orphan = root / 'ime-private/ime-history-123456789.tmp'
        orphan.write_bytes(b'owned synthetic interrupted save')
        run(cp, 'cold-process-read', 'restart-read', str(root))
        mixed.require(not orphan.exists(), 'Android graph identity adapter must recover only owned orphan on restart')
        # Independent hand-encoded compatible v1 bytes, not a new writer self-roundtrip.
        compatible = fixtures / 'compatible-app'; (compatible / 'ime-private').mkdir(parents=True)
        text = b'synthetic publication'; uid = b'00000000-0000-0000-0000-000000000001'
        binary = compatible / 'ime-private/ime-history-v1.bin'
        binary.write_bytes(struct.pack('>iiiii', 0x494d4548, 1, 1, 1, len(uid)) + uid + struct.pack('>qi', 1700000000000, len(text)) + text)
        before = hashlib.sha256(binary.read_bytes()).hexdigest()
        run(cp, 'cold-compatible-read', 'restart-read', str(compatible))
        mixed.require(hashlib.sha256(binary.read_bytes()).hexdigest() == before, 'compatible reread must not rewrite authority')
        # One fresh compile carries independent visibility/grip/metadata mutants; separate caller
        # routes must detect each fault, within the existing four-compile/eight-JVM budget.
        window, = [p for p in sources if p.name == 'ImePanelWindow.kt']
        store, = [p for p in sources if p.name == 'ImeHistoryStore.java']
        window_bytes, store_bytes = window.read_bytes(), store.read_bytes()
        grip_anchor = 'grip.isAttachedToWindow && grip.isShown && canManipulate(token)'
        metadata_anchor = 'catch (NoSuchFileException missing) { return false; }\n    }\n    private void load()'
        mixed.require(window_bytes.decode().count(grip_anchor) == 1 and store_bytes.decode().count(metadata_anchor) == 1,
                      'unique compiled grip/metadata mutation anchors')
        anchor = 'ui.publish(voice, historyUi(generation), floating)'
        mixed.require(current.decode().count(anchor) == 1, 'unique layout visibility mutant')
        try:
            service.write_text(current.decode().replace(anchor, 'ui.publish(voice, null, floating)', 1))
            window.write_text(window_bytes.decode().replace(grip_anchor, 'canManipulate(token)', 1))
            store.write_text(store_bytes.decode().replace(metadata_anchor, 'catch (IOException missing) { return false; }\n    }\n    private void load()', 1))
            mixed.owned.write_json(out / 'repair-mutations.json', {'grip_before': grip_anchor,
                'metadata_before': metadata_anchor, 'grip_sha256': hashlib.sha256(window_bytes).hexdigest(),
                'store_sha256': hashlib.sha256(store_bytes).hexdigest(), 'visibility_before': anchor})
            mutant = compile_sources('visibility-mutant')
            run(mutant, 'visibility-mutant-red', 'panel-restart', diagnostic='history must project only while open')
            run(mutant, 'repair-mutants-red', 'repair-mutants', diagnostic='hidden grip and metadata uncertainty mutants rejected by production caller')
        finally:
            lifecycle.guard(out)
            mixed.require(quiescent(), 'unknown process exit retains visibility mutant')
            service.write_bytes(current)
            window.write_bytes(window_bytes)
            store.write_bytes(store_bytes)
        restored = compile_sources('restored')
        run(restored, 'restored-panel-green', 'panel-restart')
    except BaseException as failure:
        primary = failure
        raise
    finally:
        try:
            mixed.owned.cleanup_workspace(out, probe=quiescent, remove=False)
        except BaseException as failure:
            if primary is None:
                raise
            primary.add_note('history panel cleanup refused: ' + repr(failure))
    mixed.owned.write_json(out / 'result.json', {'elapsed_seconds': time.monotonic() - started,
        'attempts': attempts, 'compile_budget': 270, 'run_budget': 45, 'max_compiles': 4, 'max_jvm': 8,
        'optimized': not __debug__, 'device': 'NOT RUN', 'owned_app_fixtures': str(fixtures),
        'provider': 'host Android OS fakes, NOT Android runtime'})
    print('PASS IME history old compile0/red1 -> current green; cold Service publication/new process/compatible bytes; visibility+hidden-grip+metadata compiled mutants/restored green')


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('--evidence-dir', type=Path, required=True)
    parser.add_argument('--cards-red-only', action='store_true', help='partial phase: existing production compiles, new card/tap assertions fail precisely')
    parser.add_argument('--cards-only', action='store_true', help='partial card checkpoint, production Service/policy and existing panel regressions')
    parser.add_argument('--editing-only', action='store_true', help='bounded native editor/draft/store/current-preview checkpoint')
    parser.add_argument('--repair-red', action='store_true', help='exact old-product compiled R1-R5 failures before accepted repair')
    parser.add_argument('--repair-only', action='store_true', help='accepted R1-R5 production path regression')
    parser.add_argument('--swipe-red-only', action='store_true', help='prior production compiles but fails text-only and follow-finger assertions')
    parser.add_argument('--header-red-only', action='store_true', help='prior production compiles but fails the history toolbar and text-only menu assertions')
    args = parser.parse_args()
    mixed.require(sum((args.cards_red_only, args.cards_only, args.editing_only, args.repair_red, args.repair_only, args.swipe_red_only, args.header_red_only)) <= 1, 'select at most one partial route')
    signal.signal(signal.SIGTERM, mixed.owned.interrupted_by_signal)
    suite(args.evidence_dir.resolve(), args.cards_red_only, args.cards_only, args.editing_only, args.repair_red, args.repair_only, args.swipe_red_only, args.header_red_only)
