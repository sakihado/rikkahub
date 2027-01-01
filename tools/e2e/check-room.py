"""Select and verify Room and upgrade suites. Building test APKs is not a pass."""

import os
from pathlib import Path
import subprocess
import sys
import xml.etree.ElementTree as ET


UPGRADE_REGRESSIONS = {
    'staleContextCoordinatesDoNotBlockUpgradeOrReviveHiddenMaterial',
    'regeneratedImportPreservesEditsSupplementsAndApprovalAcrossForkAndRestore',
}

SUITES = {
    'me.rerere.rikkahub.data.sync.HistoryUpgradeTest': {
        *UPGRADE_REGRESSIONS,
        'frozenDatabaseUpgradesOnceAndRetainsOriginalBatch',
        'restoreResumesAfterMovesAndV2BackupKeepsNewHistory',
        'partialRestoreCannotSubstituteUnrelatedLocalFiles',
        'brokenRowRejectsWholeCopyBeforePublication',
        'missingFilesAreRecheckedAtRestartBeforeAnyLiveMove',
        'sourceWalSurvivesInterruptedExportAndRejectedTarget',
    },
    'me.rerere.rikkahub.data.repository.OriginalHistoryRoomTest': {
        'roomCheckpointAndReopenThroughPublishedFactory',
    },
    'me.rerere.rikkahub.data.repository.ConversationRepositoryTransactionTest': {
        'onlyChangedRowsAreWrittenAndRemovedFavoritesCommitWithTheHeader',
        'favoriteFailureRollsBackHeaderAndNodeChanges',
        'pendingCheckpointIndexSurvivesRoomCloseAndIsRebuiltFromCommittedRows',
        'failedIndexCommitHidesStaleMatchesAndRetriesTheLatestRevision',
        'interruptedRebuildCanResumeAndDeletionDoesNotResurrectAQueuedConversation',
        'collisionCannotMoveAnotherConversationsNode',
        'legacyIndexGapDoesNotMoveAppendedMessageAheadOfTheOldTail',
        'aSkippedBrokenRowIsNeverTreatedAsADeletion',
        'archiveLookupScansBranchesAndFailedForkCleansUpCopiedArchives',
    },
    'me.rerere.rikkahub.data.sync.DatabaseBackupTest': {
        'legacyWalIsMergedWithoutShmAndWithoutChangingOriginalArchiveFiles',
        'snapshotContainsWalCommitsAndFtsTablesAndNeedsNoSidecars',
        'corruptDatabaseIsRejected',
    },
    'me.rerere.rikkahub.data.sync.BackupManagerTest': {
        'settingsOnlyRestoreCannotDropAnAssistantReferencedByTheLiveDatabase',
        'oldArchiveIgnoresShmAndLeavesLiveDatabaseUntouchedUntilStartup',
        'newArchiveContainsStandaloneDatabaseAndNoWalOrShm',
        'launchCountStaysInSettingsJsonThroughBackupAndStaging',
        'archiveWithoutLaunchCountRestoresItAsZero',
        'mediaCreationFilesKeepTheirDirectoriesAndSkipUnfinishedDownloads',
        'snapshotProtectsAttachmentsUntilTheLastCopy',
        'corruptLiveCopyIsNeverRecreated',
        'unsupportedSchemaIsRejectedBeforePublishing',
    },
}


def check(root, sha):
    if (root / 'sha.txt').read_text().strip() != sha:
        raise ValueError('Wrong commit for Room results')
    seen = set()
    for path in root.rglob('TEST-*.xml'):
        for case in ET.parse(path).iter('testcase'):
            key = case.get('classname'), case.get('name')
            if key in seen or any(case.find(tag) is not None for tag in ('skipped', 'error', 'failure')):
                raise ValueError(f'Duplicate, skipped or failed Room test: {key}')
            seen.add(key)
    missing = {(suite, test) for suite, names in SUITES.items() for test in names} - seen
    if missing:
        raise ValueError(f'Missing Room tests: {sorted(missing)}')
    return {suite: sum(name == suite for name, _ in seen) for suite in SUITES}


def run_device(root, sha, results):
    # A comma-separated class filter produced a successful run with just the first class.
    # Each Gradle invocation writes the same device XML name, so archive it before the next.
    root.mkdir(parents=True)
    (root / 'sha.txt').write_text(sha + '\n')
    if any(results.rglob('TEST-*.xml')):
        raise ValueError('Expected a clean device report directory')
    failed = []
    for suite in SUITES:
        print(f'Running {suite}', flush=True)
        result = subprocess.run([
            './gradlew', ':app:connectedGithubDebugAndroidTest', '--build-cache', '--no-daemon',
            '--console=plain', '-Pandroid.injected.build.abi=x86_64',
            f'-Pandroid.testInstrumentationRunnerArguments.class={suite}',
        ])
        reports = list(results.rglob('TEST-*.xml'))
        for report in reports:
            target = root / suite / report.relative_to(results)
            target.parent.mkdir(parents=True, exist_ok=True)
            report.rename(target)
        if result.returncode or not reports:
            failed.append(suite)
    if failed:
        raise RuntimeError(f'Gradle failed or missing device XML: {failed}')


if __name__ == '__main__':
    if sys.argv[1:] == ['run-device']:
        if os.getenv('GITHUB_ACTIONS') != 'true' or os.getenv('ANDROID_SERIAL') != 'emulator-5554':
            raise SystemExit('Disposable CI emulator required')
        root, sha = Path('build/room'), os.environ['GITHUB_SHA']
        run_device(root, sha, Path('app/build/outputs/androidTest-results/connected'))
    else:
        root, sha = Path(sys.argv[1]), sys.argv[2]
    if sys.argv[3:] in (["before-storage"], ["initial-upgrade"], ["before-upgrade-regressions"]):
        SUITES['me.rerere.rikkahub.data.sync.BackupManagerTest'] -= {
            'snapshotProtectsAttachmentsUntilTheLastCopy', 'corruptLiveCopyIsNeverRecreated',
        }
    if sys.argv[3:] in (["initial-upgrade"], ["before-upgrade-regressions"]):
        SUITES['me.rerere.rikkahub.data.sync.HistoryUpgradeTest'] -= UPGRADE_REGRESSIONS
    if sys.argv[3:] == ["initial-upgrade"]:
        SUITES['me.rerere.rikkahub.data.sync.HistoryUpgradeTest'] -= {
            'missingFilesAreRecheckedAtRestartBeforeAnyLiveMove', 'sourceWalSurvivesInterruptedExportAndRejectedTarget',
        }
    if sys.argv[3:] == ["pre-upgrade"]:
        SUITES = {name: methods for name, methods in SUITES.items() if ".repository." in name}
        SUITES["me.rerere.rikkahub.data.repository.OriginalHistoryRoomTest"] = {
            "roomCheckpointAndReopenStayOutsidePublishedDatabaseAndRestore",
        }
    for suite, count in check(root, sha).items():
        print(f"Verified {suite} ({count} tests)")
