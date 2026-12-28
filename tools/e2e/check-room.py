"""Select and verify the two isolated Room suites. Building test APKs is not a pass."""

from pathlib import Path
import sys
import xml.etree.ElementTree as ET


SUITES = {
    'me.rerere.rikkahub.data.repository.OriginalHistoryRoomTest': {
        'roomCheckpointAndReopenStayOutsidePublishedDatabaseAndRestore',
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


if __name__ == '__main__':
    if sys.argv[1:] == ['classes']:
        print(','.join(SUITES))
    else:
        for suite, count in check(Path(sys.argv[1]), sys.argv[2]).items():
            print(f"Verified {suite} ({count} tests)")
