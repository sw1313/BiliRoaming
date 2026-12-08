package me.custom.biliextras.hook;

import com.bilibili.video.story.StoryDetail;
import com.bilibili.video.story.space.StorySpaceFragment;
import com.bilibili.video.story.space.j;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.Before;
import org.junit.Test;
import static org.junit.Assert.*;

public final class StoryResumeRegressionTest {
    private StoryBackgroundAutoNextHook hook;
    private final StoryBackgroundAutoNextHook.Companion state = StoryBackgroundAutoNextHook.Companion;

    private Object call(String name, Object... args) throws Exception {
        for (Method method : StoryBackgroundAutoNextHook.class.getDeclaredMethods()) {
            if (method.getName().equals(name) && method.getParameterCount() == args.length) {
                method.setAccessible(true);
                return method.invoke(hook, args);
            }
        }
        throw new NoSuchMethodException(name);
    }

    @Before public void reset() throws Exception {
        hook = new StoryBackgroundAutoNextHook(getClass().getClassLoader());
        call("clearSpaceSnapshots");
        call("clearRetainedMainTab", "test-reset");
        call("clearPausedResumeIntent", "test-reset");
        state.setAppBackgroundResumeHandoffEligible(false);
        state.setResumeHandoffHost(null);
        state.setVisibleOuterTabIndex(1);
        state.setPendingPostW2SurfaceRebind(false);
        state.setInBackground(false);
        state.setActivityPaused(false);
        state.setResumeFeedSnapshot(null);
        state.setResumeFeedRestoreInProgress(false);
        state.setResumeFeedRestorePlayer(null);
        state.setResumeHandoffCount(-1);
        state.setResumeHandoffIndex(-1);
        state.setResumeHandoffId(null);
        state.setLiveEngineIndex(-1);
        state.setTrackedIndex(-1);
        state.setBackgroundEngineIndex(-1);
        state.setBackgroundEngineMoved(false);
        state.setPlayingStoryKey(null);
        state.setActiveStoryKey(null);
        state.setPostResumeFeedGuardUntilMs(0L);
        state.setForegroundPlaybackRecoveryGeneration(0);
        state.setOuterTabRenderRecoveryGeneration(0);
        state.setForegroundMetadataHealGeneration(0);
        state.setActiveStoryPlayer(null);
        state.setMainFeedStoryPlayer(null);
        state.setUpSpaceStoryPlayer(null);
        state.getPlayerHostByInstance().clear();
    }

    @Test public void readsRealDexSpaceType() throws Exception {
        assertEquals(4, call("relatedSpaceType", new StorySpaceFragment(4, null)));
    }

    @Test public void mainEntryResponseKeepsTheRequestedPartWhenTheServerSendsItLater() throws Exception {
        StoryDetail otherPart = new StoryDetail("BVentry", 12, 100);
        StoryDetail requested = new StoryDetail("BVentry", 13, 100);
        StoryDetail next = new StoryDetail("BVnext", 20, 200);
        java.util.List<StoryDetail> response = Arrays.asList(otherPart, next, requested);
        assertEquals(Arrays.asList(requested, otherPart, next),
            call("preserveMainEntryVideo", response, null, 100L, "BVentry", 13L));
        assertEquals(Arrays.asList(otherPart, next, requested), response);
    }

    @Test public void mainEntryResponseRetainsTheLocalCardOnlyWhenItMatchesTheRequestedVideo() throws Exception {
        StoryDetail entry = new StoryDetail("BVentry", 13, 100);
        StoryDetail next = new StoryDetail("BVnext", 20, 200);
        java.util.List<StoryDetail> response = Arrays.asList(next);
        assertEquals(Arrays.asList(entry, next), call("preserveMainEntryVideo", response, entry, 0L, "BVentry", 13L));
        assertNull(call("preserveMainEntryVideo", response, entry, 100L, "BVentry", 12L));
        assertNull(call("preserveMainEntryVideo", response, null, 100L, "BVentry", 13L));
        assertNull(call("preserveMainEntryVideo", response, entry, 0L, null, 0L));
    }

