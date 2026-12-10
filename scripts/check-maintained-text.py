#!/usr/bin/env python3
"""Read-only whitespace/encoding gate for an explicit maintained-text inventory.
Not a Java/Kotlin style formatter; historical raw evidence is deliberately excluded.
"""
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
INVENTORY = (
    'android/app/src/org/llmasr/minimal/model/InferenceBackend.kt',
    'tests/backend_selection_contract_test.py',
    'tests/backend_settings_activity_test.py',
    'tests/native_backend_isolation_probe.cpp',
    'tests/native_backend_isolation_test.py',
    'tests/native_backend_closure_test.py',
    'scripts/native_object_inventory.py',
    'native/object-inventory.json',
    'android/app/src/org/llmasr/minimal/AppGraph.kt',
    'android/app/src/org/llmasr/minimal/AppScreen.kt',
    'android/app/src/org/llmasr/minimal/ImeCardGesture.kt',
    'android/app/src/org/llmasr/minimal/ImePanelContent.kt',
    'android/app/src/org/llmasr/minimal/ImePanelUi.kt',
    'android/app/src/org/llmasr/minimal/asr/JniNativeTranscription.java',
    'android/app/src/org/llmasr/minimal/asr/InferenceAdapter.kt',
    'android/app/src/org/llmasr/minimal/asr/TranscriptOptions.kt',
    'android/app/src/org/llmasr/minimal/asr/NativeResponse.kt',
    'android/app/src/org/llmasr/minimal/model/ModelAccess.kt',
    'android/app/src/org/llmasr/minimal/task/TaskCoordinator.kt',
    'native/apk/asr_jni.cpp',
    'native/cmake/finalize-mnn.cmake',
    'scripts/build-native-artifact.sh',
    'scripts/link-native-artifact.py',
    'scripts/verify-native-artifact.py',
    'scripts/check-jni-symbols.py',
    'scripts/prepare-native-sources.py',
    'build.gradle.kts',
    'android/app/AndroidManifest.xml',
    'android/app/build.gradle.kts',
    'tests/app_navigation_contract_test.py',
    'tests/melo_picker_contract_test.py',
    'tests/fixtures/melotts/MeloPickerHost.kt',
    'tests/fixtures/melotts/MeloPickerPlatform.kt',
    'tests/fixtures/melotts/MeloToastPlatform.kt',
    'tests/fixtures/melotts/MeloAndroidStorageTest.kt',
    'tests/fixtures/melotts/MeloImportStatusTest.kt',
    'tests/ime_ui_contract_test.py',
    'tests/ime_card_gesture_test.py',
    'tests/ime_compose_contract_test.py',
    'tests/ime_compose_service_test.py',
    'tests/ime_modal_revision_source_test.py',
    'tests/fixtures/kotlin-next/ImeCardGestureTest.java',
    'tests/fixtures/kotlin-next/ImeComposeServiceTest.java',
    'tests/fixtures/kotlin-next/ImePanelUiHost.kt.in',
    'tests/ime_floating_contract_test.py',
    'android/app/src/org/llmasr/minimal/ime/ImePanelGeometry.kt',
    'android/app/src/org/llmasr/minimal/platform/ImePanelWindow.kt',
    'tests/ime_history_contract_test.py',
    'tests/ime_history_panel_test.py',
    'tests/fixtures/kotlin-next/ImeHistoryContractTest.java',
    'android/app/src/org/llmasr/minimal/ime/ImeCapture.kt',
    'android/app/src/org/llmasr/minimal/ime/ImeHistory.java',
    'android/app/src/org/llmasr/minimal/ime/ImeHistoryStore.java',
    'tests/ime_readiness_cleanup_test.py',
    'docs/app-navigation.md',
    'docs/model-management.md',
    'docs/runtime-logs.md',
    'docs/voice-ime.md',
    'android/app/src/org/llmasr/minimal/MainActivity.kt',
    'android/app/src/org/llmasr/minimal/ModelManagementActivity.java',
    'android/app/src/org/llmasr/minimal/AsrImeService.kt',
    'android/app/src/org/llmasr/minimal/ImeTextEditActivity.java',
    'android/app/src/org/llmasr/minimal/platform/ImeTextEditDraft.java',
    'android/app/src/org/llmasr/minimal/ime/ImeController.kt',
    'tests/activity_window_source_test.py',
    'tests/text_export_source_test.py',
    'tests/model_android_source_test.py',
    'tests/apk_report_binding_test.py',
    'scripts/check-minimal-apk.py',
    'scripts/app_package_assets.py',
    'native/apk/silero_observation.h',
    'scripts/nix-env.sh',
    'scripts/verify-gradle.sh',
    'scripts/verify-local.sh',
    'scripts/host-suite-scheduler.py',
    'tests/host_suite_scheduler_test.py',
    'scripts/check-maintained-text.py',
    'tests/kotlin_test_slice_test.py',
    'core/src/test/kotlin/CoreRegressionJUnitTest.kt',
    'android/asr-runtime/src/test/kotlin/RuntimeRegressionJUnitTest.kt',
    'tests/MinimalApkTest.kt',
    'tests/ResultFilesTest.kt',
    'tests/NativeResponseTest.kt',
    'tests/ModelOperationControlTest.kt',
    'tests/ModelRepositoryDeleteTest.kt',
    'tests/ModelPrivateRootTest.kt',
    'tests/TextExportFatalTest.kt',
    'tests/TextExportSafetyTest.kt',
    'tests/local_verify_entry_test.py',
    'tests/maintained_text_test.py',
    'tests/logs_activity_picker_test.py',
    'tests/AdmissionBoundaryTest.kt',
    'tests/ImeSessionTest.kt',
    'tests/InferenceAdapterTest.kt',
    'tests/model_residency_contract_test.py',
    'tests/native_residency_bridge_test.py',
    'tests/native_residency_bridge_probe.cpp',
    'tests/native_request_cleanup_probe.cpp',
    'tests/native_session_reuse_probe.cpp',
    'tests/native_llm_request_probe.cpp',
    'tests/native_tokenizer_request_probe.cpp',
    'tests/native_request_probe_support.hpp',
    'tests/native_request_cleanup_test.sh',
    'reports/model-residency-zcm/status.md',
    'reports/model-residency-zcm/targeted-inputs.json',
    'reports/model-residency-zcm/native-identity.md',
    'reports/model-residency-zcm/native-identity-inputs.json',
    'reports/model-residency-zcm/full.md',
    'reports/model-residency-zcm/full-inputs.json',
    'reports/model-residency-zcm/gate-sync.md',
    'reports/model-residency-zcm/gate-sync-inputs.json',
    'reports/model-residency-zcm/full-repaired.md',
    'reports/model-residency-zcm/full-repaired-inputs.json',
    'reports/model-residency-zcm/runtime-test-closure.md',
    'reports/model-residency-zcm/runtime-test-closure-inputs.json',
    'reports/model-residency-zcm/full-final.md',
    'reports/model-residency-zcm/full-final-inputs.json',
    'reports/model-residency-zcm/patch-representation.md',
    'reports/model-residency-zcm/patch-representation-inputs.json',
    'tests/LogExportTest.kt',
    'tests/ModelAndroidHelpersTest.kt',
    'tests/ModelManagementControllerTest.kt',
    'tests/ModelNotificationTest.kt',
    'tests/ModelProviderBoundaryTest.kt',
    'tests/ModelReadinessTest.kt',
    'tests/ModelRepositoryCancelTest.kt',
    'tests/ModelRepositoryTest.kt',
    'tests/ModelReviewFixTest.kt',
    'tests/RecordingRaceTest.kt',
    'tests/RequestRunnerTest.kt',
    'tests/RuntimeLogCoreTest.kt',
    'tests/RuntimeLogStoreErrorTest.kt',
    'tests/RuntimeLogWorkerErrorTest.kt',
    'tests/TaskCoordinatorTest.kt',
    'tests/TextExportTest.kt',
    'tests/runtime_log_enum_mutant_test.py',
    'tests/model_review_mutation_test.py',
    'core/build.gradle.kts',
    'reports/kotlin-tests-p9/status.md',
    'android/app/src/org/llmasr/minimal/LogsActivity.kt',
    'tests/kotlin_next_migration_test.py',
    'tests/ime_start_boundary_test.py',
    'tests/fixtures/kotlin-next/NextAppContractTest.java',
    'tests/fixtures/kotlin-next/SharedLiveCallersTest.java',
    'android/app/src/org/llmasr/minimal/transcription/LiveParagraph.java',
    'android/app/src/org/llmasr/minimal/transcription/LiveRecordingEvents.kt',
    'android/app/src/org/llmasr/minimal/transcription/LiveRecordingSession.kt',
    'tests/kotlin_runtime_migration_test.py',
    'tests/fixtures/kotlin-runtime/RuntimeContractTest.java',
    'android/app/src/org/llmasr/minimal/audio/ForegroundRecorder.kt',
    'android/app/src/org/llmasr/minimal/ime/ImeBackend.kt',
    'android/app/src/org/llmasr/minimal/model/SafModelSource.kt',
    'android/app/src/org/llmasr/minimal/platform/OperationContext.kt',
    'android/asr-runtime/build.gradle.kts',
    'android/asr-runtime/gradle.lockfile',
    'reports/kotlin-runtime-p7/status.md',
    'reports/kotlin-next-p5/status.md',
    'scripts/test-minimal-apk.sh',
    'reports/runtime-logs-picker/status.md',
    'scripts/check-fast-task-graph.py',
    'tests/fast_task_graph_test.py',
    'tests/local_verify_fault_test.py',
    'tests/dependency_checksum_fixture.py',
    'tests/dependency_checksum_fixture_test.py',
    'tests/gradle_dependency_verification_test.sh',
    'gradle/verify-lint-tools.gradle',
    'gradle/lint-tool-identity.json',
    'tests/gradle_lint_verification_test.py',
    'tests/lint_report_test.py',
    'tests/lint_identity_test.py',
    'tests/fixtures/lint-error/build.gradle',
    'tests/fixtures/lint-error/settings.gradle',
    'tests/fixtures/lint-error/src/main/AndroidManifest.xml',
    'tests/fixtures/lint-error/src/main/java/org/llmasr/lintfixture/LintProbe.java',
    'docs/local-verification.md',
    'docs/module-test-map.md',
    'settings.gradle.kts',
    'scripts/verify-gradle-apk.py',
    'scripts/verify-android-test-apk.py',
    'tests/android_test_apk_test.py',
    'tests/android_test_inputs_test.py',
    'tests/android_test_fixture_test.py',
    'reports/android-test-p1/status.md',
    'android/test-host/build.gradle.kts',
    'android/test-host/gradle.lockfile',
    'android/test-host/src/main/AndroidManifest.xml',
    'android/test-host/src/main/kotlin/org/llmasr/minimal/testhost/ImeHostActivity.kt',
    'android/test-host/src/androidTest/AndroidManifest.xml',
    'android/test-host/src/androidTest/kotlin/org/llmasr/minimal/testhost/FixtureInstrumentationTest.kt',
    'android/test-host/src/androidTest/java/org/llmasr/minimal/testhost/FakeDocumentsProvider.java',
    'android/test-host/src/test/kotlin/org/llmasr/minimal/testhost/FixtureContractTest.kt',
    'android/test-host/fixtures/java/org/llmasr/minimal/testhost/FakePorts.kt',
    'android/test-host/fixtures/java/org/llmasr/minimal/testhost/FixtureChecks.kt',
    'tests/kotlin_testhost_migration_test.py',
    'reports/kotlin-testhost-p10/status.md',
    'android/app/src/org/llmasr/minimal/audio/RecordingControl.java',
    'android/app/src/org/llmasr/minimal/task/RequestContext.java',
    'tests/KotlinMigrationTest.java',
    'tests/kotlin_to_java_contract_test.py',
    'tests/gradle_inputs_test.py',
    'reports/kotlin-to-java-p1/status.md',
    'reports/ime-return-23p/status.md',
    'reports/ime-return-lsk/status.md',
    'android/app/src/org/llmasr/minimal/model/ModelVerification.kt',
    'android/app/src/org/llmasr/minimal/model/ModelResidency.kt',
    'android/app/src/org/llmasr/minimal/model/AndroidModelVerificationIo.kt',
    'tests/model_zip_import_contract_test.py',
    'tests/model_zip_picker_test.py',
    'tests/ModelZipImportTest.kt',
    'docs/model-package-format.md',
    'tests/model_verification_contract_test.py',
    'tests/android_model_verification_io_test.py',
    'reports/model-verification-zcm/status.md',
    'reports/model-verification-zcm/targeted-inputs.json',
)


