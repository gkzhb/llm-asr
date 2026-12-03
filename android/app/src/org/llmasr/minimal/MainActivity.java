package org.llmasr.minimal;

import android.app.*;
import android.content.*;
import android.net.Uri;
import android.os.*;
import android.view.WindowManager;
import android.widget.EditText;
import android.widget.Toast;
import androidx.activity.ComponentActivity;
import org.llmasr.minimal.AppGraph.RecordingChoice;
import org.llmasr.minimal.AppGraph.RecordingChoiceState;
import org.llmasr.minimal.audio.RecordingControl;
import org.llmasr.minimal.asr.TranscriptOptions;
import org.llmasr.minimal.platform.ActivityWindow;
import org.llmasr.minimal.model.InferenceBackend;
import org.llmasr.minimal.model.ModelReadiness;
import org.llmasr.minimal.modelmanagement.ModelManagementState;
import org.llmasr.minimal.modelmanagement.ModelUiText;
import org.llmasr.minimal.task.TaskCoordinator;
import org.llmasr.minimal.transcription.AppState;
import org.llmasr.minimal.transcription.ResultState;
import org.llmasr.minimal.transcription.TextExportController;
import org.llmasr.minimal.transcription.TextExportPage;

/** Four logical routes; asynchronous owners remain in the shared graph. */
public final class MainActivity extends ComponentActivity {
    static final String ACTION_IME_SETTINGS="org.llmasr.minimal.action.IME_SETTINGS";
    private static final int MIC_PERMISSION=12, WAVE_FIRST=20, WAVE_LAST=99;
    private static int waveHighWater=WAVE_FIRST-1;
    private enum Page { HOME, TRANSCRIBE, IME_SETTINGS, INFERENCE_SETTINGS }
    private volatile Page page=Page.HOME;
    private AppScreen screen;
    private int language;
    private TextExportPage<Uri> exportPage;
    private volatile boolean foreground;
    private Page pendingEntry;
    private long captureDialogGeneration;
    private AlertDialog captureDialog;
    private AlertDialog transcriptDialog;
    private int wavePending;
    private Uri waveDeferred;
    private boolean waveInvalid;
    private AppGraph graph;
    private final ActivityWindow.BackRegistration windowBack = new ActivityWindow.BackRegistration(this, this::onBackPressed);

