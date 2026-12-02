#!/usr/bin/env python3
"""Structural source checks for the real IME renderer, not Android layout or pixels."""
from pathlib import Path
import unittest

ROOT = Path(__file__).resolve().parents[1] / 'android/app/src/org/llmasr/minimal'


class ImeComposeContract(unittest.TestCase):
    def test_typed_input_actions_stay_with_service(self):
        service = (ROOT / 'AsrImeService.kt').read_text()
        content = (ROOT / 'ImePanelContent.kt').read_text()
        self.assertIn('class AsrImeService : InputMethodService()', service)
        self.assertIn('ImePanelUi(this)', service)
        self.assertIn('ui.publish(voice, historyUi(generation), floating)', service)
        self.assertNotIn('setCompoundDrawables', service)
        for forbidden in ('commitText(', 'currentInputConnection', 'ImeController', 'rememberSaveable', 'startRecording('):
            self.assertNotIn(forbidden, content)
        stale_guard = 'session !== expected || expected?.revision() != revision'
        self.assertIn(stale_guard, service)
        self.assertIn('historyGeneration == inputViewGeneration', service)

    def test_layout_and_grip_boundary(self):
        content = (ROOT / 'ImePanelContent.kt').read_text()
        self.assertIn('FilledIconButton(', content)
        self.assertIn('IconButton(', content)
        self.assertIn('Canvas(Modifier.size(24.dp))', content)
        self.assertIn('history.cards.chunked(2)', content)
        self.assertIn('minHeight = ordinary.height, maxHeight = ordinary.height', content)
        self.assertEqual(content.count('AndroidView(factory'), 1, 'only platform grip bridge may use Android View')
        self.assertIn('(bridge.parent as? ViewGroup)?.removeView(bridge)', content)
        voice = content.split('private fun VoicePanel', 1)[1].split('private fun LanguageKey', 1)[0]
        ordered = ('voice.tools', 'voice.status', 'voice.preview', 'voice.editing', 'LanguageKey(voice',
                   'voice.actions', 'Grip(leftGrip', 'Grip(dragHandle', 'Grip(rightGrip')
        positions = [voice.index(x) for x in ordered]
        self.assertEqual(positions, sorted(positions), 'preserve the existing control order')

    def test_multitouch_cancels_descendant_click_detector(self):
        content = (ROOT / 'ImePanelContent.kt').read_text()
        gesture = content.split('private fun Modifier.swipeHistory', 1)[1].split('private fun Glyph', 1)[0]
        self.assertIn('awaitPointerEvent(PointerEventPass.Initial)', gesture)
        self.assertIn('currentEvent.changes.forEach { it.consume() }', gesture)
        self.assertIn('event.changes.forEach { it.consume() }\n                        break', gesture)
        self.assertIn('awaitEachGesture', gesture)

    def test_per_panel_compose_owner(self):
        owner = (ROOT / 'ImePanelUi.kt').read_text()
        self.assertIn('setViewTreeLifecycleOwner(owner)', owner)
        self.assertIn('setViewTreeSavedStateRegistryOwner(owner)', owner)
        self.assertIn('setParentCompositionContext(recomposer)', owner)
        self.assertIn('DisposeOnDetachedFromWindow', owner)
        release = owner.split('fun release()', 1)[1].split('private class PanelOwner', 1)[0]
        for call in ('clear()', 'disposeComposition()', 'recomposer.cancel()', 'recomposition.cancel()', 'owner.finish()'):
            self.assertIn(call, release)
        self.assertNotIn('performSave(', owner)


if __name__ == '__main__':
    unittest.main()
