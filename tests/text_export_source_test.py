"""R5 Kotlin Android wiring guards with target negatives; NOT device tests."""
from pathlib import Path
ROOT = Path(__file__).resolve().parents[1] / 'android/app/src/org/llmasr/minimal'


def check_main(s, refresh):
    assert 'exportPage = TextExportPage(graph.textExport()!!)' in s
    resume = s.split('fun onResume()', 1)[1].split('fun onPause()', 1)[0]
    pause = s.split('fun onPause()', 1)[1].split('fun onDestroy()', 1)[0]
    destroy = s.split('fun onDestroy()', 1)[1]
    assert 'exportPage!!.foreground(page == Page.TRANSCRIBE)' in resume
    assert 'exportPage!!.foreground(false)' in pause
    assert 'textExport()!!.addListener(appStateListener)' in resume
    assert 'textExport()!!.removeListener(appStateListener)' in pause
    assert 'exportPage?.destroy()' in destroy
    assert 'TextExportController.Listener' in refresh
    assert 'ui.text(TextExportController.statusText(exportState))' in s
    assert 'val original = graph.appState()!!.resultState().begin()' in s
    assert 'currentRevision()' not in s
    assert 'appStateListener.whileExportBusy(foreground && exportState.busy())' in s
    poll = refresh.split('fun whileExportBusy', 1)[1].split('fun detach', 1)[0]
    assert 'main.removeCallbacks(exportPoll)' in poll and 'if (busy) main.postDelayed(exportPoll, 250L)' in poll
    assert 'appStateListener.detach()' in pause and 'appStateListener.detach()' in destroy
    assert 'ui.secondary("导出 TXT", foreground && state.lastText().isNotEmpty() && !exportState.busy()' in s
    assert '已开始的外部写入不能撤回' in s
    leave = s.split('fun changePage(', 1)[1].split('fun displayPage', 1)[0]
    assert 'revokeWave(); exportPage!!.destroy(); exportPage = TextExportPage' in leave
    export = s.split('fun beginTextExport()', 1)[1].split('fun chooseWave()', 1)[0]
    assert 'setLastStatus' not in export


source = (ROOT / 'MainActivity.kt').read_text()
refresh = (ROOT / 'ActivityRefresh.kt').read_text()
check_main(source, refresh)
for old in ['exportPage!!.foreground(page == Page.TRANSCRIBE)', 'exportPage!!.foreground(false)',
            'textExport()!!.addListener(appStateListener)', 'textExport()!!.removeListener(appStateListener)',
            'exportPage?.destroy()', 'val original = graph.appState()!!.resultState().begin()',
            'appStateListener.whileExportBusy(foreground && exportState.busy())']:
    assert old in source
    try: check_main(source.replace(old, ''), refresh)
    except AssertionError: pass
    else: raise AssertionError('guard accepted missing lifecycle wiring: ' + old)
try: check_main(source, refresh.replace('if (busy) main.postDelayed(exportPoll, 250L)', ''))
except AssertionError: pass
else: raise AssertionError('guard accepted missing Kotlin polling')
print('PASS R5 Kotlin Activity lifecycle/observer/atomic edit/export status and 8 target negatives (not Android runtime)')