    @Override public void onCreate(Bundle state) {
        super.onCreate(state);
        screen=new AppScreen(this);
        setContentView(screen.getView()); ActivityWindow.configure(this, screen.getView());
        try { AppGraph.install(getApplicationContext()); graph=AppGraph.get(); }
        catch (java.io.IOException ioe) {
            AppScreen.Page failure=new AppScreen.Page("init"); failure.text("初始化失败，请重新安装完整应用。"); screen.show(failure); return;
        }
        restoreUi(state);
        if(state==null && isImeSettingsEntry(getIntent())) page=Page.IME_SETTINGS;
        exportPage=new TextExportPage<>(graph.textExport());
        displayPage();
    }
    private void restoreUi(Bundle state) {
        if(state==null)return;
        try { page=Page.valueOf(state.getString("page","HOME")); }
        catch(IllegalArgumentException | NullPointerException e) { page=Page.HOME; }
        String saved=state.getString("language");
        language="English".equals(saved)?1:"auto".equals(saved)?2:0;
        int high=state.getInt("waveHighWater",WAVE_FIRST-1);
        synchronized(MainActivity.class) {
            if(high<WAVE_FIRST-1 || high>WAVE_LAST) waveInvalid=true;
            else waveHighWater=Math.max(waveHighWater,high);
        }
    }
    private void homePage(AppScreen.Page ui) {
        ui.title("离线语音转写");
        String modelName="未选用";
        for(org.llmasr.minimal.model.ModelCatalog.Row row:graph.modelManagement().catalogRows())if(row.selected)modelName=row.deployment.policy.displayName;
        ui.text("模型："+modelName+" · "+ModelUiText.readiness(graph.readiness().state()));
        ui.action("转写",foreground,() -> requestPage(Page.TRANSCRIBE));
        ui.action("模型",foreground,this::openModelManagement);
        ui.secondary("输入法",foreground,() -> requestPage(Page.IME_SETTINGS));
        ui.secondary("日志",foreground,this::openLogs);
        ui.secondary("推理设置",foreground,() -> requestPage(Page.INFERENCE_SETTINGS));
        ui.disclosure("使用说明","本应用不联网；模型与推理共享内存实例。CPU 推理需要较多内存，存储空间不是 RAM。静音也会转写，可能产生幻觉。录音后可开启离线语音观察，仅供参考。系统可能在离开后结束进程，不保证后台持续运行。");
    }
    private void transcriptionPage(AppScreen.Page ui, boolean busy, RecordingControl recording,
        TextExportController.State exportState, AppState state) {
        ui.title("转写 · 最长30秒");
        boolean available=foreground && !busy;
        ui.text("转写语言");
        ui.choices(new String[]{"中文","英语","自动"},language,available,index -> {
            if(canTranscribe()) { language=index; refresh(); }
        });
        ui.action("录音",available,this::requestRecording);
        boolean canStop=foreground && busy && recording!=null && !recording.cancelled() && !recording.committed();
        ui.action("停止并转写",canStop && recording!=null && !recording.stopped(),this::stopRecording);
        ui.secondary("丢弃录音",canStop,this::cancelRecording);
        ui.secondary("选文件",available,() -> { if(canTranscribe())guardCapture(this::chooseWave); });
        ui.text(graph.coordinator().isPoisoned()?graph.coordinator().poisonStatus():state.lastStatus());
        ui.selection(state.lastText());
        org.llmasr.minimal.audio.WaveInput.Observation value=state.recordingObservation();
        if(value!=null) ui.text("最近一次手动停录 · "+value.label+"（不影响转写）");
        ui.secondary("复制",available,this::copyResult);
        ui.secondary("编辑",available,() -> { if(canTranscribe())editResult(); });
        ResultState.Snapshot original=state.resultState().begin();
        if(original.organized!=null && !original.organized.equals(original.text))
            ui.secondary("查看整理稿",available,() -> previewOrganized(original));
        if(original.originalAvailable)ui.secondary("恢复本次原文…",available,() -> confirmRestoreOriginal(original));
        ui.secondary("分享",available,() -> { if(canTranscribe())guardCapture(this::shareText); });
        ui.secondary("导出 TXT",foreground && !state.lastText().isEmpty() && !exportState.busy(),() -> {
            if(foreground && page==Page.TRANSCRIBE)guardCapture(this::beginTextExport);
        });
        ui.text(TextExportController.statusText(exportState));
        ui.text("已开始的外部写入不能撤回；失败可能留下不完整文件。");
        ui.secondary("清除结果…",available,this::confirmClear);
        ui.disclosure("格式与隐私","WAV：16kHz、单声道、PCM16，0.1–30秒。分享接收方或云存储提供方可能联网同步。TXT 保存当次快照；编辑但未导出的内容不持久化。离开转写页会撤销未提交的文件选择和 TXT 写入。");
    }
    private void stopRecording() {
        RecordingControl r=graph.asrOperation().recording();
        if(foreground && page==Page.TRANSCRIBE && r!=null)r.stop();
    }
    private void cancelRecording() {
        RecordingControl r=graph.asrOperation().recording();
        if(foreground && page==Page.TRANSCRIBE && r!=null) { reportCancellation(r.cancel()); refresh(); }
    }
    private void copyResult() {
        if(!canTranscribe())return;
        ((ClipboardManager)getSystemService(CLIPBOARD_SERVICE)).setPrimaryClip(ClipData.newPlainText("ASR",graph.appState().lastText()));
        toast("已复制");
    }
    private void confirmClear() {
        if(!canTranscribe())return;
        new AlertDialog.Builder(this).setTitle("清除应用内结果？")
            .setMessage("清除结果、编辑文本和遗留临时录音，撤销尚未开始的 TXT 写入。已开始的外部写入不能撤回；不删除模型、外部文件或剪贴板。删除不是安全擦除。")
            .setNegativeButton("保留",null).setPositiveButton("清除",(d,w) -> graph.asrOperation().clearResults()).show();
    }
    private void imeSettingsPage(AppScreen.Page ui) {
        ui.title("输入法");
        ui.text("授权不开始录音；启用和选择由您在系统中决定。");
        ui.secondary(permitted()?"已授权":"授权麦克风",foreground,() -> imeAction(() -> {
            if(!permitted())requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},MIC_PERMISSION);
            else toast("麦克风已授权");
        }));
        ui.secondary("启用输入法",foreground,() -> imeAction(() -> {
            try { startActivity(new Intent(android.provider.Settings.ACTION_INPUT_METHOD_SETTINGS)); }
            catch(ActivityNotFoundException e) { toast("请在系统设置中手动启用语音输入法。"); }
        }));
        ui.secondary("切换键盘",foreground,() -> imeAction(() -> {
            android.view.inputmethod.InputMethodManager imm=(android.view.inputmethod.InputMethodManager)getSystemService(INPUT_METHOD_SERVICE);
            if(imm!=null)imm.showInputMethodPicker();
        }));
        recordingChoice(ui, Page.IME_SETTINGS, RecordingChoice.IME_LIVE);
        ui.text("实验模式，默认关闭，与主 App 的开关各自独立。先准备当前模型，再录音，最长30秒。片段只在键盘内预览；结束后仍需手动确认输入。");
        ui.secondary("热词与整理模板 · App / 输入法共用",foreground,() -> requestPage(Page.INFERENCE_SETTINGS));
        ui.disclosure("首次使用与隐私","1. 授权麦克风；2. 在系统设置启用；3. 切换到本输入法后手动录音。敏感输入框不可录音；临时预览需确认才输入。缺少模型时，返回首页→模型。");
    }
    private void imeAction(Runnable action) { if(foreground && page==Page.IME_SETTINGS)guardCapture(action); }
    private void inferenceSettingsPage(AppScreen.Page ui, boolean busy) {
        ui.title("推理设置 · App / 输入法共用");
        recordingChoice(ui, Page.INFERENCE_SETTINGS, RecordingChoice.OBSERVATION);
        ui.text("只在普通录音手动停录后离线观察。主 App 和输入法共用；不影响完整录音转写。");
        recordingChoice(ui, Page.INFERENCE_SETTINGS, RecordingChoice.APP_LIVE);
        ui.text("实验模式 · CPU 语音检测，使用已准备的 CPU 或 OpenCL 模型，最长30秒。仅追加到 App 文本；输入法设置独立。");
        transcriptSettings(ui,busy);
        InferenceBackend.Selection selection=graph.modelAccess().backendSelection();
        ui.text("当前选择："+selection.backend.id+(selection.persistenceUncertain?"；"+graph.modelAccess().settingsStatus():selection.warning?"；设置读取无效，已安全使用 CPU，未改写存储。":"")
            +"\n"+ModelUiText.residency(graph.modelAccess().residentSnapshot())
            +"\n"+(graph.coordinator().isPoisoned()?graph.coordinator().poisonStatus():"主运行时证据仅针对当前已准备状态；不代表全部算子 GPU 或加速验收。"));
        ui.choices(new String[]{"CPU（默认，驻留复用）","GPU · OpenCL（实验性，每次重新加载）"},
            selection.persistenceUncertain?-1:selection.backend==InferenceBackend.OPENCL?1:0,foreground && !busy,
            index -> selectBackend(index==1?InferenceBackend.OPENCL:InferenceBackend.CPU));
        ui.text("切换会释放原实例，保存确认成功后需重新准备。失败时持久化状态可能不确定，暂停推理；请明确选择并重试保存。OpenCL 仅主解码运行时；音频编码为 CPU，算子可能回退 CPU。驱动可能不可用，未验证速度或质量。完成状态未确认时禁用本进程推理，须完整重启进程。");
    }
    private boolean canChangeTranscriptSettings(AppGraph.TranscriptSettingsState expected) {
        return foreground && page==Page.INFERENCE_SETTINGS && !isFinishing() && !isDestroyed()
            && !graph.coordinator().isBusy() && graph.transcriptSettings()==expected;
    }
    private void transcriptSettings(AppScreen.Page ui, boolean busy) {
        AppGraph.TranscriptSettingsState expected=graph.transcriptSettings();
        TranscriptOptions options=expected.getOptions();
        boolean enabled=foreground && !busy && transcriptDialog==null;
        ui.localToggle("自定义热词",options.getHotwordsEnabled(),enabled,target ->
            submitTranscriptSettings(expected,target,options.getHotwords(),options.getTemplateEnabled(),options.getTemplate()));
        ui.secondary("编辑热词",enabled,() -> editTranscriptSetting(expected,true));
        ui.text("每行一个人名或术语，最多 32 个。只辅助识别，不保证出现，也不替换转写结果。设置仅在本机保存，下次转写生效。");
        ui.localToggle("离线整理模板",options.getTemplateEnabled(),enabled,target ->
            submitTranscriptSettings(expected,options.getHotwordsEnabled(),options.getHotwords(),target,options.getTemplate()));
        ui.secondary("编辑整理模板",enabled,() -> editTranscriptSetting(expected,false));
        ui.text("支持 {{原文}} 或 {{逐句列表}}，可自定义前后文字。不是自由指令，不会润色或总结；整理稿需手动查看和采用。");
        ui.text(expected.getMessage());
    }
    private boolean submitTranscriptSettings(AppGraph.TranscriptSettingsState expected, boolean wordsOn, String words,
        boolean templateOn, String template) {
        if(!canChangeTranscriptSettings(expected)) { toast("设置已变化或任务处理中，未保存。"); return false; }
        try {
            if(graph.saveTranscriptSettings(expected,TranscriptOptions.parse(wordsOn,words,templateOn,template))) return true;
            toast("任务处理中，未保存。");
        } catch(IllegalArgumentException invalid) { toast(invalid.getMessage()); }
        return false;
    }
    private void editTranscriptSetting(AppGraph.TranscriptSettingsState expected, boolean words) {
        if(transcriptDialog!=null || !canChangeTranscriptSettings(expected)) return;
        TranscriptOptions options=expected.getOptions();
        EditText field=new EditText(this);
        field.setInputType(android.text.InputType.TYPE_CLASS_TEXT | android.text.InputType.TYPE_TEXT_FLAG_MULTI_LINE
            | android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        field.setImeOptions(android.view.inputmethod.EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
            | android.view.inputmethod.EditorInfo.IME_FLAG_NO_EXTRACT_UI);
        field.setImportantForAutofill(android.view.View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        field.setSaveEnabled(false); field.setFreezesText(false); field.setMinLines(3); field.setMaxLines(8);
        field.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(
            words ? TranscriptOptions.MAX_CONTEXT_BYTES*2 : TranscriptOptions.MAX_TEMPLATE)});
        field.setHint(words?"每行一个热词":"示例：会议纪要\n{{逐句列表}}");
        field.setText(words?options.getHotwords():options.getTemplate());
        field.setContentDescription(words?"热词词表":"整理模板");
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle(words?"编辑本机热词":"编辑离线整理模板")
            .setView(field).setNegativeButton("取消",null).setPositiveButton("保存",null).create();
        showTranscriptDialog(dialog);
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener(button -> {
            if(transcriptDialog!=dialog) return;
            String value=field.getText().toString();
            if(submitTranscriptSettings(expected,options.getHotwordsEnabled(),words?value:options.getHotwords(),
                options.getTemplateEnabled(),words?options.getTemplate():value)) dialog.dismiss();
        });
    }
    private void previewOrganized(ResultState.Snapshot original) {
        if(transcriptDialog!=null || !canTranscribe() || !graph.appState().resultState().live(original.revision)) return;
        android.widget.ScrollView viewport=new android.widget.ScrollView(this);
        android.widget.TextView draft=new android.widget.TextView(this);
        draft.setTextIsSelectable(false); draft.setSaveEnabled(false); draft.setText(original.organized);
        viewport.setSaveEnabled(false); viewport.addView(draft);
        AlertDialog dialog=new AlertDialog.Builder(this).setTitle("整理稿预览 · 可恢复本次原文").setView(viewport)
            .setNegativeButton("保留原文",null).setPositiveButton("采用整理稿",(d,w) -> {
                if(transcriptDialog==d && canTranscribe() && !graph.asrOperation().adoptOrganized(original))
                    toast("任务处理中，未采用。");
            }).create();
        showTranscriptDialog(dialog);
    }
    private void confirmRestoreOriginal(ResultState.Snapshot snapshot) {
        if(transcriptDialog!=null || !canTranscribe() || !graph.appState().resultState().live(snapshot.revision)) return;
        showTranscriptDialog(new AlertDialog.Builder(this).setTitle("恢复本次未整理原文？")
            .setMessage("将替换当前应用内文本及其编辑，不会改写已经分享或导出的文件。")
            .setNegativeButton("取消",null).setPositiveButton("恢复原文",(d,w) -> {
                if(transcriptDialog==d && canTranscribe() && !graph.asrOperation().restoreOriginal(snapshot))
                    toast("任务处理中，未恢复原文。");
            }).create());
    }
    private void showTranscriptDialog(AlertDialog dialog) {
        transcriptDialog=dialog;
        dialog.setOnDismissListener(d -> { if(transcriptDialog==d) { transcriptDialog=null; if(foreground)refresh(); } });
        if(dialog.getWindow()!=null)dialog.getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        dialog.show();
    }
    private void revokeTranscriptDialog() {
        AlertDialog previous=transcriptDialog; transcriptDialog=null;
        if(previous!=null)previous.dismiss();
    }
    private boolean canChangeRecordingChoice(Page owner, RecordingChoiceState state) {
        return foreground && page==owner && !isFinishing() && !isDestroyed()
            && !graph.coordinator().isBusy() && state.getPending()==null;
    }
    private void recordingChoice(AppScreen.Page ui, Page owner, RecordingChoice choice) {
        RecordingChoiceState rendered=graph.recordingChoice(choice);
        ui.setting(choice,rendered,canChangeRecordingChoice(owner,rendered),enabled -> {
            RecordingChoiceState current=graph.recordingChoice(choice);
            if(current==rendered && canChangeRecordingChoice(owner,current) && !graph.saveRecordingChoice(choice,enabled))
                toast("未能提交："+choice.action(enabled)+"。本次未写入。");
            refresh();
        },() -> {
            if(canChangeRecordingChoice(owner,rendered) && !graph.retryRecordingChoice(choice,rendered))
                toast("未重试保存；请查看当前设置状态。");
            refresh();
        });
    }
    private void selectBackend(org.llmasr.minimal.model.InferenceBackend backend) {
        if(!foreground || page!=Page.INFERENCE_SETTINGS)return;
        if(!graph.asrOperation().startBackendChange(backend))toast(graph.coordinator().isPoisoned()?graph.coordinator().poisonStatus():"任务处理中，设置未改变。");
        refresh();
    }
    private boolean permitted() { return checkSelfPermission(android.Manifest.permission.RECORD_AUDIO)==android.content.pm.PackageManager.PERMISSION_GRANTED; }
    private boolean canTranscribe() { return foreground && page==Page.TRANSCRIBE && !graph.coordinator().isBusy(); }
    private String selectedLanguage() { return language==1?"English":language==2?"auto":"Chinese"; }
    private void requestPage(Page target) { if(foreground && page!=target)guardCapture(() -> changePage(target)); }
    private void changePage(Page target) {
        if(target==Page.HOME)revokeCaptureDialog();
        if(page==target)return;
        revokeTranscriptDialog();
        if(page==Page.TRANSCRIBE) {
            graph.cancelLiveRecording();
            revokeWave(); exportPage.destroy(); exportPage=new TextExportPage<>(graph.textExport());
        }
        page=target; exportPage.foreground(foreground && page==Page.TRANSCRIBE); displayPage();
    }
    private void displayPage() { refresh(); }
    /** Voluntary navigation guards before leaving; platform pause always cancels capture. */
    private void guardCapture(Runnable action) {
        RecordingControl r=graph.asrOperation().recording();
        if(r==null || r.committed()) { action.run(); return; }
        if(r.cancelled()) { graph.appState().setLastStatus("录音已取消，等待收尾。"); action.run(); return; }
        revokeCaptureDialog();
        if(captureDialogGeneration==Long.MAX_VALUE)return; // Never reuse an exhausted dialog capability.
        final long generation=captureDialogGeneration;
        captureDialog=new AlertDialog.Builder(this).setTitle("结束录音？")
            .setMessage("停止并转写会留在转写页；丢弃后继续此动作。取消需等待麦克风真实释放。")
            .setNegativeButton("继续录音",null)
            .setNeutralButton("停止并转写",(d,w) -> {
                if(!consumeCaptureDialog(generation,r))return;
                if(r.committed())graph.appState().setLastStatus("已开始转写，将继续。"); else r.stop();
                changePage(Page.TRANSCRIBE); refresh();
            })
            .setPositiveButton("丢弃并继续",(d,w) -> {
                if(!consumeCaptureDialog(generation,r))return;
                reportCancellation(r.cancel()); action.run(); refresh();
            }).create();
        captureDialog.setOnDismissListener(dialog -> { if(generation==captureDialogGeneration)revokeCaptureDialog(); });
        try { captureDialog.show(); }
        catch(RuntimeException unavailable) { revokeCaptureDialog(); }
    }
    private boolean consumeCaptureDialog(long generation,RecordingControl expected) {
        if(generation!=captureDialogGeneration || captureDialog==null || !captureDialog.isShowing() || !foreground || isDestroyed() || isFinishing()
            || graph.asrOperation().recording()!=expected || expected.cancelled())return false;
        revokeCaptureDialog(); // Consume before stop/cancel/navigation or any external callback.
        return true;
    }
    private void revokeCaptureDialog() {
        if(captureDialogGeneration!=Long.MAX_VALUE)captureDialogGeneration++;
        AlertDialog old=captureDialog; captureDialog=null;
        if(old!=null)try { old.dismiss(); } catch(RuntimeException ignored) { /* Token is already invalid. */ }
    }
    private void reportCancellation(boolean accepted) {
        graph.appState().setLastStatus(accepted?"正在取消录音，等待麦克风释放……":"已开始转写，将继续；本次操作未取消推理。");
    }
    private void openModelManagement() { if(foreground && page==Page.HOME)guardCapture(() -> startActivity(new Intent(this,ModelManagementActivity.class))); }
    private void openLogs() { if(foreground && page==Page.HOME)guardCapture(() -> startActivity(new Intent(this,LogsActivity.class))); }
    private void shareText() {
        if(page!=Page.TRANSCRIBE || !foreground)return;
        if(graph.appState().lastText().isEmpty()) { graph.appState().setLastStatus("暂无文本可分享。"); return; }
        Intent share=new Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT,graph.appState().lastText());
        try { startActivity(Intent.createChooser(share,"分享当前文本")); }
        catch(ActivityNotFoundException e) { graph.appState().setLastStatus("没有可接收文本的应用。"); }
    }
    private void beginTextExport() {
        if(page!=Page.TRANSCRIBE || !foreground)return;
        TextExportController.Ticket ticket=exportPage.begin(graph.appState().resultState());
        if(ticket==null) { toast("导出尚未结束、文本为空或超过上限，请重试。"); return; }
        Intent save=new Intent(Intent.ACTION_CREATE_DOCUMENT).setType("text/plain").addCategory(Intent.CATEGORY_OPENABLE);
        save.putExtra(Intent.EXTRA_TITLE,"qwen-asr-"+System.currentTimeMillis()+".txt");
        try { startActivityForResult(save,ticket.requestCode); }
        catch(RuntimeException e) { exportPage.onResult(ticket.requestCode,null); toast("系统没有可用的文件选择器。"); }
    }
    private void chooseWave() {
        if(!canTranscribe() || wavePending!=0 || waveDeferred!=null)return;
        synchronized(MainActivity.class) {
            if(waveInvalid || waveHighWater>=WAVE_LAST) { toast("文件选择次数已达上限，请重启应用。"); return; }
            wavePending=++waveHighWater;
        }
        Intent intent=new Intent(Intent.ACTION_OPEN_DOCUMENT).setType("*/*").addCategory(Intent.CATEGORY_OPENABLE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { startActivityForResult(intent,wavePending); }
        catch(RuntimeException e) { revokeWave(); toast("无法打开文件选择器。"); }
    }
    private void revokeWave() { wavePending=0; waveDeferred=null; }
    private void consumeWave() {
        if(!foreground || page!=Page.TRANSCRIBE || waveDeferred==null)return;
        Uri uri=waveDeferred; revokeWave();
        if(!graph.coordinator().isBusy())graph.asrOperation().startWave(uri,selectedLanguage());
        else toast("任务处理中；未转写，请稍后重新选择。");
    }
    private void refresh() {
        AppState s=graph.appState();
        boolean busy=graph.coordinator().isBusy(); RecordingControl r=graph.asrOperation().recording();
        ModelManagementState.Snapshot importing=graph.modelManagement().importSnapshot();
        org.llmasr.minimal.modelmanagement.ModelOperationControl.Operation modelOp=graph.modelManagement().opControl().peekActive();
        String active=r!=null && !r.committed() ? r.cancelled()?"录音已取消，等待任务收尾":r.released()?"录音已结束，正在处理":"录音中 · 最长30秒"
            : modelOp!=null?"模型处理中" : busy?"任务处理中，任务继续":"";
        ModelManagementState.Snapshot modelState=graph.modelManagement().state().current();
        String modelNotice=modelState.phase==ModelManagementState.Phase.FAILED || modelState.cleanupOutcome==ModelManagementState.Outcome.FAILED
            ? "\n模型最近状态："+ModelUiText.task(modelState) : "";
        AppScreen.Page ui=new AppScreen.Page(page.name());
        if(page!=Page.HOME)ui.secondary("返回首页",foreground,this::onBackPressed);
        ui.text(graph.coordinator().isPoisoned()?graph.coordinator().poisonStatus():!graph.modelAccess().settingsStatus().isEmpty()?graph.modelAccess().settingsStatus():active+(importing==null?"":"\n模型导入："+ModelUiText.task(importing))+modelNotice+"\n转写最近状态："+s.lastStatus());
        TextExportController.State exportState=graph.textExport().state();
        ui.text(exportState.phase==TextExportController.Phase.IDLE ? "" : "TXT："+TextExportController.statusText(exportState)
            +"\n已开始的外部写入不能撤回；失败可能留下不完整文件。");
        switch(page) {
            case HOME: homePage(ui); break;
            case TRANSCRIBE: transcriptionPage(ui,busy,r,exportState,s); break;
            case IME_SETTINGS: imeSettingsPage(ui); break;
            case INFERENCE_SETTINGS: inferenceSettingsPage(ui,busy); break;
        }
        screen.show(ui);
        if(foreground && busy)getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        appStateListener.whileExportBusy(foreground && exportState.busy());
    }
    private void requestRecording() {
        if(!canTranscribe())return;
        if(!permitted()) { guardCapture(() -> requestPermissions(new String[]{android.Manifest.permission.RECORD_AUDIO},MIC_PERMISSION)); return; }
        if(!graph.readiness().snapshot().ready()) {
            graph.appState().setLastStatus("模型未准备，请返回首页→模型，校验或恢复证明。"); return;
        }
        // Live worker never keeps the Activity alive. Pause/exit cancels its original token.
        final java.lang.ref.WeakReference<MainActivity> entry=new java.lang.ref.WeakReference<>(this);
        graph.startAppRecording(selectedLanguage(),() -> {
            MainActivity owner=entry.get();
            return owner!=null && owner.foreground && owner.page==Page.TRANSCRIBE && owner.permitted();
        });
    }
    @Override public void onRequestPermissionsResult(int request,String[] permissions,int[] grants) {
        super.onRequestPermissionsResult(request,permissions,grants);
        if(request==MIC_PERMISSION && graph!=null) {
            boolean granted=grants.length>0 && grants[0]==android.content.pm.PackageManager.PERMISSION_GRANTED;
            if(!granted)graph.cancelLiveRecording();
            graph.appState().setLastStatus(granted?"已授权麦克风；请手动点击录音。":"麦克风未授权；仍可选 WAV，可在系统应用权限中开启。");
        }
    }
    private void editResult() {
        final ResultState.Snapshot original=graph.appState().resultState().begin();
        if(original.isEmpty()) { graph.appState().setLastStatus("暂无文本可编辑。"); return; }
        EditText editor=new EditText(this); editor.setText(original.text); editor.setMinLines(4);
        editor.setSaveEnabled(false); editor.setFreezesText(false);
        editor.setFilters(new android.text.InputFilter[]{new android.text.InputFilter.LengthFilter(100000)});
        new AlertDialog.Builder(this).setTitle("编辑结果（原始推理报告保留）").setView(editor)
            .setNegativeButton("取消",null).setPositiveButton("应用",(d,w) -> {
                final String edited=editor.getText().toString(); graph.asrOperation().editResult(original.revision,edited);
            }).show();
    }
    private void toast(String value) { Toast.makeText(this,value,Toast.LENGTH_LONG).show(); }
    @Override protected void onActivityResult(int request,int code,Intent data) {
        super.onActivityResult(request,code,data);
        if(page==Page.TRANSCRIBE && exportPage!=null) {
            Uri target=(code==RESULT_OK && data!=null)?data.getData():null;
            if(exportPage.onResult(request,target))return;
        }
        if(request!=wavePending || wavePending==0 || page!=Page.TRANSCRIBE)return;
        wavePending=0; // Consume before any callback/foreground transition; never reuse this code.
        Uri uri=code==RESULT_OK && data!=null && data.getClipData()==null?data.getData():null;
        if(uri!=null && "content".equals(uri.getScheme()))waveDeferred=uri;
        consumeWave();
    }
    private static boolean isImeSettingsEntry(Intent intent) {
        return intent!=null && ACTION_IME_SETTINGS.equals(intent.getAction());
    }
    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent); revokeCaptureDialog(); revokeTranscriptDialog();
        pendingEntry=isImeSettingsEntry(intent)?Page.IME_SETTINGS:Page.HOME;
    }
    private void consumeEntry() {
        Page target=pendingEntry; pendingEntry=null;
        if(target==null)return;
        RecordingControl r=graph.asrOperation().recording();
        if(r!=null && r.cancelled())graph.appState().setLastStatus("录音已取消，等待收尾。");
        else if(r!=null && r.committed())graph.appState().setLastStatus("已开始转写，将继续。");
        else if(graph.coordinator().isBusy())graph.appState().setLastStatus("任务继续，等待实际收尾。");
        changePage(target);
    }
    @Override protected void onSaveInstanceState(Bundle out) {
        out.putString("page",page.name()); out.putString("language",selectedLanguage());
        synchronized(MainActivity.class) { out.putInt("waveHighWater",waveInvalid?-1:waveHighWater); }
        super.onSaveInstanceState(out);
    }
    @Override public void onBackPressed() {
        if(graph==null) { super.onBackPressed(); return; }
        guardCapture(() -> {
            if(page!=Page.HOME) { if(graph.coordinator().isBusy())toast("任务继续，结果稍后可查看。"); changePage(Page.HOME); }
            else if(graph.coordinator().isBusy() || graph.textExport().state().busy())new AlertDialog.Builder(this).setTitle("离开应用？")
                .setMessage("任务将继续；离开后系统可能结束进程。")
                .setNegativeButton("留在首页",null).setPositiveButton("离开",(d,w) -> MainActivity.super.onBackPressed()).show();
            else super.onBackPressed();
        });
    }
    @Override protected void onResume() {
        super.onResume(); windowBack.resumed(); foreground=true;
        if(graph==null)return;
        graph.appState().addListener(appStateListener); graph.coordinator().addListener(appStateListener);
        graph.readiness().addListener(appStateListener); graph.textExport().addListener(appStateListener);
        graph.modelManagement().state().addListener(appStateListener);
        consumeEntry(); // Before picker/queued admission: a new entry cannot revive the old page.
        exportPage.foreground(page==Page.TRANSCRIBE); consumeWave(); refresh();
    }
    @Override protected void onPause() {
        windowBack.paused(); foreground=false; revokeCaptureDialog(); revokeTranscriptDialog();
        if(graph!=null) {
            refresh();
            graph.appState().removeListener(appStateListener); graph.coordinator().removeListener(appStateListener);
            graph.readiness().removeListener(appStateListener); graph.textExport().removeListener(appStateListener);
            graph.modelManagement().state().removeListener(appStateListener);
            exportPage.foreground(false); appStateListener.detach(); graph.asrOperation().cancelRecording();
        }
        getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); super.onPause();
    }
    @Override protected void onDestroy() {
        if(graph!=null && foreground)graph.cancelLiveRecording();
        revokeCaptureDialog(); revokeTranscriptDialog(); revokeWave(); if(exportPage!=null)exportPage.destroy(); appStateListener.detach(); super.onDestroy();
    }
    private final UiRefresh appStateListener=new UiRefresh(this);
    private static final class UiRefresh implements AppState.Listener, ModelReadiness.Listener, TaskCoordinator.Listener, TextExportController.Listener, ModelManagementState.Listener, Runnable {
        private final java.lang.ref.WeakReference<MainActivity> target;
        private final Handler main=new Handler(Looper.getMainLooper());
        UiRefresh(MainActivity a) { target=new java.lang.ref.WeakReference<>(a); }
        @Override public synchronized void onChange() { main.removeCallbacks(this); main.post(this); }
        synchronized void whileExportBusy(boolean busy) { main.removeCallbacks(this); if(busy)main.postDelayed(this,250L); }
        synchronized void detach() { main.removeCallbacks(this); }
        @Override public void run() {
            MainActivity a=target.get(); if(a!=null && a.foreground && !a.isDestroyed() && !a.isFinishing())a.refresh();
        }
    }
}
