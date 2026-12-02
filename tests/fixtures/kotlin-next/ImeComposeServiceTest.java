import android.content.res.Configuration;
import android.os.Handler;
import org.llmasr.minimal.AppGraph;
import org.llmasr.minimal.AsrImeService;
import org.llmasr.minimal.ImePanelUi;
import org.llmasr.minimal.audio.RecordingControl;
import org.llmasr.minimal.ime.ImeController;
import org.llmasr.minimal.ime.ImeHistoryStore;
import org.llmasr.minimal.ime.ImeSession;
import org.llmasr.minimal.task.RequestContext;
import org.llmasr.minimal.task.TaskCoordinator;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

/** Actual service + state/actions, with the existing fake Android platform and a snapshot sink. */
public final class ImeComposeServiceTest {
    private static void check(boolean ok, String why) { if (!ok) throw new AssertionError(why); }
    private static ImePanelUi panel(AsrImeService service) throws Exception {
        return (ImePanelUi) NextAppContractTest.field(service, "panelUi");
    }
    private static ImePanelUi.ImeKey key(List<ImePanelUi.ImeKey> keys, ImePanelUi.ImeIcon icon) {
        return keys.stream().filter(k -> k.getIcon() == icon).findFirst().orElseThrow(AssertionError::new);
    }
    private static void tap(ImePanelUi.ImeKey key) {
        check(key.getEnabled(), "expected enabled: " + key.getDescription());
        key.getRun().invoke();
    }
    private static final class Fixture implements AutoCloseable {
        final Path graphRoot = Files.createTempDirectory("ime-compose-host-");
        final NextAppContractTest.GraphDirectory graphDirectory = new NextAppContractTest.GraphDirectory(graphRoot);
        final AsrImeService service = new AsrImeService();
        final List<Runnable> jobs = new ArrayList<>();
        final TaskCoordinator owner = new TaskCoordinator(jobs::add);
        final AppGraph graph;
        final ImeSession original;
        final android.view.View root;
        int writes;

        Fixture() throws Exception {
            try {
                graph = graphDirectory.install(new android.content.Context(graphRoot.toFile()));
                ImeController controller = new ImeController(owner, new ImeController.Backend() {
                    public void requireModelReady() {}
                    public byte[] capture(RecordingControl control, ImeController.Progress progress) {
                        throw new AssertionError("start gate required");
                    }
                    public byte[] captureWithStart(RecordingControl control, ImeController.Progress progress,
                                                   RecordingControl.StartGate gate) {
                        gate.start(() -> {}); control.stop(); control.captureReleased(); return new byte[]{1};
                    }
                    public String transcribe(RequestContext request, byte[] pcm, String language) { return "synthetic preview"; }
                    public void cleanup(RequestContext request) {}
                }, () -> {});
                NextAppContractTest.set(service, "graph", graph);
                NextAppContractTest.set(service, "controller", controller);
                NextAppContractTest.set(service, "alive", true);
                service.connection = (text, cursor) -> { writes++; return true; };
                service.onStartInputView(service.info, false);
                original = (ImeSession) NextAppContractTest.field(service, "session");
                check(controller.start(original, "Chinese") && jobs.size() == 1, "fixture has one owned preview request");
                jobs.remove(0).run();
                check(!owner.isBusy() && original.preview().equals("synthetic preview"), "actual controller produced fixture preview");
                root = service.onCreateInputView();
            } catch (Exception | Error primary) {
                try { close(); } catch (Exception | Error cleanup) { primary.addSuppressed(cleanup); }
                throw primary;
            }
        }
        public void close() throws Exception {
            service.onDestroy();
            while (!jobs.isEmpty()) jobs.remove(0).run();
            check(!owner.isBusy(), "preview request owner terminal");
            graphDirectory.close();
            Handler.pending.clear();
        }
    }

