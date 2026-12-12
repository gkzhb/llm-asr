#!/usr/bin/env python3
"""Lexical Activity integration guards with actual weakening fixtures, NOT device tests."""
from pathlib import Path
import re
import subprocess
import unittest
import xml.etree.ElementTree as ET

ROOT = Path(__file__).resolve().parents[1]
BASE = ROOT / 'android/app/src/org/llmasr/minimal'
NS = '{http://schemas.android.com/apk/res/android}'


def production(name):
    paths = [BASE / (name + ext) for ext in ('.java', '.kt') if (BASE / (name + ext)).is_file()]
    if len(paths) != 1:
        raise ValueError('missing/duplicate source ' + name)
    return paths[0].read_text()


def syntax(text, java, kotlin):
    return kotlin if text.startswith('package org.llmasr.minimal\n') or 'class ActivityWindow private constructor' in text else java


def back_registration(text):
    if not syntax(text, False, True):
        return 'new ActivityWindow.BackRegistration(this, this::onBackPressed)'
    # Both Kotlin bound-reference spellings target the same existing policy.
    matches = re.findall(r'ActivityWindow\.BackRegistration\(this,\s*(?:this)?::onBackPressed\)', text)
    if len(matches) != 1:
        raise ValueError('callback must use existing back policy')
    return matches[0]


def check_model_cleanup(text):
    # Bind the alias to the actual page owner, not a class-name-specific spelling.
    kotlin = syntax(text, False, True)
    start = text.index('fun onBackPressed()' if kotlin else 'void onBackPressed()')
    end = text.index('private fun returnHome()' if kotlin else 'private void returnHome()', start)
    text = text[start:end]
    owner = 'page'
    if kotlin:
        alias = re.search(r'\bval\s+(\w+)\s*=\s*page\s*(?:\n|;)', text)
        if alias:
            owner = alias[1]
    callback = re.search(r'\.setPositiveButton\("取消并返回"\s*,?\s*[^{}]*\{([^{}]*)\}', text)
    expected = re.escape(owner) + r'\.cancelOwn\(\)\s*;\s*returnHome\(\)\s*;?\s*'
    if callback is None or re.fullmatch(r'\s*(?:\w+\s*,\s*\w+\s*->\s*)?' + expected, callback[1]) is None:
        raise ValueError('model cancel confirmation must retain real owner cleanup')


def check_pages(pages, manifest):
    activities = ET.fromstring(manifest).find('application').findall('activity')
    for name, text in pages.items():
        configure = syntax(text, 'ActivityWindow.configure(this, screen.getView());', 'ActivityWindow.configure(this, screen.view)')
        if configure not in text:
            raise ValueError(name + ' normal viewport missing')
        # The same Compose viewport renders both ready and initialization-failure states.
        if '初始化失败，请重新安装完整应用。' not in text or text.index(configure) > text.index('AppGraph.install'):
            raise ValueError(name + ' failure viewport missing')
        if back_registration(text) not in text:
            raise ValueError(name + ' callback must use existing back policy')
        if syntax(text, 'windowBack.resumed();', 'windowBack.resumed()') not in text or syntax(text, 'windowBack.paused();', 'windowBack.paused()') not in text:
            raise ValueError(name + ' back lifecycle missing')
        if 'setOnApplyWindowInsetsListener' in text:
            raise ValueError(name + ' duplicate inset strategy')
        matching = [a for a in activities if a.get(NS + 'name') == '.' + name]
        if len(matching) != 1 or matching[0].get(NS + 'enableOnBackInvokedCallback') != 'true':
            raise ValueError(name + ' manifest callback opt-in missing')
        if matching[0].get(NS + 'windowSoftInputMode') != 'adjustResize':
            raise ValueError(name + ' resize policy missing')
    main = pages['MainActivity']
    kotlin = syntax(main, False, True)
    back = main[main.index('    override fun onBackPressed()' if kotlin else '    @Override public void onBackPressed()'):
                main.index('    public override fun onDestroy()' if kotlin else '    @Override protected void onDestroy()')]
    if not (back.index('guardCapture {' if kotlin else 'guardCapture(() ->') < back.index('coordinator()!!.isBusy()' if kotlin else 'coordinator().isBusy()') < back.rindex('super.onBackPressed()')):
        raise ValueError('recording guard/busy/default order changed')
    guard = main[main.index('    private fun guardCapture(' if kotlin else '    private void guardCapture('):
                 main.index('    private fun reportCancellation(' if kotlin else '    private void reportCancellation(')]
    if ('setNegativeButton("继续录音", null)' if kotlin else 'setNegativeButton("继续录音",null)') not in guard or 'r.stop()' not in guard or 'reportCancellation(r.cancel()); action.run()' not in guard:
        raise ValueError('capture navigation requires explicit three-choice arbitration')
    check_model_cleanup(pages['ModelManagementActivity'])


def check_api_contract(source):
    # Lexical contract only; actual boundary dispatch runs in activity_window_test.py.
    for level in (30, 33):
        if not re.search(r'@(?:android\.annotation\.)?TargetApi\(' + str(level) +
                         r'\)\s+private (?:static final )?class Api' + str(level), source):
            raise ValueError('helper API contract missing: ' + str(level))
    for guarded in (
        'if (Build.VERSION.SDK_INT >= 30) Api30.edgeToEdge(window);',
        'if (Build.VERSION.SDK_INT >= 30) return Api30.safeInsets(insets);',
        'if (Build.VERSION.SDK_INT >= 33 && callback == null)',
        'if (Build.VERSION.SDK_INT >= 33 && callback != null)',
    ):
        actual = guarded.rstrip(';') if 'class ActivityWindow private constructor' in source else guarded
        if source.count(actual) != 1:
            raise ValueError('helper outer SDK guard missing or changed')
    if 'SuppressLint' in source:
        raise ValueError('API diagnostic suppression is not an API contract')


