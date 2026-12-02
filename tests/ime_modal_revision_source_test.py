#!/usr/bin/env python3
"""Source wiring regression only. Device visual/input behavior is separately verified."""
from pathlib import Path
import unittest

APP = Path(__file__).resolve().parents[1] / 'android/app/src/org/llmasr/minimal'


class ModalRevisionSourceTest(unittest.TestCase):
    def test_corner_slants_match_physical_edges(self):
        source = (APP / 'ImePanelContent.kt').read_text()
        self.assertIn('Grip(leftGrip, ImeIcon.RESIZE_LEFT,', source)
        self.assertIn('Grip(rightGrip, ImeIcon.RESIZE_RIGHT,', source)
        self.assertIn('ImeIcon.RESIZE_LEFT -> { line(4, 4, 20, 20);', source)
        self.assertIn('ImeIcon.RESIZE_RIGHT -> { line(4, 20, 20, 4);', source)

    def test_modal_has_transparent_surround_and_two_actions(self):
        activity = (APP / 'ImeTextEditActivity.java').read_text()
        screen = (APP / 'AppScreen.kt').read_text()
        present = activity.split('private void present()', 1)[1].split('static void colorEditor', 1)[0]
        self.assertIn('getWindow().setBackgroundDrawable(new ColorDrawable(Color.TRANSPARENT))', activity)
        self.assertIn('getWindow().clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)', activity)
        self.assertIn('new AppScreen(this, true)', activity)
        self.assertIn('if (dialog) Color.Transparent', screen)
        self.assertIn('ui.action("确认"', present)
        self.assertIn('ui.secondary("取消"', present)
        self.assertIn('is PageItem.TextLine -> ReadableEditorContent', screen)
        self.assertIn('is PageItem.Action -> ReadableEditorContent', screen)
        area = screen.split('private fun ReadableEditorContent', 1)[1].split('private fun TextLine', 1)[0]
        self.assertIn('if (dialog) Surface(', area)
        self.assertIn('else content()', area)
        self.assertEqual(present.count('ui.action(') + present.count('ui.secondary('), 2)

    def test_automatic_handoff_uses_platform_previous_first(self):
        service = (APP / 'AsrImeService.kt').read_text()
        handoff = service.split('private fun handoffLocalEditor', 1)[1].split('open override fun onWindowShown', 1)[0]
        self.assertIn('switchToPreviousInputMethod()', handoff, 'local modal never attempts the previous keyboard')
        self.assertLess(handoff.index('claimKeyboardHandoff(info)'), handoff.index('switchToPreviousInputMethod()'))
        self.assertLess(handoff.index('switchToPreviousInputMethod()'), handoff.index('enabledInputMethodList'))
        self.assertIn('currentInputEditorInfo === info', handoff)
        self.assertIn('val connection = localEditorConnection() ?: return', handoff)
        self.assertIn('localEditorConnection() === connection', handoff)


if __name__ == '__main__':
    unittest.main()