    private static void voice() throws Exception {
        try (Fixture f = new Fixture()) {
            String preview = f.original.preview();
            AsrImeService service = f.service;
            ImePanelUi ui = panel(service);
            ImePanelUi.ImeVoiceUi first = ui.getVoice();
            check(first.getTools().size() == 5 && first.getActions().size() == 3, "five tools and three primary actions");
            check(first.getPreview().equals(preview) && f.writes == 0, "controller preview projected without auto commit");
            List<String> writes = new ArrayList<>();
            service.connection = (text, cursor) -> { writes.add(text.toString()); return true; };
            check(writes.isEmpty(), "projection never writes");
            ImePanelUi.ImeKey enter = key(first.getActions(), ImePanelUi.ImeIcon.ENTER);
            tap(enter);
            check(writes.equals(Collections.singletonList("\n")) && ui.getVoice().getPreview().equals(preview), "Enter does not consume preview");
            ImePanelUi.ImeKey commit = key(ui.getVoice().getActions(), ImePanelUi.ImeIcon.CHECK);
            tap(commit); commit.getRun().invoke();
            check(writes.equals(Arrays.asList("\n", preview)), "manual confirm writes preview exactly once");
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread worker = new Thread(() -> { try { enter.getRun().invoke(); } catch (Throwable t) { failure.set(t); } });
            worker.start(); worker.join(2000);
            check(!worker.isAlive() && failure.get() == null && writes.size() == 2, "off-main callback cannot write");
            f.root.dispatchAttached(false);
            check(ui.getVoice() == null, "detach scrubs snapshot");
            f.root.dispatchAttached(true);
            enter.getRun().invoke();
            check(writes.size() == 2, "pre-detach key stays stale after reattachment");
            tap(key(ui.getVoice().getActions(), ImePanelUi.ImeIcon.ENTER));
            check(writes.size() == 3, "reattach renders new Enter callback");
            ImePanelUi.ImeVoiceUi beforeEditorChange = ui.getVoice();
            service.info.fieldId++;
            service.onStartInput(service.info, false);
            beforeEditorChange.getChooseLanguage().invoke(1);
            key(beforeEditorChange.getActions(), ImePanelUi.ImeIcon.ENTER).getRun().invoke();
            key(beforeEditorChange.getTools(), ImePanelUi.ImeIcon.HISTORY).getRun().invoke();
            check(writes.size() == 3 && ui.getVoice().getLanguage() == 0 && ui.getHistory() == null,
                  "old editor's Enter, language and history callbacks cannot act");
            ui.getVoice().getChooseLanguage().invoke(2);
            check(ui.getVoice().getLanguage() == 2, "current language action projects chosen language");
            service.onConfigurationChanged(new Configuration());
            check(ui.getReleased() && ui.getVoice() == null, "configuration releases old panel");
            service.onCreateInputView();
            check(panel(service) != ui, "configuration uses a newly owned panel");
        }
    }

