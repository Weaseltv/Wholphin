#!/usr/bin/env bash
# Local Android TV navigation checks. No device or media-server account required.
set -euo pipefail
project=$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")/.." && pwd)
cd -- "$project"
mkdir -p build
navigation_scratch=$(mktemp -d "$project/build/navigation-tests.XXXXXXXX")
trap 'rm -rf -- "$navigation_scratch"' EXIT
mkdir "$navigation_scratch/tmp"

# As in test-preload.sh, constrain discovery before Java 17 loads unrelated sample classes.
cat > "$navigation_scratch/suite.gradle" <<'GRADLE'
allprojects {
    tasks.withType(org.gradle.api.tasks.testing.Test).configureEach {
        systemProperty 'weaselplex.snapshotExperiment', 'true'
        def suites = [
            'SavedHomeTest',
            'SavedHomeDecodeExperimentTest',
            'HomeOpeningTest',
            'HomeInteractionTest',
            'AppTabRowTest',
            'AttachedViewsTest',
            'PendingPosterRowTest',
            'PosterPreviewTest',
            'ItemImageViewTest',
            'CardBindingTest',
            'BaseItemDestinationTest',
            'SeasonPosterTest',
            'TestHomeRowSamples',
            'RecentlyAddedExtrasTest',
            'RecentlyAddedShowsTest',
            'EpisodeNumberRangesTest',
            'KidHomeViewModelTest',
            'KidHomeCollectionsTest',
            'KidHomeCacheTest',
            'KidNavigationTest',
            'KidTitlePageTest',
            'KidSessionGateTest',
            'KidSessionCoordinatorTest',
            'KidContentFilterTest',
            'KidContentGuardTest',
            'KidContentRulesTest',
            'RequestPagerKidTest',
            'ProfileChooserLockTest',
            'SavedProfileChecksTest',
            'ServerRepositoryTest',
            'KidServerRepositoryTest',
            'AbandonedPublicationTest',
            'AppResumeTest',
            'VersionCompareTests',
            'PerfTraceTest',
            'AppPreferencesSerializerTest',
            'ProfileImageCacheStartTest',
            'WhatsNewServiceTest',
            'CoachMarkOverlayStartTest',
            'RequestActivityTest',
            'RequestsForegroundTest',
            'TitleProgressTest',
            'NavDrawerLibrariesTest',
            'NavDrawerOrderTest',
            'LatestNextUpServiceTests',
            'LatestNextUpSchedulerServiceTest',
            'KidWorkerSessionTest',
            'NextUpSyncTest',
            'NextUpTest',
            'SuggestionServiceTest',
            'SuggestionsCacheTest',
            'SuggestionsSchedulerServiceTest',
            'PreloadManagerEnabledTest',
            'TvProviderWorkerSessionTest',
            'LauncherRowsTest',
            'TestMainActivityViewModel',
            'CollectionIndexTest',
            'CollectionFolderViewModelTest',
            'CollectionFolderInteractionTest',
            'CardGridAdapterTest',
            'CardGridInteractionTest',
            'AlphabetJumpTest',
            'StreamingQuickListServiceTest',
            'StreamingCardDetailsTest',
            'StreamingSnapshotReadExperimentTest',
            'StreamingCollectionsTest',
            'StreamingCollectionViewModelTest',
            'FuzzySearchTest',
            'SearchLookupServiceTest',
            'SearchIndexServiceTest',
            'SearchLibraryInitializationTest',
            'SearchViewModelsTest',
            'SearchInteractionTest',
            'RequestResultRowsTest',
            'SearchSectionTest',
            'RecommendedNavigationTest',
            'RecommendedInteractionTest',
            'NavHostLibraryTest',
            'MovieNavigationTest',
            'MovieDetailsMemoryTest',
            'SeerrReconnectPolicyTest',
            'SeerrQuickConnectUrlTest',
            'TestSeerrPermission',
            'SeerrKidGuardTest',
            'SeerrSessionTagTest',
            'SeerrSignInCooldownTest',
            'SeerrSearchTransportTest',
            'SeerrQuickConnectTransportTest',
            'SeerrQuickConnectLoginTest',
            'DiscoverSearchViewModelTest',
            'DiscoverSubmitTest',
            'SettingsAllScreensSmokeTest',
            'LayoutAndDestinationSmokeTest',
            'UpdateFlowTest',
            'TestUpdateChecker',
            'TestUpdatePrompt',
        ]
        suites.each { include "**/${it}.class" }
        systemProperty 'java.io.tmpdir', rootProject.property('navigationTestDirectory')
        maxParallelForks = 1
        maxHeapSize = '1800m'
        testLogging { events 'failed', 'skipped' }
    }
}
GRADLE
./gradlew -I "$navigation_scratch/suite.gradle" :app:testWeaselfinDebugUnitTest \
    "-PnavigationTestDirectory=$navigation_scratch/tmp" -PWeaselPlexTargetAbi=arm64-v8a "$@"
python3 -B scripts/benchmark-startup.py --self-check
python3 -B scripts/benchmark_collection_revision.py