def maintained_inventory(root):
    # Share the same live module collector; newly added source is checked too.
    import importlib.util
    if str(ROOT / 'scripts') not in sys.path:
        sys.path.insert(0, str(ROOT / 'scripts'))
    spec = importlib.util.spec_from_file_location('android_text_inputs', ROOT / 'scripts/verify-android-test-apk.py')
    checker = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(checker)
    return sorted(set(INVENTORY).union(checker.module_inputs(root)))


def check_bytes(data, label):
    try:
        text = data.decode('utf-8')
    except UnicodeDecodeError as error:
        raise ValueError(f'{label}: invalid UTF-8') from error
    if '\r' in text:
        raise ValueError(f'{label}: CR line ending')
    if '\x00' in text:
        raise ValueError(f'{label}: NUL byte')
    if not text.endswith('\n'):
        raise ValueError(f'{label}: missing final newline')
    for number, line in enumerate(text.split('\n'), 1):
        if line.endswith((' ', '\t')):
            raise ValueError(f'{label}:{number}: trailing whitespace')
        if line.startswith('\t'):
            raise ValueError(f'{label}:{number}: tab indentation')


def check_inventory(root):
    inventory = maintained_inventory(root)
    for relative in inventory:
        path = root / relative
        if path.is_symlink() or not path.is_file():
            raise ValueError(f'{relative}: missing file or symlink')
        check_bytes(path.read_bytes(), relative)
    print(f'PASS maintained text: {len(inventory)} explicit/live module files (read-only)')


if __name__ == '__main__':
    try:
        check_inventory(ROOT)
    except (ValueError, OSError) as error:
        print(f'FATAL: {error}', file=sys.stderr)
        sys.exit(1)