    private static void floatingEnter() throws Exception {
        try (Fixture f = new Fixture()) {
            ImePanelUi ui = panel(f.service);
            android.view.ViewGroup stage = (android.view.ViewGroup) f.root;
            stage.width = 800; stage.height = 600;
            android.view.View decor = f.service.getWindow().getWindow().decor;
            decor.width = 800; decor.height = 600;
            tap(key(ui.getVoice().getTools(), ImePanelUi.ImeIcon.FLOAT));
            check(!key(ui.getVoice().getActions(), ImePanelUi.ImeIcon.ENTER).getEnabled(), "hidden floating panel rejects Enter");
            stage.measure(android.view.View.MeasureSpec.makeMeasureSpec(800, android.view.View.MeasureSpec.EXACTLY),
                          android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY));
            stage.dispatchLayout(); stage.dispatchLayout();
            check(ui.getView().isShown(), "floating panel is now physically visible on host fake");
            ImePanelUi.ImeKey enter = key(ui.getVoice().getActions(), ImePanelUi.ImeIcon.ENTER);
            check(enter.getEnabled(), "floating placement republishes Enter without a separate event");
            tap(enter);
            check(f.writes == 1 && NextAppContractTest.field(f.service, "session") == f.original,
                  "first floating Enter writes one newline in the same editor session");
        }
    }

    private static ImeHistoryStore.Snapshot snapshot(ImeHistoryStore store) throws Exception {
        AtomicReference<ImeHistoryStore.Snapshot> value = new AtomicReference<>();
        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
        check(store.snapshot(s -> { value.set(s); done.countDown(); }), "snapshot accepted");
        check(done.await(4, java.util.concurrent.TimeUnit.SECONDS), "actual history worker settled");
        return value.get();
    }

    private static void history() throws Exception {
        try (Fixture f = new Fixture()) {
            String preview = f.original.preview();
            AsrImeService service = f.service;
            ImePanelUi ui = panel(service);
            ImeHistoryStore store = new ImeHistoryStore(() -> f.graphRoot.resolve("compose-history").toFile());
            java.lang.reflect.Field io = ImeHistoryStore.class.getDeclaredField("io");
            io.setAccessible(true);
            f.graphDirectory.track((java.util.concurrent.ExecutorService) io.get(store));
            NextAppContractTest.set(f.graph, "imeHistory", store);
            store.append("local synthetic alpha"); store.append("local synthetic beta");
            check(snapshot(store).records.size() == 2, "two fixture history rows");
            tap(key(ui.getVoice().getTools(), ImePanelUi.ImeIcon.HISTORY));
            check(!ui.getHistory().getClear().getEnabled() && ui.getHistory().getCards().isEmpty(), "history loading gated");
            snapshot(store); Handler.drain();
            ImePanelUi.ImeHistoryUi ready = ui.getHistory();
            check(ready.getClear().getEnabled() && ready.getCards().size() == 2, "real history snapshot projected");
            ImePanelUi.ImeHistoryCardUi first = ready.getCards().get(0);
            first.getMore().invoke();
            check(ui.getHistory().getMenu().getOptions().size() == 4, "explicit long press exposes four existing menu actions");
            ImePanelUi.ImeHistoryMenuUi menu = ui.getHistory().getMenu();
            first.getInsert().invoke(); ready.getClear().getRun().invoke();
            check(f.writes == 0 && snapshot(store).records.size() == 2, "open menu gates stale card/clear callbacks");
            check(service.onKeyDown(4, new android.view.KeyEvent()) && service.onKeyUp(4, new android.view.KeyEvent()), "Back consumes menu only");
            menu.getOptions().get(2).getSecond().invoke(); first.getRemove().invoke();
            check(ui.getHistory().getMenu() == null && snapshot(store).records.size() == 2, "dismissal revokes the prior epoch");
            ImePanelUi.ImeHistoryCardUi renewed = ui.getHistory().getCards().get(0);
            renewed.getRemove().invoke(); renewed.getRemove().invoke();
            check(!ui.getHistory().getClear().getEnabled() && ui.getHistory().getCards().stream().noneMatch(ImePanelUi.ImeHistoryCardUi::getEnabled), "pending delete leaves old rows inert");
            check(snapshot(store).records.size() == 1, "explicit swipe action applies one mutation");
            Handler.drain();
            ImePanelUi.ImeHistoryCardUi retained = ui.getHistory().getCards().get(0);
            retained.getInsert().invoke(); retained.getInsert().invoke();
            check(f.writes == 1 && ui.getHistory() == null && f.original.preview().equals(preview), "history insertion never consumes voice preview or repeats");
            tap(key(ui.getVoice().getTools(), ImePanelUi.ImeIcon.HISTORY)); snapshot(store); Handler.drain();
            ImePanelUi.ImeHistoryCardUi stale = ui.getHistory().getCards().get(0);
            service.info.inputType = 129;
            service.onStartInput(service.info, false);
            stale.getInsert().invoke(); stale.getRemove().invoke();
            check(f.writes == 1 && ui.getHistory() == null && snapshot(store).records.size() == 1, "sensitive editor revokes history visibility and old action capabilities");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0 || args[0].equals("voice")) voice();
        if (args.length == 0 || args[0].equals("history")) history();
        if (args.length == 0 || args[0].equals("float")) floatingEnter();
        System.out.println("PASS current IME service snapshot callbacks (synthetic host; not Compose pixels or Android windows)");
    }
}