class WiringTests(unittest.TestCase):
    def setUp(self):
        self.pages = {name: production(name)
                      for name in ['MainActivity', 'ModelManagementActivity', 'LogsActivity']}
        self.manifest = (ROOT / 'android/app/AndroidManifest.xml').read_text()

    def test_api_contract_and_guard_negatives(self):
        source = production('platform/ActivityWindow')
        check_api_contract(source)
        for level in (30, 33):
            before = '@android.annotation.TargetApi(' + str(level) + ')'
            self.assertEqual(source.count(before), 1)
            for replacement in ('', '@android.annotation.TargetApi(29)'):
                with self.assertRaisesRegex(ValueError, 'helper API contract missing'):
                    check_api_contract(source.replace(before, replacement))
        for before in ('SDK_INT >= 30', 'SDK_INT >= 33'):
            with self.assertRaisesRegex(ValueError, 'outer SDK guard'):
                check_api_contract(source.replace(before, 'SDK_INT >= 29'))

    def test_current_wiring(self):
        check_pages(self.pages, self.manifest)
        self.assertNotIn('ActivityWindow', production('AsrImeService'))

    def test_pre_m6_production_is_red(self):
        # Frozen public source baseline only; no prior test/classes/artifact reuse.
        old = dict(self.pages)
        old['MainActivity'] = subprocess.check_output([
            'git', 'show', '82a5563:android/app/src/org/llmasr/minimal/MainActivity.java'],
            cwd=ROOT, text=True)
        with self.assertRaisesRegex(ValueError, 'normal viewport missing'):
            check_pages(old, self.manifest)

    def test_real_guard_negative_fixtures(self):
        for name in self.pages:
            configure = syntax(self.pages[name], 'ActivityWindow.configure(this, screen.getView());', 'ActivityWindow.configure(this, screen.view)')
            for actual in [configure,
                           syntax(self.pages[name], 'windowBack.resumed();', 'windowBack.resumed()'),
                           syntax(self.pages[name], 'windowBack.paused();', 'windowBack.paused()'),
                           back_registration(self.pages[name])]:
                pages = dict(self.pages)
                self.assertEqual(pages[name].count(actual), 1)
                pages[name] = pages[name].replace(actual, '')
                with self.assertRaises(ValueError):
                    check_pages(pages, self.manifest)
        for name, source in self.pages.items():
            callback = back_registration(source)
            self.assertEqual(source.count(callback), 1)
            pages = dict(self.pages)
            pages[name] = source.replace(callback, callback.replace('onBackPressed', 'finish'))
            with self.assertRaisesRegex(ValueError, 'callback must use existing back policy'):
                check_pages(pages, self.manifest)
        with self.assertRaises(ValueError):
            check_pages(self.pages, self.manifest.replace('enableOnBackInvokedCallback="true"',
                                                         'enableOnBackInvokedCallback="false"'))

    def test_kotlin_bound_callback_spellings(self):
        for name, source in self.pages.items():
            if not syntax(source, False, True):
                continue
            before = back_registration(source)
            for after in ('ActivityWindow.BackRegistration(this, ::onBackPressed)',
                          'ActivityWindow.BackRegistration(this, this::onBackPressed)'):
                pages = dict(self.pages)
                pages[name] = source.replace(before, after)
                check_pages(pages, self.manifest)

    def test_model_cleanup_real_mutants(self):
        source = self.pages['ModelManagementActivity']
        cleanup = syntax(source, 'page.cancelOwn(); returnHome();', 'session.cancelOwn(); returnHome()')
        self.assertEqual(source.count(cleanup), 1)
        for replacement in ('returnHome()', 'session.cancelOwn()', 'returnHome(); session.cancelOwn()',
                            'other.cancelOwn(); returnHome()', 'session.cancelOwn(); finish()'):
            pages = dict(self.pages)
            pages['ModelManagementActivity'] = source.replace(cleanup, replacement)
            with self.assertRaisesRegex(ValueError, 'model cancel confirmation must retain real owner cleanup'):
                check_pages(pages, self.manifest)

    def test_cleanup_syntax_contract_both_languages(self):
        # Use actual maintained current Kotlin and committed Java, not a Java mirror.
        fixtures = [self.pages['ModelManagementActivity'], subprocess.check_output([
            'git', 'show', 'b35044119e4babb1e59261c4ca0b0487630f1f22:android/app/src/org/llmasr/minimal/ModelManagementActivity.java'],
            cwd=ROOT, text=True)]
        for source in fixtures:
            check_model_cleanup(source)
            for before, after in [('cancelOwn()', 'unrelated()'),
                                  ('page.cancelOwn(); returnHome();', 'returnHome(); page.cancelOwn();'),
                                  ('session.cancelOwn(); returnHome()', 'returnHome(); session.cancelOwn()')]:
                if before not in source:
                    continue
                with self.assertRaisesRegex(ValueError, 'model cancel confirmation must retain real owner cleanup'):
                    check_model_cleanup(source.replace(before, after))


if __name__ == '__main__':
    unittest.main()