    @Test public void restoredMainRejectsLateInitialResponseBeforeItCanPauseThePlayer() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        java.util.List<StoryDetail> original = new java.util.ArrayList<>(main.adapter.items);
        state.setResumeFeedSnapshot(new java.util.ArrayList<Object>(original));
        state.setResumeHandoffHost("com.bilibili.video.story.StoryVideoFragment");
        state.setResumeHandoffId("BVmain3/4");
        state.setResumeHandoffCount(original.size());
        state.setPostResumeFeedGuardUntilMs(System.currentTimeMillis() + 12000L);
        assertEquals(true, call("shouldBlockInitialMainFeedResponse", main, Arrays.asList(new StoryDetail("BVlate", 99))));
        assertEquals(false, call("shouldBlockInitialMainFeedResponse", main, original));
    }

    @Test public void resourceRetryDoesNotUseAStaleProviderPointer() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(7);
        player.story.handler.provider.index = 1;
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, -1L));
        assertEquals(0, player.story.handler.provider.reloadCalls);
        player.story.handler.provider.index = 0;
        assertEquals(true, call("reloadUnpreparedPlayableItem", player, 0, -1L));
        assertEquals(1, player.story.handler.provider.reloadCalls);
    }

    @Test public void delayedRecoveryDoesNotReuseThePausePositionAfterUserPlay() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        state.setActiveStoryPlayer(player);
        player.story.position = 23000L;
        call("capturePausedResumeIntent", player);
        Runnable check = (Runnable) call("createForegroundPlaybackRecoveryTask", player, 0);
        call("clearPausedResumeIntent", "user-play");
        player.story.state = 0;
        check.run();
        assertEquals(1, player.story.handler.provider.reloadCalls);
        assertNull(player.story.handler.provider.reloadPosition);
        assertEquals(0, player.t);
    }

    @Test public void sameAnchorCannotSharePageCountBetweenUpAndRelatedModes() throws Exception {
        StoryDetail anchor = new StoryDetail("BVsharedAnchor", 7);
        StorySpaceFragment reused = new StorySpaceFragment(1, anchor);
        reused.source.k(new j.Page(317));
        call("captureSpacePageSnapshotIfNeeded", reused, "up-mode");
        reused.y = 4;
        com.bilibili.video.story.helper.y related = new com.bilibili.video.story.helper.y(
            Arrays.asList(new StoryDetail("BVrelated0", 20), new StoryDetail("BVrelated1", 21)));
        reused.related = related;
        call("captureRelatedVideoDataSnapshotIfNeeded", reused);
        reused.source.k(null);
        reused.related = null;
        assertEquals(false, call("restoreSpacePageSnapshotIfNeeded", reused));
        assertEquals(true, call("restoreRelatedVideoDataSnapshotIfNeeded", reused, false));
        assertSame(related, reused.related);
        assertEquals(2, related.b().getVideoNum());
        assertNull(reused.source.f());
        reused.y = 1;
        call("captureSpaceSnapshotAnchor", reused);
        assertEquals(false, call("restoreRelatedVideoDataSnapshotIfNeeded", reused, false));
        assertEquals(false, call("restoreSpacePageSnapshotIfNeeded", reused));
    }

    @Test public void newRelatedSourceCannotInheritThePreviousVideosList() throws Exception {
        StorySpaceFragment reused = new StorySpaceFragment(4, new StoryDetail("BVsourceA", 1));
        com.bilibili.video.story.helper.y first = new com.bilibili.video.story.helper.y(Arrays.asList("A0", "A1"));
        reused.related = first;
        call("captureRelatedVideoDataSnapshotIfNeeded", reused);
        reused.d = new StoryDetail("BVsourceB", 2);
        reused.related = null;
        assertEquals(false, call("restoreRelatedVideoDataSnapshotIfNeeded", reused, true));
        assertNull(reused.related);
        com.bilibili.video.story.helper.y second = new com.bilibili.video.story.helper.y(Arrays.asList("B0", "B1", "B2"));
        reused.related = second;
        call("captureRelatedVideoDataSnapshotIfNeeded", reused);
        reused.related = null;
        assertEquals(true, call("restoreRelatedVideoDataSnapshotIfNeeded", reused, true));
        assertSame(second, reused.related);
        assertEquals(3, reused.related.b().getVideoNum());
    }

    private com.bilibili.video.story.player.StoryPagerPlayer pausedPlayer(int stateCode) {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        player.F = new StorySpaceFragment(1, new StoryDetail("BVpaused", 27));
        player.adapter.current = player.F.d;
        player.story.state = stateCode;
        return player;
    }

    private com.bilibili.video.story.player.StoryPagerPlayer mainTabPlayer() {
        com.bilibili.video.story.player.StoryPagerPlayer player = new com.bilibili.video.story.player.StoryPagerPlayer();
        player.tag = "StoryVideoFragment";
        state.getPlayerHostByInstance().put(System.identityHashCode(player), "com.bilibili.video.story.StoryVideoFragment");
        state.setVisibleOuterTabIndex(0);
        state.setMainFeedStoryPlayer(player);
        state.setActiveStoryPlayer(player);
        for (int i = 0; i < 5; i++) player.adapter.items.add(new StoryDetail("BVmain" + i, i + 1));
        player.index = 3;
        player.story.playing = player.V1(3);
        player.story.position = 7600;
        player.story.state = 5;
        return player;
    }

    @Test public void prefetchAndSwipeAssistAreIndependentAndOptIn() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        assertNull(call("mainRecommendationCheckIndex", 3, 5, 3));
        call("settleStorySwipe", main, 3, main.V1(3), true, false, 100L, false);
        assertEquals(3, main.D1());
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_PREFETCH, true);
        assertEquals(3, call("mainRecommendationCheckIndex", 3, 5, 3));
        call("settleStorySwipe", main, 3, main.V1(3), true, false, 200L, false);
        assertEquals(3, main.D1());
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_PREFETCH, false);
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SWIPE_ASSIST, true);
        assertNull(call("mainRecommendationCheckIndex", 3, 5, 3));
        call("settleStorySwipe", main, 3, main.V1(3), true, false, 300L, false);
        assertEquals(4, main.D1());
        call("settleStorySwipe", main, 4, main.V1(4), true, false, 400L, false);
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SWIPE_ASSIST, false);
        main.h1(Arrays.asList(new StoryDetail("BVnext", 6)));
        call("consumePendingStorySwipe", 600L);
        assertEquals(4, main.D1());
    }

    @Test public void forwardPreloadKeepsEnoughSuccessorsEvenDeepInTheSameFeed() throws Exception {
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_PREFETCH, true);
        // Start at the last card and append three accepted recommendations at a time.
        int index = 249;
        int count = 250;
        for (int i = 0; i < 6; i++) {
            assertEquals(Math.max(index, count - 3), call("mainRecommendationCheckIndex", index, count, index));
            count += 3;
        }
        assertNull(call("mainRecommendationCheckIndex", index, count, index));
        assertEquals(count - 3, call("mainRecommendationCheckIndex", index + 3, count, index));
        assertNull(call("mainRecommendationCheckIndex", index + 3, count, index + 4));
        assertNull(call("mainRecommendationCheckIndex", 0, 0, 0));
    }

    @Test public void failedBatchCanBeRequestedAgainBySwipingAtTheSameTail() throws Exception {
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_PREFETCH, true);
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        main.index = 4;
        java.util.List<Object> requests = new java.util.ArrayList<>();
        java.lang.reflect.Field field = hook.getClass().getDeclaredField("refillMainRecommendations");
        field.setAccessible(true);
        kotlin.jvm.functions.Function1<Object, kotlin.Unit> refill = owner -> {
            requests.add(owner);
            return kotlin.Unit.INSTANCE;
        };
        field.set(hook, refill);
        for (long end : new long[]{2000L, 2300L, 4000L}) {
            call("settleStorySwipe", main, 4, main.V1(4), true, false, end, false);
        }
        assertEquals(Arrays.asList(main, main), requests);
        assertEquals(4, main.D1());
    }

    @Test public void tailSwipeCompletesOnceAfterAppendWhilePreparing() throws Exception {
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SWIPE_ASSIST, true);
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        main.index = 4;
        main.story.state = 2;
        call("settleStorySwipe", main, 4, main.V1(4), true, false, 100L, false);
        call("consumePendingStorySwipe", 110L);
        assertEquals(4, main.D1());
        main.adapter.items.set(4, new StoryDetail("BVmain4", 5));
        main.h1(Arrays.asList(new StoryDetail("BVnext", 6), new StoryDetail("BVmore", 7)));
        call("consumePendingStorySwipe", 350L);
        assertEquals(5, main.D1());
        main.index = 4;
        call("consumePendingStorySwipe", 400L);
        assertEquals(4, main.D1());
    }

    @Test public void staleOrReplacedTailDoesNotTurnThePage() throws Exception {
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SWIPE_ASSIST, true);
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        main.index = 4;
        call("settleStorySwipe", main, 4, main.V1(4), true, false, 100L, false);
        main.h1(Arrays.asList(new StoryDetail("BVnext", 6)));
        call("consumePendingStorySwipe", 1700L);
        assertEquals(4, main.D1());
        main.index = 5;
        call("settleStorySwipe", main, 5, main.V1(5), true, false, 1800L, false);
        main.adapter.items.set(5, new StoryDetail("BVnext", 16));
        main.h1(Arrays.asList(new StoryDetail("BVlast", 7)));
        call("consumePendingStorySwipe", 1900L);
        assertEquals(5, main.D1());
    }

    @Test public void firstSwipeCanFinishAfterTheEmptyPagerReceivesItsRows() throws Exception {
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SWIPE_ASSIST, true);
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        main.adapter.items.clear();
        main.index = 0;
        call("settleStorySwipe", main, 0, null, true, false, 100L, true);
        main.W2(Arrays.asList(new StoryDetail("BVentry", 1), new StoryDetail("BVnext", 2)), null, 0);
        call("consumePendingStorySwipe", 500L);
        assertEquals(1, main.D1());
    }

    @Test public void upRecreationCannotOverwriteTheMainTabsIndependentOriginalChain() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer original = mainTabPlayer();
        java.util.List<StoryDetail> rows = new java.util.ArrayList<>(original.adapter.items);
        assertEquals(true, call("captureRetainedMainTab", original));
        call("markRetainedMainTabAway", original);
        java.util.List<Object> upRows = Arrays.asList(new StoryDetail("BVup0", 101), new StoryDetail("BVup1", 102));
        state.setResumeFeedSnapshot(upRows);
        state.setResumeHandoffHost("com.bilibili.video.story.space.StorySpaceFragment");
        state.setResumeHandoffIndex(1);
        state.setResumeHandoffId("BVup1/102");
        com.bilibili.video.story.player.StoryPagerPlayer recreated = mainTabPlayer();
        recreated.adapter.items.clear();
        recreated.adapter.items.add(new StoryDetail("BVnewRecommendation", 900));
        recreated.index = 0;
        recreated.story.playing = (StoryDetail) upRows.get(1);
        assertEquals(true, call("beginRetainedMainReturn", recreated));
        assertEquals(rows, recreated.adapter.items);
        assertSame(rows.get(3), recreated.V1(3));
        assertEquals(3, recreated.D1());
        assertTrue(recreated.filterBypassObserved);
        assertSame(upRows, state.getResumeFeedSnapshot());
        assertEquals("com.bilibili.video.story.space.StorySpaceFragment", state.getResumeHandoffHost());
        assertEquals("BVmain3/4", state.getPausedResumeIdentity());
        assertEquals(7600L, state.getPausedResumePositionMs());
        assertFalse(state.isRestoringFeedFor(recreated));
    }

    @Test public void hiddenMainRejectsReorderedOrNewBatchesButAllowsAppendOfTheSameChain() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        java.util.List<StoryDetail> rows = new java.util.ArrayList<>(main.adapter.items);
        assertEquals(false, call("shouldBlockRetainedMainReplace", main, rows));
        java.util.Collections.swap(rows, 0, 1);
        assertEquals(true, call("shouldBlockRetainedMainReplace", main, rows));
        rows = new java.util.ArrayList<>(main.adapter.items);
        rows.add(new StoryDetail("BVappend", 99));
        assertEquals(false, call("shouldBlockRetainedMainReplace", main, rows));
        assertEquals(3, call("retainedMainReplacementIndex", main, rows, 0));
        assertEquals(true, call("shouldBlockRetainedMainReplace", main, Arrays.asList(new StoryDetail("BVnew", 100))));
        com.bilibili.video.story.player.StoryPagerPlayer up = pausedPlayer(4);
        assertEquals(false, call("shouldBlockRetainedMainReplace", up, Arrays.asList(new StoryDetail("BVup", 200))));
    }

    @Test public void healthyMainReturnDoesNotRebuildOrReplaceItsExistingList() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        assertEquals(true, call("beginRetainedMainReturn", main));
        assertEquals(0, main.replaceCalls);
        assertEquals(3, main.D1());
        assertEquals(false, call("restoreRetainedMainTabIfNeeded", main));
        assertEquals(0, main.replaceCalls);
    }

    @Test public void lateMainResetRecoversTheOriginalIndexEvenWhenTheRowsAreStillPresent() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        call("beginRetainedMainReturn", main);
        main.index = 0;
        assertEquals(true, call("restoreRetainedMainTabIfNeeded", main));
        assertEquals(3, main.D1());
        assertEquals(0, main.replaceCalls);
        assertEquals(3, call("resolveStalePagerCatchUpIndex", main, 0));
    }

    @Test public void userSwipeRetainsRowProtectionAndUsesTheNewSelectionForRecovery() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        call("beginRetainedMainReturn", main);
        call("releaseForegroundResumeForUserDrag", main);
        main.index = 2;
        call("noteRetainedMainSelection", main, 2);
        assertEquals(-1, call("retainedMainReturnIndex", main));
        assertEquals(true, call("shouldBlockRetainedMainReplace", main, Arrays.asList(new StoryDetail("BVlate", 99))));
        main.adapter.items.clear();
        main.index = 0;
        assertEquals(true, call("restoreRetainedMainTabIfNeeded", main));
        assertEquals(2, main.D1());
        assertEquals("BVmain2", main.V1(2).getBvid());
    }

    @Test public void draggingAfterMainBackgroundRestoreKeepsTheOriginalNextAndPreviousRows() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        java.util.List<Object> original = new java.util.ArrayList<>(main.adapter.items);
        state.setResumeFeedSnapshot(original);
        state.setResumeHandoffHost("com.bilibili.video.story.StoryVideoFragment");
        state.setResumeHandoffIndex(3);
        state.setPostResumeFeedGuardUntilMs(System.currentTimeMillis() + 12000L);
        call("releaseForegroundResumeForUserDrag", main);
        assertEquals(-1, call("retainedMainReturnIndex", main));
        assertEquals(true, call("shouldBlockRetainedMainReplace", main,
            Arrays.asList(new StoryDetail("BVfresh", 99))));
        main.index = 2;
        call("noteRetainedMainSelection", main, 2);
        main.adapter.items.clear();
        main.index = 0;
        assertEquals(true, call("restoreRetainedMainTabIfNeeded", main));
        assertEquals(original, main.adapter.items);
        assertEquals(2, main.index);
    }

    @Test public void rowProtectionAfterBackgroundAdvanceUsesTheVisibleIndexAndRequiresTheMainResume() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        state.setResumeFeedSnapshot(new java.util.ArrayList<Object>(main.adapter.items));
        state.setResumeHandoffIndex(3);
        state.setPostResumeFeedGuardUntilMs(System.currentTimeMillis() + 12000L);
        state.setResumeHandoffHost("com.bilibili.video.story.space.StorySpaceFragment");
        call("retainMainRowsForForegroundNavigation", main);
        assertEquals(false, call("shouldBlockRetainedMainReplace", main, Arrays.asList(new StoryDetail("BVfresh", 99))));
        state.setResumeHandoffHost("com.bilibili.video.story.StoryVideoFragment");
        main.index = 4;
        call("retainMainRowsForForegroundNavigation", main);
        assertEquals(-1, call("retainedMainReturnIndex", main));
        assertEquals(4, call("retainedMainReplacementIndex", main, main.adapter.items, 0));
    }

    @Test public void programmaticNextDoesNotRewindToTheReturningMainAnchor() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        call("beginRetainedMainReturn", main);
        call("prepareRetainedMainSelection", main, 4);
        main.index = 4;
        assertEquals(-1, call("retainedMainReturnIndex", main));
        assertEquals(false, call("restoreRetainedMainTabIfNeeded", main));
        assertEquals(4, main.D1());
    }

    @Test public void latePageResetIsBlockedUntilRealNavigationReleasesTheMainAnchor() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        call("beginRetainedMainReturn", main);
        call("prepareRetainedMainSelection", main, 1);
        assertEquals(true, call("shouldBlockRetainedMainPageChange", main, 1));
        assertEquals(true, call("shouldBlockRetainedMainPageChange", main, 0));
        assertEquals(false, call("shouldBlockRetainedMainPageChange", main, 3));
        call("releaseForegroundResumeForUserDrag", main);
        assertEquals(false, call("shouldBlockRetainedMainPageChange", main, 0));
    }

    @Test public void explicitRefreshOrNewStoryActivityCanDiscardTheOldMainChain() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        call("clearRetainedMainTab", "user-main-refresh");
        assertEquals(false, call("shouldBlockRetainedMainReplace", main, Arrays.asList(new StoryDetail("BVfresh", 99))));
        assertEquals(false, call("beginRetainedMainReturn", main));
    }

    @Test public void upNavigationAndBackgroundSnapshotsCannotReleaseTheSavedMainTab() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer main = mainTabPlayer();
        call("captureRetainedMainTab", main);
        call("markRetainedMainTabAway", main);
        com.bilibili.video.story.player.StoryPagerPlayer up = pausedPlayer(4);
        state.setVisibleOuterTabIndex(1);
        assertEquals(false, call("captureRetainedMainTab", up));
        call("releaseForegroundResumeForUserDrag", up);
        state.setVisibleOuterTabIndex(0);
        assertEquals(true, call("beginRetainedMainReturn", main));
        assertEquals(3, call("retainedMainReturnIndex", main));
    }

    @Test public void capturesPauseBeforeLifecycleAndKeepsItForSameClip() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        call("capturePausedResumeIntent", player);
        assertEquals(true, call("shouldRetainPausedResume", player));
        assertEquals("BVpaused/27", state.getPausedResumeIdentity());
        player.story.state = 4; // A synchronous rebind tried to resume the core.
        call("pauseRetainedResumeIfReady", player.story);
        assertEquals(5, player.story.state);
        player.adapter.current = new StoryDetail("BVnext", 28);
        assertEquals(false, call("shouldRetainPausedResume", player));
    }

    @Test public void playingBeforeScreenOffDoesNotBecomeAPauseIntent() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        call("capturePausedResumeIntent", player);
        assertNull(state.getPausedResumeIdentity());
        assertEquals(false, call("shouldRetainPausedResume", player));
        assertEquals(4, player.story.state);
    }

    @Test public void preparedCallbackCanPreservePauseAndExplicitPlayCanClearIt() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        call("capturePausedResumeIntent", player);
        player.story.state = 3;
        call("setPausedPrepareFlag", player.story, true);
        assertTrue(player.story.p0);
        call("pauseRetainedResumeIfReady", player.story);
        assertEquals(5, player.story.state);
        call("clearPausedResumeIntent", "explicit-play");
        assertFalse(player.story.p0);
        assertEquals(false, call("shouldRetainPausedResume", player));
    }

    @Test public void activePagerWithEmptyListCannotReportSurfaceRestored() throws Exception {
        assertEquals(false, call("rebindOfficialSurfaceAtD1",
            new com.bilibili.video.story.player.StoryPagerPlayer(), "test-empty"));
    }

    @Test public void detachedCardIsNotEvidenceOfBoundSurface() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        player.adapter.current = new StoryDetail("BVcurrent", 9);
        player.adapter.i = player.adapter.current;
        assertEquals(false, call("officialAdapterPlayingMarkerBlocksX2AtD1", player));
        player.adapter.h = player.adapter.current;
        assertEquals(true, call("officialAdapterPlayingMarkerBlocksX2AtD1", player));
    }

    @Test public void pageTotalCannotLeakIntoAnotherUpOrFragment() throws Exception {
        StorySpaceFragment first = new StorySpaceFragment(1, new StoryDetail("BVfirst", 1));
        first.source.k(new j.Page(317));
        call("captureSpacePageSnapshotIfNeeded", first, "test");
        StorySpaceFragment other = new StorySpaceFragment(1, new StoryDetail("BVother", 2));
        assertEquals(false, call("restoreSpacePageSnapshotIfNeeded", other));
        assertNull(other.source.f());
        first.source.k(null);
        assertEquals(true, call("restoreSpacePageSnapshotIfNeeded", first));
        assertEquals(317, first.source.f().getTotal());
        first.d = other.d;
        first.source.k(null);
        assertEquals(false, call("restoreSpacePageSnapshotIfNeeded", first));
        assertNull(first.source.f());
    }

    @Test public void spaceAdapterInheritsPlaybackMarkerAndDetachMethod() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        player.adapter = new com.bilibili.video.story.space.StorySpaceVideoAdapter();
        player.adapter.current = new StoryDetail("BVspace", 10);
        player.adapter.h = player.adapter.current;
        assertEquals(true, call("officialAdapterPlayingMarkerBlocksX2AtD1", player));
        call("clearOfficialAdapterPlayingMarkerIfNeeded", player);
        assertNull(player.adapter.h);
        assertSame(player.adapter.current, player.adapter.i);
        assertEquals(false, call("officialAdapterPlayingMarkerBlocksX2AtD1", player));
    }

    @Test public void repairsRelatedZeroCountWithVoidSetter() throws Exception {
        com.bilibili.video.story.helper.y data =
            new com.bilibili.video.story.helper.y(Arrays.asList("one", "two", "three"));
        assertEquals(true, call("fixRelatedVideoMetaCount", data));
        assertEquals(3, data.b().getVideoNum());
        assertEquals(false, call("fixRelatedVideoMetaCount", data));
    }

    @Test public void rebuildsMissingNavigationContextBeforeFeedRecovery() throws Exception {
        StoryDetail anchor = new StoryDetail("BVpaused", 7);
        StorySpaceFragment original = new StorySpaceFragment(4, anchor);
        call("captureSpaceSnapshotAnchor", original);
        state.setSpaceSnapshotShareData(original);
        state.setResumeHandoffHost("com.bilibili.video.story.space.StorySpaceFragment");
        state.setAppBackgroundResumeHandoffEligible(true);
        StorySpaceFragment recreated = new StorySpaceFragment(1, null);
        call("restoreSpaceSessionContextIfNeeded", recreated);
        assertSame(anchor, recreated.d);
        assertEquals(4, recreated.y);
        assertEquals(true, call("ownsSpaceSnapshot", recreated));
    }

    @Test public void restoringUpAndRelatedDoesNotReplayTheirEntryDialogRequests() throws Exception {
        for (int type : new int[] {1, 4}) {
            StoryDetail anchor = new StoryDetail("BVentry" + type, type);
            com.bilibili.video.story.StoryShareData saved = new com.bilibili.video.story.StoryShareData(
                type, anchor, type == 1
                    ? com.bilibili.video.story.ShowDialogType.ShowCollectionDialogOnStart
                    : com.bilibili.video.story.ShowDialogType.ShowIntroDialogOnStart);
            state.setSpaceSnapshotShareData(saved);
            state.setResumeHandoffHost("com.bilibili.video.story.space.StorySpaceFragment");
            state.setAppBackgroundResumeHandoffEligible(true);
            StorySpaceFragment recreated = new StorySpaceFragment(0, null);
            call("restoreSpaceSessionContextIfNeeded", recreated);
            assertSame(anchor, recreated.d);
            assertEquals(type, recreated.y);
            assertSame(com.bilibili.video.story.ShowDialogType.None, recreated.dialog);
        }
    }

    @Test public void ordinarySpaceEntryKeepsItsRequestedPanel() throws Exception {
        com.bilibili.video.story.StoryShareData saved = new com.bilibili.video.story.StoryShareData(
            1, new StoryDetail("BVentry", 1), com.bilibili.video.story.ShowDialogType.ShowCollectionDialogOnStart);
        state.setSpaceSnapshotShareData(saved);
        state.setResumeHandoffHost("com.bilibili.video.story.space.StorySpaceFragment");
        StorySpaceFragment fresh = new StorySpaceFragment(0, null);
        call("restoreSpaceSessionContextIfNeeded", fresh);
        assertNull(fresh.d);
        assertSame(com.bilibili.video.story.ShowDialogType.ShowCollectionDialogOnStart, saved.getStorySpaceShowDialog());
    }

    @Test public void existingSpaceContextDoesNotChangeAnOpenPanel() throws Exception {
        StoryDetail anchor = new StoryDetail("BVexisting", 1);
        com.bilibili.video.story.StoryShareData saved = new com.bilibili.video.story.StoryShareData(
            1, anchor, com.bilibili.video.story.ShowDialogType.ShowCollectionDialogOnStart);
        state.setSpaceSnapshotShareData(saved);
        state.setResumeHandoffHost("com.bilibili.video.story.space.StorySpaceFragment");
        state.setAppBackgroundResumeHandoffEligible(true);
        StorySpaceFragment existing = new StorySpaceFragment(1, anchor);
        existing.dialog = com.bilibili.video.story.ShowDialogType.ShowCollectionDialogOnStart;
        call("restoreSpaceSessionContextIfNeeded", existing);
        assertSame(com.bilibili.video.story.ShowDialogType.ShowCollectionDialogOnStart, existing.dialog);
        assertSame(existing.dialog, saved.getStorySpaceShowDialog());
    }

    @Test public void pendingSurfaceBindKeepsHandoffAndCancellationInvalidatesRetries() {
        state.setAppBackgroundResumeHandoffEligible(true);
        state.setPendingPostW2SurfaceRebind(true);
        state.finishAppBackgroundResumeSession();
        assertTrue(state.getAppBackgroundResumeHandoffEligible());
        int generation = state.getSurfaceRebindGeneration();
        state.cancelPendingSurfaceRebind("test-navigation");
        assertFalse(state.getPendingPostW2SurfaceRebind());
        assertEquals(generation + 1, state.getSurfaceRebindGeneration());
    }

    @Test public void restoresMissingTailEvenWhenCurrentVideoStillExists() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        player.F = new StorySpaceFragment(1, new StoryDetail("BVanchor", 1));
        java.util.List<Object> saved = new java.util.ArrayList<>();
        for (int i = 0; i < 16; i++) saved.add(new StoryDetail("BV" + i, i + 1));
        for (int i = 0; i < 7; i++) player.adapter.items.add((StoryDetail) saved.get(i));
        player.index = 6;
        state.setResumeFeedSnapshot(saved);
        state.setResumeHandoffCount(16);
        state.setResumeHandoffId("unknown/7");
        state.setResumeHandoffHost(player.F.getClass().getName());
        assertEquals(true, call("restoreResumeFeedSnapshotIfNeeded", player));
        assertEquals(16, player.N1());
        assertEquals(6, player.D1());
        assertNotNull(player.V1(7));
    }

    @Test public void draggingPreviousReleasesSavedIndexAndAllowsOfficialPlayback() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        player.F = new StorySpaceFragment(1, new StoryDetail("BVanchor", 1));
        player.adapter.current = player.F.d;
        state.setAppBackgroundResumeHandoffEligible(true);
        state.setPendingPostW2SurfaceRebind(true);
        state.setResumeHandoffIndex(6);
        state.setResumeHandoffHost(player.F.getClass().getName());
        state.setPostResumeFeedGuardUntilMs(System.currentTimeMillis() + 12000);
        assertEquals(true, call("releaseForegroundResumeForUserDrag", player));
        assertFalse(state.getAppBackgroundResumeHandoffEligible());
        assertFalse(state.getPendingPostW2SurfaceRebind());
        assertEquals(-1, state.getResumeHandoffIndex());
        assertEquals(false, call("shouldBlockOfficialX2ForBgResume", player));
        assertEquals(true, call("alignBeforePostResumeX2IfNeeded", player, "test-user-swipe"));
    }

    @Test public void mainFeedSnapshotKeepsTheAdmittedCurrentCardWithoutReapplyingFilters() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        state.getPlayerHostByInstance().put(System.identityHashCode(player),
            "com.bilibili.video.story.StoryVideoFragment");
        for (int i = 0; i < 4; i++) player.adapter.items.add(new StoryDetail("BVrow" + i, i + 1));
        Object snapshot = call("captureResumeFeedSnapshot", player);
        assertEquals(4, ((java.util.List<?>) snapshot).size());
        assertSame(player.adapter.items.get(0), ((java.util.List<?>) snapshot).get(0));
    }

    @Test public void mainFeedRestoresTheExactOriginalOrderCurrentIndexAndMetadataObjects() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player =
            new com.bilibili.video.story.player.StoryPagerPlayer();
        state.getPlayerHostByInstance().put(System.identityHashCode(player),
            "com.bilibili.video.story.StoryVideoFragment");
        java.util.List<Object> original = new java.util.ArrayList<>();
        for (int i = 0; i < 4; i++) original.add(new StoryDetail("BVoriginal" + i, i + 1));
        state.setResumeFeedSnapshot(original);
        state.setResumeHandoffHost("com.bilibili.video.story.StoryVideoFragment");
        state.setResumeHandoffId("unknown/3");
        state.setResumeHandoffIndex(2);
        state.setResumeHandoffCount(4);
        assertEquals(true, call("restoreResumeFeedSnapshotIfNeeded", player));
        assertEquals(original, player.adapter.items);
        assertEquals(2, player.D1());
        assertSame(original.get(2), player.V1(2));
        assertTrue(player.filterBypassObserved);
        assertFalse(state.isRestoringFeedFor(player));
        assertFalse(state.isRestoringFeedFor(new Object()));
    }

    @Test public void newPauseUsesCurrentEngineInsteadOfPreviousResumeAnchor() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.adapter.current = null;
        for (int i = 0; i < 4; i++) player.adapter.items.add(new StoryDetail("BVoriginal" + i, i + 1));
        player.index = 3;
        player.story.playing = player.V1(3);
        state.setResumeHandoffId("BVoriginal0/1");
        state.setResumeHandoffIndex(0);
        call("capturePausedResumeIntent", player);
        call("captureResumeHandoffIfNeeded", player, 3);
        assertEquals("BVoriginal3/4", state.getResumeHandoffId());
        assertEquals(state.getPausedResumeIdentity(), state.getResumeHandoffId());
        assertEquals(3, state.getResumeHandoffIndex());
        player.adapter.items.clear();
        assertEquals(true, call("restoreResumeFeedSnapshotIfNeeded", player));
        assertEquals(3, player.D1());
        assertEquals(true, call("shouldRetainPausedResume", player));
    }

    @Test public void newPauseAfterBackwardSwipeIgnoresStaleSessionIndices() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.adapter.current = null;
        for (int i = 0; i < 4; i++) player.adapter.items.add(new StoryDetail("BVoriginal" + i, i + 1));
        player.index = 1;
        player.story.playing = player.V1(1);
        state.setResumeHandoffId("BVoriginal3/4");
        state.setResumeHandoffIndex(3);
        state.setTrackedIndex(3);
        state.setLiveEngineIndex(3);
        state.setBackgroundEngineIndex(3);
        state.setPlayingStoryKey("BVoriginal3/4");
        call("captureResumeHandoffIfNeeded", player, 1);
        assertEquals("BVoriginal1/2", state.getResumeHandoffId());
        assertEquals(1, state.getResumeHandoffIndex());
    }

    @Test public void restoredAdapterRepublishesTheExactFeedToAnEmptyCoreWithoutAutoplay() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.adapter.current = null;
        for (int i = 0; i < 4; i++) player.adapter.items.add(new StoryDetail("BVoriginal" + i, i + 1));
        player.index = 2;
        call("capturePausedResumeIntent", player);
        assertEquals(true, call("ensureOfficialPlayableFeed", player, "test-empty-core"));
        assertEquals(player.adapter.items, player.story.handler.provider.feeds.get(player.tag));
        assertSame(player.V1(2), player.story.j(player.tag, 2));
        assertEquals(2, player.D1());
        assertEquals(5, player.getState());
        assertEquals(true, call("shouldRetainPausedResume", player));
        assertEquals(1, player.story.publishCalls);
    }

    @Test public void coreThatWasNotReadyDuringRestoreCanReceiveTheSavedFeedLater() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.story.G = false;
        assertEquals(false, call("ensureOfficialPlayableFeed", player, "test-before-ready"));
        assertEquals(0, player.story.publishCalls);
        player.story.G = true;
        assertEquals(true, call("ensureOfficialPlayableFeed", player, "test-after-ready"));
        assertSame(player.adapter.current, player.story.j(player.tag, 0));
    }

    @Test public void healthyCoreFeedIsNotResetAndAReleasedProviderCannotReportRecovery() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.story.R(player.tag, Arrays.asList(player.adapter.current));
        player.story.t(player.tag, true);
        assertEquals(true, call("ensureOfficialPlayableFeed", player, "test-healthy"));
        assertEquals(1, player.story.publishCalls);
        player.story.handler.provider.h = false;
        assertEquals(false, call("ensureOfficialPlayableFeed", player, "test-released"));
        assertEquals(1, player.story.publishCalls);
    }

    @Test public void returningFromSpaceActivatesTheOriginalMainBucketWithoutChangingEitherList() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.tag = "StoryVideoFragment";
        state.setVisibleOuterTabIndex(0);
        state.getPlayerHostByInstance().put(System.identityHashCode(player),
            "com.bilibili.video.story.StoryVideoFragment");
        player.F = null;
        StoryDetail space = new StoryDetail("BVspace", 77);
        player.story.R("StorySpaceFragment", Arrays.asList(space));
        player.story.R(player.tag, Arrays.asList(player.adapter.current));
        player.story.t("StorySpaceFragment", true);
        assertEquals(true, call("ensureOfficialPlayableFeed", player, "test-main-return"));
        assertEquals(player.tag, player.story.handler.provider.active);
        assertSame(space, player.story.j("StorySpaceFragment", 0));
        assertSame(player.adapter.current, player.story.j(player.tag, 0));
        assertEquals(2, player.story.publishCalls);
    }

    @Test public void ordinaryBindsInspectOnlyTheSelectedSlotAndRepairItWhenNeeded() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        StoryDetail first = new StoryDetail("BVfirst", 10);
        StoryDetail second = new StoryDetail("BVsecond", 20);
        player.adapter.items.addAll(Arrays.asList(first, second));
        player.story.R(player.tag, Arrays.asList(first, new StoryDetail("BVsecond", 30)));
        player.story.t(player.tag, true);
        assertEquals(true, call("ensureOfficialPlayableFeed", player, "official-x2"));
        assertEquals(0, player.feedConversions);
        player.index = 1;
        assertEquals(true, call("ensureOfficialPlayableFeed", player, "official-x2"));
        assertEquals(1, player.feedConversions);
        assertSame(second, player.story.j(player.tag, 1));
    }

    @Test public void onlyTheVisibleCompletedItemInvokesTheNativeAutoScrollOnce() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = mainTabPlayer();
        Method scroll = player.getClass().getDeclaredMethod("j1");
        scroll.setAccessible(true);
        java.lang.reflect.Field method = hook.getClass().getDeclaredField("nativeForegroundAutoScroll");
        method.setAccessible(true);
        method.set(hook, scroll);
        java.lang.reflect.Field owner = hook.getClass().getDeclaredField("foregroundNonLoopStory");
        owner.setAccessible(true);
        owner.set(hook, player.story);
        player.story.state = 6;
        call("advanceCompletedForegroundStory", player.story);
        assertEquals(0, player.autoScrollCalls);
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SMOOTH_COMPLETION, true);
        player.story.state = 4;
        call("advanceCompletedForegroundStory", player.story);
        player.story.state = 6;
        player.playMode = 0;
        call("advanceCompletedForegroundStory", player.story);
        player.playMode = 1;
        player.R = 1;
        call("advanceCompletedForegroundStory", player.story);
        assertEquals(0, player.autoScrollCalls);
        player.R = 0;
        call("advanceCompletedForegroundStory", player.story);
        call("advanceCompletedForegroundStory", player.story);
        assertEquals(1, player.autoScrollCalls);
        assertEquals(4, player.index);
    }

    @Test public void completionWaitsOnTheLastFrameUntilTheNextRowArrives() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = mainTabPlayer();
        StoryDetail next = player.adapter.items.remove(4);
        enableForegroundCompletion(player);
        assertSame(player, call("foregroundAutoScrollPager", player.story));
        player.story.state = 6;

        call("advanceCompletedForegroundStory", player.story);
        assertEquals(3, player.index);
        assertEquals(0, player.autoScrollCalls);

        player.adapter.items.add(next);
        call("retryForegroundCompletion", player);
        call("retryForegroundCompletion", player);
        assertEquals(4, player.index);
        assertEquals(1, player.autoScrollCalls);
    }

    @Test public void manualPageChangeCancelsCompletionBeforeDelayedRowsArrive() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = mainTabPlayer();
        StoryDetail next = player.adapter.items.remove(4);
        enableForegroundCompletion(player);
        player.story.state = 6;
        call("advanceCompletedForegroundStory", player.story);

        player.index = 2;
        player.adapter.items.add(next);
        call("retryForegroundCompletion", player);
        assertEquals(2, player.index);
        player.index = 3;
        call("retryForegroundCompletion", player);
        assertEquals(0, player.autoScrollCalls);
    }

    private void enableForegroundCompletion(com.bilibili.video.story.player.StoryPagerPlayer player)
        throws Exception {
        Method scroll = player.getClass().getDeclaredMethod("j1");
        scroll.setAccessible(true);
        java.lang.reflect.Field method = hook.getClass().getDeclaredField("nativeForegroundAutoScroll");
        method.setAccessible(true);
        method.set(hook, scroll);
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_SMOOTH_COMPLETION, true);
    }

    @Test public void unpreparedCoreReloadsOnlyTheCurrentResourceAndRetainsSavedPausePosition() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.story.position = 23000;
        call("capturePausedResumeIntent", player);
        assertEquals(23000L, state.getPausedResumePositionMs());
        StoryDetail original = player.adapter.current;
        player.story.state = 0; // Recreated director has rows but no native media source.
        assertEquals(true, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(1, player.story.handler.provider.reloadCalls);
        assertEquals(Long.valueOf(23000), player.story.handler.provider.reloadPosition);
        assertEquals(23000, player.t);
        assertSame(original, player.adapter.current);
        assertEquals(0, player.D1());
        assertEquals(true, call("shouldRetainPausedResume", player));
    }

    @Test public void healthyPausedAndPlayingCoresAreNotReloaded() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        player.story.state = 4;
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        player.story.state = 2; // An ordinary in-flight resolve must finish without a forced reload.
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(0, player.story.handler.provider.reloadCalls);
    }

    @Test public void officialDirectorRecoveryDoesNotAlsoForceAnotherResolve() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.story.position = 23000;
        call("capturePausedResumeIntent", player);
        player.story.state = 0;
        player.story.stateAfterDirector = 5;
        assertEquals(true, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(5, player.story.state);
        assertEquals(23000, player.t);
        assertEquals(0, player.story.handler.provider.reloadCalls);
        assertEquals(true, call("shouldRetainPausedResume", player));
    }

    @Test public void normalRebindAlsoSeedsTheSavedPausePositionAndCannotSeedAnotherClip() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.story.position = 7800;
        call("capturePausedResumeIntent", player);
        assertEquals(true, call("applyPausedResumePositionIfNeeded", player));
        assertEquals(7800, player.t);
        player.t = 0;
        player.adapter.current = new StoryDetail("BVdifferent", 999);
        assertEquals(false, call("applyPausedResumePositionIfNeeded", player));
        assertEquals(0, player.t);
    }

    @Test public void forwardSwipeMetadataCannotFollowThePreviousEngineItem() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.adapter.items.addAll(Arrays.asList(new StoryDetail("BVold", 1), new StoryDetail("BVnew", 2)));
        player.index = 1;
        player.story.playing = player.V1(0);
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-forward-swipe");
        assertEquals(1, player.metadata.index);
    }

    @Test public void backwardSwipeMetadataCannotFollowTheOldLaterEngineItem() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.adapter.items.addAll(Arrays.asList(new StoryDetail("BVprevious", 1), new StoryDetail("BVnext", 2)));
        player.index = 0;
        player.story.playing = player.V1(1);
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-backward-swipe");
        assertEquals(0, player.metadata.index);
    }

    @Test public void scrollingOrHiddenPagerCannotPublishMetadata() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.R = 2;
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-settling");
        assertEquals(0, player.metadata.calls);
        player.R = 0;
        state.setVisibleOuterTabIndex(0);
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-hidden");
        assertEquals(0, player.metadata.calls);
        state.setVisibleOuterTabIndex(1);
        state.setActivityPaused(true);
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-background");
        assertEquals(0, player.metadata.calls);
    }

    @Test public void selectedHolderCanReplaceOldMetadataWithoutChangingPlaybackOrFeed() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.adapter.items.addAll(Arrays.asList(new StoryDetail("BVold", 1), new StoryDetail("BVnew", 2)));
        player.index = 1;
        player.story.playing = player.V1(1);
        player.story.position = 8000;
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.adapter.holder.controller.data = player.V1(0);
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-reused-holder");
        assertSame(player.V1(1), player.adapter.holder.controller.data);
        assertEquals(1, player.adapter.holder.dataChanges);
        assertEquals(1, player.metadata.index);
        assertEquals(1, player.D1());
        assertEquals(2, player.N1());
        assertEquals(8000, player.story.position);
        assertEquals(0, player.story.publishCalls);
        call("refreshForegroundStoryMetadataIfNeeded", player, "test-already-bound");
        assertEquals(1, player.adapter.holder.dataChanges);
    }

    @Test public void normalPageCallbackDoesNotRepeatOfficialReportsWhenHolderNeedsRepair() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.s = 0;
        player.metadata.a(0);
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.adapter.holder.controller.data = new StoryDetail("BVold", 1);
        call("refreshForegroundStoryMetadataIfNeeded", player, "pager-idle");
        assertEquals(1, player.metadata.calls);
        assertSame(player.V1(0), player.adapter.holder.controller.data);
        assertEquals(1, player.adapter.holder.dataChanges);
    }

    @Test public void nativeSessionMetadataRefreshWaitsForTheSelectedMediaToBecomeReady() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        state.setActiveStoryPlayer(player);
        player.story.playing = new StoryDetail("BVold", 1);
        player.story.handler.hasCurrentMedia = true;
        assertEquals(false, call("refreshOfficialMediaSessionMetadata", player));
        player.story.playing = player.V1(0);
        player.story.state = 2;
        assertEquals(false, call("refreshOfficialMediaSessionMetadata", player));
        player.story.state = 5;
        assertEquals(true, call("refreshOfficialMediaSessionMetadata", player));
        assertEquals(1, player.story.sessionClient.service.refreshCalls);
        assertEquals(5, player.story.state);
        state.setActivityPaused(true);
        assertEquals(false, call("refreshOfficialMediaSessionMetadata", player));
        assertEquals(1, player.story.sessionClient.service.refreshCalls);
    }

    @Test public void confirmedBackwardPageReplacesStaleHighTrackingIndices() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.adapter.items.addAll(Arrays.asList(new StoryDetail("BVprevious", 1), new StoryDetail("BVnext", 2)));
        player.index = 0;
        player.story.playing = player.V1(0);
        state.setTrackedIndex(3);
        state.setLiveEngineIndex(3);
        call("refreshForegroundStoryMetadataIfNeeded", player, "pager-idle");
        assertEquals(0, state.getTrackedIndex());
        assertEquals(0, state.getLiveEngineIndex());
        assertEquals("BVprevious/1", state.getPlayingStoryKey());
    }

    @Test public void retainedPauseCannotCatchUpToAnOlderHighIndexOrANewCoreDefault() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        for (int i = 0; i < 4; i++) player.adapter.items.add(new StoryDetail("BVrow" + i, i + 1));
        player.index = 1;
        player.story.playing = player.V1(1);
        player.story.position = 13931;
        call("capturePausedResumeIntent", player);
        state.setResumeHandoffId("BVrow1/2");
        state.setResumeHandoffIndex(1);
        state.setResumeFeedSnapshot(new java.util.ArrayList<Object>(player.adapter.items));
        state.setTrackedIndex(3);
        state.setLiveEngineIndex(3);
        player.story.playing = player.V1(3);
        assertEquals(1, call("resolvePausedResumeTargetIndex", player));
        assertEquals(-1, call("resolveStalePagerCatchUpIndex", player, 1));
        state.setAppBackgroundResumeHandoffEligible(true);
        assertEquals(false, call("shouldBlockOfficialX2ForBgResume", player));
        call("seedNativeStartFromEngineIfNeeded", player);
        assertEquals(13931, player.t);
        player.adapter.items.clear();
        player.adapter.current = null;
        assertEquals(1, call("resolvePausedResumeTargetIndex", player));
        assertEquals(1, call("resolveStalePagerCatchUpIndex", player, 0));
        state.setBackgroundEngineMoved(true);
        assertEquals(-1, call("resolvePausedResumeTargetIndex", player));
    }

    @Test public void delayedMetadataCallbackCannotSurviveSwipeReplacementOrNewOwner() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        state.setActiveStoryPlayer(player);
        String id = "BVpaused/27";
        assertEquals(true, call("isForegroundMetadataTargetCurrent", player, 0, id, 0));
        player.adapter.current = new StoryDetail("BVreranked", 28);
        assertEquals(false, call("isForegroundMetadataTargetCurrent", player, 0, id, 0));
        player.adapter.current = new StoryDetail("BVpaused", 27);
        player.index = 1;
        assertEquals(false, call("isForegroundMetadataTargetCurrent", player, 0, id, 0));
        player.index = 0;
        state.setForegroundMetadataHealGeneration(1);
        assertEquals(false, call("isForegroundMetadataTargetCurrent", player, 0, id, 0));
        assertEquals(true, call("isForegroundMetadataTargetCurrent", player, 0, id, 1));
        state.setUpSpaceStoryPlayer(new com.bilibili.video.story.player.StoryPagerPlayer());
        assertEquals(false, call("isForegroundMetadataTargetCurrent", player, 0, id, 1));
    }

    @Test public void settledPlaybackMismatchRebindsOnlyTheSelectedOriginalCard() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        state.setActiveStoryPlayer(player);
        player.adapter.items.addAll(Arrays.asList(new StoryDetail("BVold", 1), new StoryDetail("BVnew", 2)));
        player.index = 1;
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.adapter.holder.controller.data = player.V1(1);
        player.story.playing = player.V1(0);
        player.story.handler.hasCurrentMedia = true;
        assertEquals(true, call("repairSettledForegroundPlaybackIfNeeded", player));
        assertSame(player.V1(1), player.story.playing);
        assertEquals(1, player.D1());
        assertEquals(2, player.N1());
        assertEquals(1, player.playCalls);
        assertEquals(false, call("repairSettledForegroundPlaybackIfNeeded", player));
        assertEquals(1, player.playCalls);
    }

    @Test public void settlingResolvingOrBackgroundHandoffCannotForceAPlaybackRebind() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        state.setActiveStoryPlayer(player);
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.story.playing = new StoryDetail("BVold", 1);
        player.story.handler.hasCurrentMedia = true;
        player.R = 2;
        assertEquals(false, call("repairSettledForegroundPlaybackIfNeeded", player));
        player.R = 0;
        player.story.handler.hasCurrentMedia = false;
        assertEquals(false, call("repairSettledForegroundPlaybackIfNeeded", player));
        player.story.handler.hasCurrentMedia = true;
        state.setAppBackgroundResumeHandoffEligible(true);
        assertEquals(false, call("repairSettledForegroundPlaybackIfNeeded", player));
        state.setAppBackgroundResumeHandoffEligible(false);
        state.setActivityPaused(true);
        assertEquals(false, call("repairSettledForegroundPlaybackIfNeeded", player));
        assertEquals(0, player.playCalls);
    }

    @Test public void nativeSeekGuardRetainsPausePositionWhenTheOldCoreIsGone() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.story.position = 126212;
        call("capturePausedResumeIntent", player);
        player.story.state = 0;
        player.story.position = 0;
        player.t = 0;
        call("guardNativeStartPositionForPagerItem", player);
        assertEquals(126212, player.t);
    }

    @Test public void restoredFeedHidesOnlyItsOwnStaleEmptyPlaceholder() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        assertEquals(true, call("hideStaleEmptyFeedPlaceholder", player));
        assertEquals(8, player.F.view.empty.visibility);
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        player.F.view.empty.visibility = 0;
        player.adapter.current = null;
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        assertEquals(0, player.F.view.empty.visibility);
    }

    @Test public void hiddenOrBackgroundFeedCannotChangeTheEmptyPlaceholder() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        state.setVisibleOuterTabIndex(0);
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        state.setVisibleOuterTabIndex(1);
        state.setActivityPaused(true);
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        state.setActivityPaused(false);
        state.setInBackground(true);
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        assertEquals(0, player.F.view.empty.visibility);
    }

    @Test public void retainedMainReturnHidesPlaceholderBeforeTheAdapterRefill() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = mainTabPlayer();
        player.F = new com.bilibili.video.story.StoryVideoFragment();
        assertEquals(true, call("captureRetainedMainTab", player));
        call("markRetainedMainTabAway", player);
        player.adapter.items.clear();
        player.adapter.current = null;
        assertEquals(true, call("hasPendingRetainedMainContent", player));
        assertEquals(true, call("hideStaleEmptyFeedPlaceholder", player));
        assertEquals(8, player.F.view.empty.visibility);
        assertEquals(0, player.N1());
        call("clearRetainedMainTab", "explicit-refresh");
        player.F.view.empty.visibility = 0;
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        assertEquals(0, player.F.view.empty.visibility);
    }

    @Test public void retainedMainCannotHidePlaceholderWhileSpaceIsVisible() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = mainTabPlayer();
        player.F = new com.bilibili.video.story.StoryVideoFragment();
        assertEquals(true, call("captureRetainedMainTab", player));
        call("markRetainedMainTabAway", player);
        player.adapter.items.clear();
        player.adapter.current = null;
        state.setVisibleOuterTabIndex(1);
        assertEquals(false, call("hideStaleEmptyFeedPlaceholder", player));
        assertEquals(0, player.F.view.empty.visibility);
    }

    @Test public void latePagingClearAndRefillCannotTruncateTheRestoredOriginalChain() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = armedPlayer();
        java.util.List<Object> original = Arrays.asList(new StoryDetail("BVfirst", 1),
            new StoryDetail("BVsecond", 2), new StoryDetail("BVanchor", 99), new StoryDetail("BVfourth", 4));
        state.setResumeFeedSnapshot(original);
        state.setResumeHandoffIndex(2);
        player.adapter.items.add(new StoryDetail("BVnew", 500));
        assertEquals(true, call("restoreGuardedResumeFeedBeforeX2", player));
        assertEquals(original, player.adapter.items);
        assertEquals(2, player.D1());
        state.setPostResumeFeedGuardUntilMs(0L);
        player.adapter.items.clear();
        player.adapter.items.add(new StoryDetail("BVuserSelected", 501));
        assertEquals(false, call("restoreGuardedResumeFeedBeforeX2", player));
        assertEquals(1, player.N1());
    }

    @Test public void recoveryCannotReloadAnotherPageOrABackgroundOrHiddenPlayer() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 1, 23000L));
        state.setActivityPaused(true);
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        state.setActivityPaused(false);
        state.setVisibleOuterTabIndex(0);
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(0, player.story.handler.provider.reloadCalls);
    }

    @Test public void settledDragCanRecoverTheSameIdlePageAfterCancellingTheResumeCheck() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        state.setActiveStoryPlayer(player);
        player.story.stateAfterDirector = 2;
        StoryDetail original = player.adapter.current;
        Runnable old = (Runnable) call("createForegroundPlaybackRecoveryTask", player, 0);
        call("releaseForegroundResumeForUserDrag", player);
        old.run();
        assertEquals(0, player.story.state);
        Runnable settled = (Runnable) call("createForegroundPlaybackRecoveryTask", player,
            state.getForegroundPlaybackRecoveryGeneration());
        settled.run();
        assertEquals(2, player.story.state);
        assertSame(original, player.adapter.current);
        assertEquals(0, player.index);
        assertEquals(0, player.replaceCalls);
    }

    @Test public void settledDragRecoversTheNewCardWithoutRestoringTheOldResumeIndex() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        state.setActiveStoryPlayer(player);
        player.adapter.current = null;
        java.util.List<StoryDetail> rows = Arrays.asList(new StoryDetail("BVold", 1), new StoryDetail("BVnew", 2));
        player.adapter.items.addAll(rows);
        Runnable old = (Runnable) call("createForegroundPlaybackRecoveryTask", player, 0);
        call("releaseForegroundResumeForUserDrag", player);
        player.index = 1;
        player.story.stateAfterDirector = 2;
        old.run();
        assertEquals(0, player.story.state);
        Runnable settled = (Runnable) call("createForegroundPlaybackRecoveryTask", player,
            state.getForegroundPlaybackRecoveryGeneration());
        settled.run();
        assertEquals(2, player.story.state);
        assertEquals(1, player.index);
        assertEquals(rows, player.adapter.items);
        assertEquals(0, player.t);
        assertEquals(0, player.replaceCalls);
    }

    @Test public void hiddenPageCannotCancelTheVisiblePagesPlaybackRecovery() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        state.setActiveStoryPlayer(player);
        state.setUpSpaceStoryPlayer(player);
        com.bilibili.video.story.player.StoryPagerPlayer hidden = pausedPlayer(0);
        call("scheduleForegroundPlaybackRecovery", hidden);
        assertEquals(0, state.getForegroundPlaybackRecoveryGeneration());
        assertNull(call("createForegroundPlaybackRecoveryTask", hidden, 0));
        state.setInBackground(true);
        assertNull(call("createForegroundPlaybackRecoveryTask", player, 0));
    }

    @Test public void recoveryFromAnOldNativePlayerCannotReloadItsReplacement() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        state.setActiveStoryPlayer(player);
        Runnable old = (Runnable) call("createForegroundPlaybackRecoveryTask", player, 0);
        player.story = new com.bilibili.video.story.player.StoryPlayer();
        player.story.state = 0;
        player.story.stateAfterDirector = 2;
        old.run();
        assertEquals(0, player.story.state);
        assertEquals(0, player.story.handler.provider.reloadCalls);
        ((Runnable) call("createForegroundPlaybackRecoveryTask", player, 0)).run();
        assertEquals(2, player.story.state);
    }

    @Test public void reopeningTheIdleCoreRestoresItsOfficialPreparedSeekObserver() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(0);
        state.setActiveStoryPlayer(player);
        player.story.stateAfterDirector = 3;
        assertEquals(true, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(23000L, player.story.position);
        assertEquals(0, player.t);
        assertEquals(1, player.story.stateObservers.size());
        player.story.state = 0;
        player.story.position = 0;
        assertEquals(true, call("reloadUnpreparedPlayableItem", player, 0, 46000L));
        assertEquals(46000L, player.story.position);
        assertEquals(1, player.story.stateObservers.size());
    }

    @Test public void hiddenPagerCannotAttachItsPreparedSeekObserverToTheSharedPlayer() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer visible = pausedPlayer(0);
        state.setActiveStoryPlayer(visible);
        com.bilibili.video.story.player.StoryPagerPlayer hidden = pausedPlayer(0);
        hidden.story = visible.story;
        call("restoreOfficialPlaybackStateObserver", hidden);
        assertTrue(visible.story.stateObservers.isEmpty());
    }

    @Test public void latePauseResetRestoresTheNativePositionWithoutResumingOrReplacingTheList() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        state.setActiveStoryPlayer(player);
        player.story.playing = player.adapter.current;
        player.story.position = 23000L;
        call("capturePausedResumeIntent", player);
        player.story.position = 0;
        assertEquals(true, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(23000L, player.story.position);
        assertEquals(5, player.story.state);
        assertEquals(0, player.replaceCalls);
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(1, player.story.seekCalls);
    }

    @Test public void cancelledPauseOrDifferentNativeVideoCannotReceiveTheOldPausedSeek() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        state.setActiveStoryPlayer(player);
        player.story.playing = player.adapter.current;
        player.story.position = 23000L;
        call("capturePausedResumeIntent", player);
        player.story.position = 0;
        player.story.playing = new StoryDetail("BVother", 300);
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        player.story.playing = player.adapter.current;
        call("clearPausedResumeIntent", "user-play");
        assertEquals(false, call("reloadUnpreparedPlayableItem", player, 0, 23000L));
        assertEquals(0, player.story.seekCalls);
    }

    @Test public void cardMarkerCannotHideARenderViewStillMountedInThePreviousActivityWindow() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.adapter.h = player.adapter.current;
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        Object currentWindow = new com.bilibili.video.story.StoryVideoAdapter.RenderNode(null);
        player.adapter.holder.controller.parent = currentWindow;
        player.story.renderRoot = new com.bilibili.video.story.StoryVideoAdapter.RenderNode(
            new com.bilibili.video.story.StoryVideoAdapter.RenderNode(null));
        assertEquals(true, call("officialAdapterPlayingMarkerBlocksX2AtD1", player));
        assertEquals(false, call("isRenderAttachedToCurrentHolder", player));
        ((com.bilibili.video.story.StoryVideoAdapter.RenderNode) player.story.renderRoot).parent = currentWindow;
        assertEquals(true, call("isRenderAttachedToCurrentHolder", player));
    }

    @Test public void missedCoverNotificationRequiresARealFirstFrameForTheCurrentNativeItem() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.story.playing = player.adapter.current;
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.adapter.h = player.adapter.current;
        player.story.renderRoot = new com.bilibili.video.story.StoryVideoAdapter.RenderNode(player.adapter.holder.controller);
        assertEquals(false, call("restoreCurrentHolderRenderNotification", player));
        player.story.b1 = true;
        assertEquals(false, call("restoreCurrentHolderRenderNotification", player));
        player.story.handler.hasCurrentMedia = true;
        assertEquals(true, call("restoreCurrentHolderRenderNotification", player));
        assertEquals(1, player.adapter.holder.controller.renderCalls);
        assertTrue(player.adapter.d1(0));
        assertEquals(false, call("restoreCurrentHolderRenderNotification", player));
        assertEquals(1, player.adapter.holder.controller.renderCalls);
    }

    @Test public void wrongHolderOrHiddenTabCannotReceiveTheRenderNotification() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.story.playing = player.adapter.current;
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.story.b1 = true;
        player.story.handler.hasCurrentMedia = true;
        player.story.renderRoot = new com.bilibili.video.story.StoryVideoAdapter.RenderNode(null);
        assertEquals(false, call("restoreCurrentHolderRenderNotification", player));
        ((com.bilibili.video.story.StoryVideoAdapter.RenderNode) player.story.renderRoot).parent = player.adapter.holder.controller;
        state.setVisibleOuterTabIndex(0);
        assertEquals(false, call("restoreCurrentHolderRenderNotification", player));
        assertEquals(0, player.adapter.holder.controller.renderCalls);
    }

    @Test public void aRealFrameStillRequiresTheCurrentCardToBeStartedBeforeHidingItsCover() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        player.story.playing = player.adapter.current;
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.story.renderRoot = new com.bilibili.video.story.StoryVideoAdapter.RenderNode(player.adapter.holder.controller);
        player.story.b1 = true;
        player.story.handler.hasCurrentMedia = true;
        assertEquals(false, call("restoreCurrentHolderRenderNotification", player));
        assertFalse(player.adapter.d1(0));
        player.adapter.h = player.adapter.current;
        assertEquals(true, call("restoreCurrentHolderRenderNotification", player));
        assertTrue(player.adapter.d1(0));
    }

    @Test public void lateEntryBindReleasesCoverOnlyForThePlayingPartWithoutRestartingIt() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(4);
        state.setUpSpaceStoryPlayer(player);
        player.adapter.holder = new com.bilibili.video.story.StoryVideoAdapter.Holder();
        player.adapter.h = player.adapter.current;
        player.story.renderRoot = new com.bilibili.video.story.StoryVideoAdapter.RenderNode(player.adapter.holder.controller);
        player.story.b1 = true;
        player.story.handler.hasCurrentMedia = true;
        player.story.position = 4200;
        Runnable check = (Runnable) call("createForegroundPlaybackRecoveryTask", player, 0);
        player.story.playing = player.adapter.current;
        check.run();
        assertFalse(player.adapter.d1(0));
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_COVER_REPAIR, true);
        player.story.playing = new StoryDetail("BVpaused", 99);
        check.run();
        assertFalse(player.adapter.d1(0));
        player.story.playing = player.adapter.current;
        check.run();
        check.run();
        assertTrue(player.adapter.d1(0));
        assertEquals(1, player.adapter.holder.controller.renderCalls);
        assertEquals(4200, player.story.position);
        assertEquals(0, player.story.seekCalls);
        assertEquals(0, player.playCalls);
        call("setStoryOption", StoryBackgroundAutoNextHook.KEY_COVER_REPAIR, false);
        player.adapter.holder.coverHidden = false;
        state.setPendingPostW2SurfaceRebind(true);
        check.run();
        assertTrue(player.adapter.d1(0));
    }

    private com.bilibili.video.story.player.StoryPagerPlayer armedPlayer() {
        com.bilibili.video.story.player.StoryPagerPlayer player = pausedPlayer(5);
        player.adapter.current = null;
        state.setActiveStoryPlayer(player);
        state.setResumeHandoffHost(player.F.getClass().getName());
        state.setResumeHandoffId("unknown/99");
        state.setResumeHandoffIndex(0);
        state.setResumeHandoffCount(4);
        state.setAppBackgroundResumeHandoffEligible(true);
        state.setPostResumeFeedGuardUntilMs(System.currentTimeMillis() + 12000);
        state.setResumeFeedSnapshot(new java.util.ArrayList<Object>(Arrays.asList(
            new StoryDetail("BVother", 1), new StoryDetail("BVnext", 2))));
        return player;
    }

    @Test public void emptyAdapterAcceptsOriginalRefillAndCanAdvanceToTheOriginalNextItem() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = armedPlayer();
        java.util.List<StoryDetail> incoming = Arrays.asList(
            new StoryDetail("BVanchor", 99), new StoryDetail("BVnext", 100),
            new StoryDetail("BVthird", 101), new StoryDetail("BVfourth", 102));
        state.setResumeFeedSnapshot(new java.util.ArrayList<Object>(incoming));
        player.I = false;
        assertEquals(false, call("shouldBlockDeferredW2Replace", player, incoming));
        assertEquals(false, call("shouldBlockPostResumeW2Replace", player, incoming));
        assertEquals(false, call("shouldBlockAdapterFullReplace", player.adapter, incoming, 0));
        player.W2(incoming, null, 0);
        assertEquals("unknown/99", state.getResumeHandoffId());
        assertEquals(incoming, player.adapter.items);
        player.F2(1, false);
        assertSame(incoming.get(1), player.V1(player.D1()));
    }

    @Test public void emptyAdapterRejectsNewRecommendationsAndReorderedOriginalRows() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = armedPlayer();
        java.util.List<Object> original = Arrays.asList(new StoryDetail("BVanchor", 99),
            new StoryDetail("BVnext", 100), new StoryDetail("BVthird", 101), new StoryDetail("BVfourth", 102));
        state.setResumeFeedSnapshot(original);
        player.I = false;
        java.util.List<Object> refreshed = Arrays.asList(new StoryDetail("BVfresh", 1),
            new StoryDetail("BVfresh2", 2), new StoryDetail("BVfresh3", 3), new StoryDetail("BVfresh4", 4));
        assertEquals(true, call("shouldBlockDeferredW2Replace", player, refreshed));
        assertEquals(true, call("shouldBlockPostResumeW2Replace", player, refreshed));
        assertEquals(true, call("shouldBlockAdapterFullReplace", player.adapter, refreshed, 0));
        java.util.List<Object> reordered = new java.util.ArrayList<>(original);
        java.util.Collections.swap(reordered, 1, 2);
        assertEquals(true, call("shouldBlockAdapterFullReplace", player.adapter, reordered, 0));
        assertEquals(original, state.getResumeFeedSnapshot());
    }

    @Test public void emptyAdapterKeepsTheOfficialPendingBatchForResume() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = armedPlayer();
        player.w = new java.util.ArrayList<>(Arrays.asList(new StoryDetail("BVanchor", 99)));
        player.x = true;
        call("guardOfficialW2FeedFlushBeforeResume", player);
        assertNotNull(player.w);
        assertTrue(player.x);
    }

    @Test public void validExistingFeedStillRejectsDestructiveReplacement() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = armedPlayer();
        StoryDetail anchor = new StoryDetail("BVanchor", 99);
        player.adapter.items.add(anchor);
        player.adapter.items.add(new StoryDetail("BVnext", 100));
        java.util.List<StoryDetail> incoming = Arrays.asList(new StoryDetail("BVnew", 7));
        player.I = false;
        assertEquals(true, call("shouldBlockDeferredW2Replace", player, incoming));
        assertEquals(true, call("shouldBlockPostResumeW2Replace", player, incoming));
        assertEquals(true, call("shouldBlockAdapterFullReplace", player.adapter, incoming, 0));
    }

    @Test public void incompleteSnapshotMustNotSubstituteAnotherVideoOrChangePauseIntent() throws Exception {
        com.bilibili.video.story.player.StoryPagerPlayer player = armedPlayer();
        state.setPausedResumeIdentity("unknown/99");
        state.setPausedResumeHost(player.F.getClass().getName());
        assertEquals(false, call("restoreResumeFeedSnapshotIfNeeded", player));
        assertEquals(0, player.N1());
        assertEquals("unknown/99", state.getResumeHandoffId());
        assertEquals("unknown/99", state.getPausedResumeIdentity());
    }
}
