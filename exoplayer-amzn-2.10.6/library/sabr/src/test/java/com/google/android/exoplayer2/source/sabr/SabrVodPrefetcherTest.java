package com.google.android.exoplayer2.source.sabr;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.net.Uri;
import android.os.SystemClock;

import androidx.annotation.Nullable;
import androidx.test.ext.junit.runners.AndroidJUnit4;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.Format;
import com.google.android.exoplayer2.extractor.ChunkIndex;
import com.google.android.exoplayer2.source.TrackGroup;
import com.google.android.exoplayer2.source.chunk.Chunk;
import com.google.android.exoplayer2.source.chunk.ChunkHolder;
import com.google.android.exoplayer2.source.chunk.MediaChunk;
import com.google.android.exoplayer2.source.sabr.manifest.AdaptationSet;
import com.google.android.exoplayer2.source.sabr.manifest.Period;
import com.google.android.exoplayer2.source.sabr.manifest.Representation;
import com.google.android.exoplayer2.source.sabr.manifest.SabrManifest;
import com.google.android.exoplayer2.source.sabr.manifest.SegmentBase.SegmentTemplate;
import com.google.android.exoplayer2.source.sabr.parser.SabrStream;
import com.google.android.exoplayer2.source.sabr.parser.misc.SabrExtractorInput;
import com.google.android.exoplayer2.source.sabr.parser.ump.UMPPartId;
import com.google.android.exoplayer2.source.sabr.protos.misc.FormatId;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.FormatInitializationMetadata;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.MediaHeader;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.NextRequestPolicy;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.StreamerContext.ClientInfo;
import com.google.android.exoplayer2.source.sabr.protos.videostreaming.VideoPlaybackAbrRequest;
import com.google.android.exoplayer2.testutil.FakeExtractorInput;
import com.google.android.exoplayer2.trackselection.FixedTrackSelection;
import com.google.android.exoplayer2.upstream.DataSource;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.DefaultAllocator;
import com.google.android.exoplayer2.upstream.LoaderErrorThrower;
import com.google.android.exoplayer2.upstream.TransferListener;
import com.google.android.exoplayer2.util.MimeTypes;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import org.junit.After;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.annotation.Config;

/**
 * A video whose edge hasn't cached it: each response is paced at about 25 Mbit/s, so the next ones are asked for while the player loads
 * one, as long as one at a time is too slow
 */
@RunWith(AndroidJUnit4.class)
@Config(sdk = 28)
public class SabrVodPrefetcherTest {
    private static final String SABR_URL = "https://rr1---sn-primary.googlevideo.com/videoplayback?source=youtube";
    private static final int ITAG = 315;
    private static final int MB = 1024 * 1024;
    private static final int SEGMENT_MS = 4_171;
    private static final int SEGMENT_BYTES = 2 * MB; // 4 Mbit/s

    @After
    public void tearDown() {
        DefaultSabrChunkSource.setMaxBufferMs(30_000);
    }

    @Test
    public void aResponseHoldsWholeSegmentsUntilMoreThanFiveSecondsAfterTheTimeAskedFor() {
        assertEquals(4, SabrVodPrefetcher.getNextResponseIndex(index(20, 5_067, 1), 3));
        assertEquals(5, SabrVodPrefetcher.getNextResponseIndex(index(20, 5_000, 1), 3)); // two
        assertEquals(5, SabrVodPrefetcher.getNextResponseIndex(index(20, 4_171, 1), 3));

        // The end of the video
        assertEquals(20, SabrVodPrefetcher.getNextResponseIndex(index(20, 4_171, 1), 19));
        assertEquals(20, SabrVodPrefetcher.getNextResponseIndex(index(20, 4_171, 1), 20));
    }

    @Test
    public void whatTheNextSegmentsNeedIsTakenFromTheirSizes() {
        assertEquals(8_000_000, SabrVodPrefetcher.getBitrate(index(20, 5_000, 5_000_000), 10));
        assertEquals(0, SabrVodPrefetcher.getBitrate(index(20, 5_000, 5_000_000), 20));
    }

    @Test
    public void aResponsesSizeIsWhatThePlayerReadsOfIt() {
        assertEquals(1_000, SabrVodPrefetcher.getResponseSize(index(20, 5_067, 1_000), 3));
        assertEquals(2_000, SabrVodPrefetcher.getResponseSize(index(20, 5_000, 1_000), 3));
        assertEquals(1_000, SabrVodPrefetcher.getResponseSize(index(20, 5_000, 1_000), 19));
    }

    /**
     * A response may hold 22 s: it's ended early while the next one may have to be asked for ahead
     */
    @Test
    public void itsDecidedSoonTillOneAtATimeIsPlentyOrTwoArentFaster() {
        SabrVodPrefetcher.Speed fast = new SabrVodPrefetcher.Speed();
        assertTrue(fast.isDecidedSoon(30_000_000)); // not known yet
        load(fast, 85, 1);
        assertFalse(fast.isDecidedSoon(30_000_000));
        assertTrue(fast.isDecidedSoon(50_000_000)); // a more demanding scene

        SabrVodPrefetcher.Speed slowConnection = new SabrVodPrefetcher.Speed();
        load(slowConnection, 25, 1);
        assertTrue(slowConnection.isDecidedSoon(30_000_000));
        load(slowConnection, 12, 2);
        assertFalse(slowConnection.isPrefetchNeeded(30_000_000, 20_000_000)); // tried
        assertFalse(slowConnection.isDecidedSoon(30_000_000));
        advance(300_000);
        assertTrue(slowConnection.isDecidedSoon(30_000_000));
    }

    @Test
    public void aFastResponseNeedsNoOtherAtTheSameTime() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        assertFalse(speed.isPrefetchNeeded(30_000_000, 20_000_000)); // not known yet

        load(speed, 85, 1);

        assertFalse(speed.isPrefetchNeeded(30_000_000, 20_000_000));
    }

    @Test
    public void pacedResponsesAddUp() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();

        load(speed, 25, 1);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 0)); // it's tried: the playback will stall anyway
        // Still faster than the video plays: two responses of 5 s take 8 s, if they don't add up
        assertFalse(speed.isPrefetchNeeded(20_000_000, 7_900_000));
        assertTrue(speed.isPrefetchNeeded(20_000_000, 8_100_000));
        assertFalse(speed.isPrefetchNeeded(12_000_000, 20_000_000)); // plenty

        load(speed, 22, 2);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 0));
        assertTrue(speed.isPrefetchNeeded(20_000_000, 0));
        assertFalse(speed.isPrefetchNeeded(12_000_000, 20_000_000));
    }

    /**
     * Two responses only take from each other
     */
    @Test
    public void aSlowConnectionGetsOneResponseAtATime() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        load(speed, 25, 1);
        load(speed, 12, 2);

        assertFalse(speed.isPrefetchNeeded(30_000_000, 20_000_000));

        load(speed, 25, 1);
        assertFalse(speed.isPrefetchNeeded(30_000_000, 20_000_000));
        advance(300_000);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 20_000_000)); // tried again
    }

    /**
     * Someone else needs the connection now
     */
    @Test
    public void responsesThatNoLongerAddUpEndThePrefetch() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        load(speed, 25, 1);
        load(speed, 24, 2);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 20_000_000));

        for (int i = 0; i < 4; i++) {
            load(speed, 12, 2);
        }

        assertFalse(speed.isPrefetchNeeded(30_000_000, 20_000_000));
    }

    @Test
    public void thePlayerReadsAResponseWhileItComes() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator());
        DataSource dataSource = new SabrVodPrefetcher.PrefetchedDataSource(fetch, new RecordingDataSource(null));
        byte[] media = new byte[150_000]; // over two blocks
        for (int i = 0; i < media.length; i++) {
            media[i] = (byte) (i * 31);
        }

        fetch.append(media, 1_000);
        dataSource.open(spec());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[40_000];
        out.write(buffer, 0, dataSource.read(buffer, 0, buffer.length));
        assertEquals(1_000, out.size());

        byte[] rest = new byte[media.length - 1_000];
        System.arraycopy(media, 1_000, rest, 0, rest.length);
        fetch.append(rest, rest.length);
        fetch.finish(null);
        int read;
        while ((read = dataSource.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT) {
            out.write(buffer, 0, read);
        }

        assertArrayEquals(media, out.toByteArray());
    }

    @Test
    public void aFailedFetchIsAskedAgain() throws Exception {
        SabrVodPrefetcher prefetcher = new SabrVodPrefetcher(new RecordingFactory(null), null);
        RecordingDataSource upstream = new RecordingDataSource(new byte[] {9});
        prefetcher.prefetch(ITAG, 7, spec(), MB);

        DataSource dataSource = prefetcher.dataSourceFor(ITAG, 7, upstream);
        dataSource.open(spec());
        byte[] buffer = new byte[4];

        assertEquals(1, dataSource.read(buffer, 0, 4));
        assertEquals(9, buffer[0]);
        assertEquals(1, upstream.opened);
    }

    /**
     * As when the server refuses them: the player would wait for each in vain
     */
    @Test
    public void aFailedFetchPausesThePrefetch() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        load(speed, 25, 1);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 0));

        SabrVodPrefetcher.Fetch canceled = new SabrVodPrefetcher.Fetch(7, MB, allocator());
        canceled.cancel();
        canceled.load(new RecordingDataSource(null), spec(), speed);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 0));

        new SabrVodPrefetcher.Fetch(7, MB, allocator()).load(new RecordingDataSource(null), spec(), speed);
        assertFalse(speed.isPrefetchNeeded(30_000_000, 0));
    }

    /**
     * As the player's own request that breaks: the chunk source moves to another media network, and the rest is asked for
     */
    @Test
    public void aFetchThatBreaksFailsTheLoadWithItsError() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator());
        RecordingDataSource upstream = new RecordingDataSource(new byte[] {9});
        DataSource dataSource = new SabrVodPrefetcher.PrefetchedDataSource(fetch, upstream);
        IOException error = new IOException("test");
        fetch.append(new byte[] {1, 2}, 2);
        dataSource.open(spec());
        fetch.finish(error);
        byte[] buffer = new byte[4];
        assertEquals(2, dataSource.read(buffer, 0, 4));

        try {
            dataSource.read(buffer, 0, 4);
            fail();
        } catch (IOException e) {
            assertSame(error, e);
        }

        // Retried: what came isn't kept
        dataSource.close();
        dataSource.open(spec());
        assertEquals(1, upstream.opened);
    }

    /**
     * The player has read nothing of it yet
     */
    @Test
    public void aFetchThatBrokeBeforeItsTurnIsAskedAgain() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator());
        RecordingDataSource upstream = new RecordingDataSource(new byte[] {9});
        DataSource dataSource = new SabrVodPrefetcher.PrefetchedDataSource(fetch, upstream);
        fetch.append(new byte[] {1, 2}, 2);
        fetch.finish(new IOException("test"));

        dataSource.open(spec());

        assertEquals(1, dataSource.read(new byte[4], 0, 4));
        assertEquals(1, upstream.opened);
    }

    /**
     * It fails, and the player asks itself. An error the thread doesn't catch would end the app.
     */
    @Test
    public void noMemoryForAFetchFailsItAlone() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator());
        RecordingDataSource noMemory = new RecordingDataSource(new byte[1]) {
            @Override
            public int read(byte[] buffer, int offset, int readLength) {
                throw new OutOfMemoryError("test");
            }
        };

        fetch.load(noMemory, spec(), new SabrVodPrefetcher.Speed());

        assertFalse(fetch.awaitStart());
    }

    /**
     * A response of a demanding scene is bigger than what's kept of it: the rest comes as the player reads
     */
    @Test
    public void aFullResponseWaitsForThePlayer() throws Exception {
        DefaultAllocator allocator = allocator();
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator);
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        RecordingDataSource upstream = new RecordingDataSource(new byte[4 * MB]);
        Thread thread = new Thread(() -> fetch.load(upstream, spec(), speed));
        thread.start();
        awaitWaiting(thread);
        assertEquals(MB, allocator.getTotalBytesAllocated());

        // While it waits, the player's own is the only one that loads
        load(speed, 25, 1);
        assertTrue(speed.isPrefetchNeeded(30_000_000, 0));

        DataSource dataSource = new SabrVodPrefetcher.PrefetchedDataSource(fetch, new RecordingDataSource(null));
        dataSource.open(spec());
        byte[] buffer = new byte[MB];
        int size = 0;
        for (int read; (read = dataSource.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT; ) {
            size += read;
        }

        assertEquals(4 * MB, size);
        assertEquals(0, allocator.getTotalBytesAllocated());
        thread.join(5_000);
        assertFalse(thread.isAlive());
    }

    /**
     * What a long response holds after that is asked for on its own, unless the player goes on reading
     */
    @Test
    public void onlyWhatThePlayerWillReadIsLoadedAhead() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[8 * MB]);
        SabrVodPrefetcher prefetcher = new SabrVodPrefetcher(factory, null);
        prefetcher.prefetch(ITAG, 7, spec(), 2 * MB);
        for (int i = 0; i < 500 && factory.sources.get(0).position < 2 * MB; i++) {
            Thread.sleep(10);
        }
        Thread.sleep(100);
        assertTrue(factory.sources.get(0).position < 2 * MB + MB / 4);

        DataSource dataSource = prefetcher.dataSourceFor(ITAG, 7, new RecordingDataSource(null));
        dataSource.open(spec());
        byte[] buffer = new byte[MB];
        int size = 0;
        for (int read; (read = dataSource.read(buffer, 0, buffer.length)) != C.RESULT_END_OF_INPUT; ) {
            size += read;
        }
        assertEquals(8 * MB, size);
    }

    /**
     * As when the user pauses: the player's buffer is full. It asks itself when it goes on, and that's no reason to stop the prefetch.
     */
    @Test
    public void twoResponsesThatOnlyShareTheConnectionAreTold() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        load(speed, 22, 1);
        assertFalse(isShared(speed, 11, 1_900)); // not known yet
        assertTrue(isShared(speed, 11, 200));
        assertFalse(speed.isShared()); // one that loads alone goes on

        SabrVodPrefetcher.Speed paced = new SabrVodPrefetcher.Speed();
        load(paced, 22, 1);
        assertFalse(isShared(paced, 15, 2_500));
    }

    @Test
    public void afterAStartOnlyWhatsClearIsShared() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        assertFalse(isShared(speed, 11, 2_500)); // nothing to compare with

        speed = new SabrVodPrefetcher.Speed();
        loadStart(speed, 20, 0);
        assertTrue(isShared(speed, 11, 2_500));

        speed = new SabrVodPrefetcher.Speed();
        loadStart(speed, 14, 0);
        assertFalse(isShared(speed, 11, 2_500)); // the device may have been busy
    }

    @Test
    public void aResponseThatOnlySlowsDownThePlayersWaitsForIt() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, 32 * MB, allocator());
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        RecordingDataSource upstream = new PacedDataSource(8 * MB, 22);
        load(speed, 22, 1);
        speed.onStart(); // the player's own
        Thread thread = new Thread(() -> fetch.load(upstream, spec(), speed));
        thread.start();
        awaitWaiting(thread);
        assertEquals(5.5f, upstream.position / (float) MB, .5f); // 2 s

        speed.onEnd();

        thread.join(5_000);
        assertFalse(thread.isAlive());
        assertEquals(8 * MB, upstream.position);
        assertEquals(1, upstream.opened);
    }

    @Test
    public void aResponseThePlayerReadsDoesntWait() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, 32 * MB, allocator());
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        RecordingDataSource upstream = new PacedDataSource(8 * MB, 22);
        load(speed, 22, 1);
        speed.onStart(); // the one after it
        Thread thread = new Thread(() -> fetch.load(upstream, spec(), speed));
        thread.start();
        awaitWaiting(thread);

        assertTrue(fetch.awaitStart());

        thread.join(5_000);
        assertFalse(thread.isAlive());
        assertEquals(8 * MB, upstream.position);
    }

    @Test
    public void aResponseThatWaitsForThePlayersEndsWithASeek() throws Exception {
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, 32 * MB, allocator());
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        RecordingDataSource upstream = new PacedDataSource(8 * MB, 22);
        load(speed, 22, 1);
        speed.onStart();
        Thread thread = new Thread(() -> fetch.load(upstream, spec(), speed));
        thread.start();
        awaitWaiting(thread);

        fetch.cancel();

        thread.join(5_000);
        assertFalse(thread.isAlive());
        assertTrue(upstream.isClosed);
        assertTrue(upstream.position < 8 * MB);
        speed.onEnd();
        assertFalse(speed.isLoading());
    }

    @Test
    public void aFullResponseIsDroppedWhenThePlayerDoesntRead() throws Exception {
        DefaultAllocator allocator = allocator();
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator);
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        load(speed, 25, 1);
        Thread thread = new Thread(() -> fetch.load(new RecordingDataSource(new byte[4 * MB]), spec(), speed));
        thread.start();
        awaitWaiting(thread);

        advance(40_000);
        synchronized (fetch) {
            fetch.notifyAll(); // the test's clock doesn't wake it
        }
        thread.join(5_000);

        assertFalse(fetch.awaitStart());
        assertEquals(0, allocator.getTotalBytesAllocated());
        assertTrue(speed.isPrefetchNeeded(30_000_000, 0));
    }

    /**
     * Each block once: one given back twice would be in two responses
     */
    @Test
    public void whatThePlayerHasReadIsGivenBackOnce() throws Exception {
        DefaultAllocator allocator = allocator();
        SabrVodPrefetcher.Fetch fetch = new SabrVodPrefetcher.Fetch(7, MB, allocator);
        fetch.append(new byte[100_000], 100_000); // two blocks
        assertEquals(2 * 65_536, allocator.getTotalBytesAllocated());

        assertEquals(65_536, fetch.read(new byte[MB], 0, MB));
        assertEquals(65_536, allocator.getTotalBytesAllocated());
        fetch.cancel();
        fetch.cancel();
        fetch.append(new byte[100_000], 100_000);

        assertEquals(0, allocator.getTotalBytesAllocated());
    }

    /**
     * Its load was canceled before it began: the chunk won't close it
     */
    @Test
    public void aSeekDropsTheResponseGivenToAChunkThatNeverLoaded() throws Exception {
        SabrVodPrefetcher prefetcher = new SabrVodPrefetcher(new RecordingFactory(new byte[] {1}), null);
        prefetcher.prefetch(ITAG, 7, spec(), MB);
        RecordingDataSource upstream = new RecordingDataSource(new byte[] {9});
        DataSource dataSource = prefetcher.dataSourceFor(ITAG, 7, upstream);

        prefetcher.clear();

        dataSource.open(spec());
        assertEquals(1, upstream.opened); // not from the fetch
    }

    @Test
    public void oneResponseIsAskedForAheadAtATime() {
        SabrVodPrefetcher prefetcher = new SabrVodPrefetcher(new RecordingFactory(new byte[1]), null);
        load(prefetcher.dataSourceFor(ITAG, 5, new PacedDataSource(8 * MB, 25)));
        assertTrue(prefetcher.isNeeded(30_000_000, 0));
        prefetcher.prefetch(ITAG, 7, spec(), MB);
        assertFalse(prefetcher.isNeeded(30_000_000, 0));

        // The response before was shorter than expected
        assertFalse(prefetcher.dataSourceFor(ITAG, 6, new RecordingDataSource(null)) instanceof SabrVodPrefetcher.PrefetchedDataSource);
        assertFalse(prefetcher.isNeeded(30_000_000, 0));

        assertTrue(prefetcher.dataSourceFor(ITAG, 7, new RecordingDataSource(null)) instanceof SabrVodPrefetcher.PrefetchedDataSource);
        assertTrue(prefetcher.isNeeded(30_000_000, 0));
    }

    /**
     * The response held more segments than it should have: the one asked for ahead would be loaded twice each time
     */
    @Test
    public void aResponseThatWasntNeededPausesThePrefetch() {
        SabrVodPrefetcher prefetcher = new SabrVodPrefetcher(new RecordingFactory(new byte[1]), null);
        load(prefetcher.dataSourceFor(ITAG, 6, new PacedDataSource(8 * MB, 25)));
        assertTrue(prefetcher.isNeeded(30_000_000, 0));
        prefetcher.prefetch(ITAG, 7, spec(), MB);

        prefetcher.dataSourceFor(ITAG, 8, new RecordingDataSource(null));

        assertFalse(prefetcher.isNeeded(30_000_000, 0));
    }

    /**
     * By the times of the index, and the player's next request gets its response
     */
    @Test
    public void theNextResponseIsAskedForWhileThePlayerLoadsOne() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 6); // Mbit/s, for a video of 4
        MediaChunk first = nextChunk(source, 0, 0, Collections.emptyList());
        receive(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 1, 2);
        load(loadingDataSource(first));
        MediaChunk second = nextChunk(source, 0, 2 * SEGMENT_MS * 1_000L, Collections.singletonList(first)); // segments 3 and 4
        assertTrue(factory.sources.isEmpty()); // the first response doesn't tell the speed
        receive(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 3, 4);
        load(loadingDataSource(second));

        MediaChunk third = nextChunk(source, 6_000_000, 4 * SEGMENT_MS * 1_000L, Arrays.asList(first, second)); // 5 and 6

        assertEquals(1, factory.sources.size());
        assertEquals(6 * SEGMENT_MS, playerTimeMs(factory, 0)); // 7 and 8
        receive(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 5, 6);
        load(loadingDataSource(third));
        MediaChunk fourth = nextChunk(source, 3_000_000, 6 * SEGMENT_MS * 1_000L, Arrays.asList(first, second, third));
        DataSource prefetched = loadingDataSource(fourth);
        prefetched.open(fourth.dataSpec);
        assertEquals(3, prefetched.read(new byte[16], 0, 16));
        assertEquals(1, factory.sources.size()); // 9 and 10 begin more than 30 s ahead
    }

    /**
     * From 2026-12-23 on, the server sent 17 to 22 s in most sessions. What was asked for ahead came with the player's own response too,
     * and was thrown away: 5 of 5 on a Sony TV.
     */
    @Test
    public void aLongResponseEndsWhereTheOneAskedForAheadBegins() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 6);
        SabrStream stream = manifest.getSabrStream(C.TRACK_TYPE_VIDEO);
        MediaChunk third = thirdChunk(source, manifest, factory, 6_000_000);
        assertEquals(6 * SEGMENT_MS, playerTimeMs(factory, 0)); // 7 and 8

        assertEquals(6, receive(stream, 5, 6, 7, 8, 9));
        load(loadingDataSource(third));

        MediaChunk fourth = nextChunk(source, 3_000_000, 6 * SEGMENT_MS * 1_000L, Collections.singletonList(third));
        assertTrue(loadingDataSource(fourth) instanceof SabrVodPrefetcher.PrefetchedDataSource);
    }

    /**
     * The start's response and the next, which tells the speed: 22 s each took half a minute in a demanding scene
     */
    @Test
    public void aLongResponseEndsSoonTillTheSpeedIsKnown() throws Exception {
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, new RecordingFactory(new byte[] {1, 2, 3}), 12); // plenty
        SabrStream stream = manifest.getSabrStream(C.TRACK_TYPE_VIDEO);

        MediaChunk first = nextChunk(source, 0, 0, Collections.emptyList());
        assertEquals(2, receive(stream, 1, 2, 3, 4, 5));
        load(loadingDataSource(first));
        MediaChunk second = nextChunk(source, 0, 2 * SEGMENT_MS * 1_000L, Collections.singletonList(first));
        assertEquals(4, receive(stream, 3, 4, 5, 6, 7));
        load(loadingDataSource(second));

        nextChunk(source, 0, 4 * SEGMENT_MS * 1_000L, Arrays.asList(first, second));
        assertEquals(9, receive(stream, 5, 6, 7, 8, 9)); // to its end
    }

    /**
     * A rarely watched video's first response: the next segment is asked for while it loads, and the response ends before it
     */
    @Test
    public void aSlowStartAsksForTheNextSegmentWhileItLoads() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 3); // Mbit/s, for a video of 4
        SabrStream stream = manifest.getSabrStream(C.TRACK_TYPE_VIDEO);
        MediaChunk first = nextChunk(source, 0, 0, Collections.emptyList());
        assertTrue(factory.sources.isEmpty());
        receiveBeginning(stream, 1);

        load(loadingDataSource(first));

        assertEquals(1, factory.sources.size());
        assertEquals(SEGMENT_MS, playerTimeMs(factory, 0)); // 2 and 3
        assertEquals(1, receive(stream, 1, 2, 3, 4, 5));
        MediaChunk second = nextChunk(source, 0, SEGMENT_MS * 1_000L, Collections.singletonList(first));
        assertTrue(loadingDataSource(second) instanceof SabrVodPrefetcher.PrefetchedDataSource);
    }

    /**
     * It would only delay the first picture
     */
    @Test
    public void aFastStartLoadsAlone() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 6);
        MediaChunk first = nextChunk(source, 0, 0, Collections.emptyList());
        receiveBeginning(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 1);

        load(loadingDataSource(first));

        assertTrue(factory.sources.isEmpty());
    }

    @Test
    public void nothingIsAskedForPastThePlayersBufferDuringTheStart() throws Exception {
        DefaultSabrChunkSource.setMaxBufferMs(4_000);
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 3);
        MediaChunk first = nextChunk(source, 0, 0, Collections.emptyList());
        receiveBeginning(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 1);

        load(loadingDataSource(first));

        assertTrue(factory.sources.isEmpty());
    }

    /**
     * A canceled load's thread may go on for a moment: what it asked for would be taken for the new position's
     */
    @Test
    public void aStartLeftByASeekAsksForNothing() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 3);
        SabrStream stream = manifest.getSabrStream(C.TRACK_TYPE_VIDEO);
        MediaChunk first = nextChunk(source, 0, 0, Collections.emptyList());
        long seekUs = 10 * SEGMENT_MS * 1_000L;
        nextChunk(source, seekUs, seekUs, Collections.emptyList());
        receiveBeginning(stream, 1);

        load(loadingDataSource(first));

        assertTrue(factory.sources.isEmpty());
        assertEquals(12, receive(stream, 11, 12, 13)); // more than 5 s after the seek, as without it
    }

    @Test
    public void theFirstResponseIsTooSlowWhenItBarelyKeepsUp() {
        SabrVodPrefetcher.Speed speed = new SabrVodPrefetcher.Speed();
        assertFalse(speed.isStartSlow(30_000_000)); // not known yet
        loadStart(speed, 35, 0);
        assertTrue(speed.isStartSlow(30_000_000));
        assertFalse(speed.isStartSlow(25_000_000));
        speed.pause();
        assertFalse(speed.isStartSlow(30_000_000)); // two at a time didn't come faster

        speed.clearStart();
        assertFalse(speed.isStartSlow(30_000_000)); // another seek
    }

    /**
     * Nothing was measured alone but the first response, which is read slower than it comes. The numbers are a Sony TV's (2026-12-25).
     */
    @Test
    public void pacedResponsesGoOnTwoAtATimeAfterTheStart() {
        SabrVodPrefetcher.Speed paced = new SabrVodPrefetcher.Speed();
        loadStart(paced, 16, 0);
        assertFalse(paced.isPrefetchNeeded(30_000_000, 0)); // not known yet
        loadStart(paced, 19, 19);
        assertTrue(paced.isPrefetchNeeded(30_000_000, 0));
        assertFalse(paced.isPrefetchNeeded(9_000_000, 0)); // an easy scene

        load(paced, 85, 1);
        assertFalse(paced.isPrefetchNeeded(30_000_000, 0)); // it's cached from here on
    }

    /**
     * A connection of 22 Mbit/s, of which the start got 14: one alone is measured next, and two at a time end there
     */
    @Test
    public void aSlowConnectionGoesOnWithOneAfterTheStart() {
        SabrVodPrefetcher.Speed slowConnection = new SabrVodPrefetcher.Speed();
        loadStart(slowConnection, 14, 0);
        loadStart(slowConnection, 11, 11);
        assertFalse(slowConnection.isPrefetchNeeded(30_000_000, 20_000_000));
        assertTrue(slowConnection.isDecidedSoon(30_000_000));

        load(slowConnection, 22, 1);

        assertFalse(slowConnection.isPrefetchNeeded(30_000_000, 20_000_000));
        assertFalse(slowConnection.isDecidedSoon(30_000_000)); // paused
    }

    /**
     * Opened where it was left, near the end of a segment of 20 MB: all of it would be loaded before the first picture
     */
    @Test
    public void aVideoOpenedWithinABigSegmentStartsWithTheSegment() throws Exception {
        SabrManifest manifest = manifest("opened");
        DefaultSabrChunkSource source = source(manifest, new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        long positionUs = 10 * SEGMENT_MS * 1_000L + 4_000_000;
        assertEquals(C.TIME_UNSET, source.takeEarlierStartUs());

        assertNull(nextChunk(source, positionUs, positionUs, Collections.emptyList()));
        assertNull(nextChunk(source, positionUs, positionUs, Collections.emptyList())); // the other track's load ended meanwhile
        long startUs = source.takeEarlierStartUs();

        assertEquals(10 * SEGMENT_MS * 1_000L, startUs);
        assertEquals(C.TIME_UNSET, source.takeEarlierStartUs());
        assertEquals(10 * SEGMENT_MS, playerTimeMs(nextChunk(source, startUs, startUs, Collections.emptyList())));
        // A sponsor's part is skipped, or the user seeks: there
        assertEquals(positionUs / 1_000, playerTimeMs(nextChunk(source, positionUs, positionUs, Collections.emptyList())));
        assertEquals(C.TIME_UNSET, source.takeEarlierStartUs());
    }

    /**
     * The index is in microseconds, the requests in ms: asked for before the segment, the server sends the one before too
     */
    @Test
    public void theEarlierStartIsNotBeforeTheSegment() throws Exception {
        DefaultSabrChunkSource source = source(manifest("rounded"), new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        source.representationHolders[0].extractorWrapper.seekMap(new ChunkIndex(
                new int[] {20 * MB, 20 * MB}, new long[] {0, 20 * MB}, new long[] {5_005_333, 5_005_333}, new long[] {0, 5_005_333}));

        assertNull(nextChunk(source, 9_000_000, 9_000_000, Collections.emptyList()));

        assertEquals(5_006_000, source.takeEarlierStartUs());
    }

    @Test
    public void aVideoStartsWhereItWasLeftWhenLittleIsLoadedBeforeIt() throws Exception {
        long positionUs = 10 * SEGMENT_MS * 1_000L + 4_000_000;
        MediaChunk inASmallSegment = nextChunk(source(manifest("small"), new RecordingFactory(new byte[] {1}), 12, 2 * MB),
                positionUs, positionUs, Collections.emptyList());
        assertEquals(positionUs / 1_000, playerTimeMs(inASmallSegment));

        positionUs = 10 * SEGMENT_MS * 1_000L + 1_000_000;
        MediaChunk nearASegmentsStart = nextChunk(source(manifest("near"), new RecordingFactory(new byte[] {1}), 12, 20 * MB),
                positionUs, positionUs, Collections.emptyList());
        assertEquals(positionUs / 1_000, playerTimeMs(nearASegmentsStart));
    }

    /**
     * The app loads a video that stalls again: it would never get past a segment it stalls in. Opened much later, or elsewhere, it's
     * opened as any other.
     */
    @Test
    public void aVideoLoadedAgainGoesOnWhereItWas() throws Exception {
        long positionUs = 10 * SEGMENT_MS * 1_000L + 4_000_000;
        nextChunk(source(manifest("again"), new RecordingFactory(new byte[] {1}), 12, 20 * MB), 0, positionUs - 4_000_000,
                Collections.emptyList());
        advance(20_000);

        DefaultSabrChunkSource again = source(manifest("again"), new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        assertEquals(positionUs / 1_000, playerTimeMs(nextChunk(again, positionUs, positionUs, Collections.emptyList())));

        DefaultSabrChunkSource elsewhere = source(manifest("again"), new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        assertNull(nextChunk(elsewhere, 5 * positionUs, 50 * SEGMENT_MS * 1_000L + 4_000_000, Collections.emptyList()));

        advance(180_000);
        DefaultSabrChunkSource later = source(manifest("again"), new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        assertNull(nextChunk(later, positionUs, positionUs, Collections.emptyList()));
    }

    /**
     * It plays while its first segment still loads, and a sponsor's part is skipped
     */
    @Test
    public void aSeekAfterTheFirstMediaCameIsntMoved() throws Exception {
        SabrManifest manifest = manifest("playing");
        DefaultSabrChunkSource source = source(manifest, new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        nextChunk(source, 0, 0, Collections.emptyList());
        receiveBeginning(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 1);
        long positionUs = 10 * SEGMENT_MS * 1_000L + 4_000_000;

        assertEquals(positionUs / 1_000, playerTimeMs(nextChunk(source, positionUs, positionUs, Collections.emptyList())));
    }

    /**
     * It must not wait forever
     */
    @Test
    public void aPlayerThatDoesntTakeTheEarlierStartGetsTheOneAskedFor() throws Exception {
        DefaultSabrChunkSource source = source(manifest("not taken"), new RecordingFactory(new byte[] {1}), 12, 20 * MB);
        long positionUs = 10 * SEGMENT_MS * 1_000L + 4_000_000;
        assertNull(nextChunk(source, positionUs, positionUs, Collections.emptyList()));
        advance(1_000);

        assertEquals(positionUs / 1_000, playerTimeMs(nextChunk(source, positionUs, positionUs, Collections.emptyList())));
        assertEquals(C.TIME_UNSET, source.takeEarlierStartUs());
    }

    @Test
    public void nothingIsAskedForAheadOfAFastResponse() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();

        thirdChunk(source(manifest, factory, 12), manifest, factory, 0);

        assertTrue(factory.sources.isEmpty());
    }

    /**
     * The user's setting for little memory, e.g. 5 s: the player wouldn't load the next response either
     */
    @Test
    public void nothingIsAskedForPastThePlayersBuffer() throws Exception {
        DefaultSabrChunkSource.setMaxBufferMs(5_000);
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();

        thirdChunk(source(manifest, factory, 3), manifest, factory, 3 * SEGMENT_MS * 1_000L);

        assertTrue(factory.sources.isEmpty());
    }

    @Test
    public void aSeekDropsWhatsAskedForAhead() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 3);
        thirdChunk(source, manifest, factory, 6_000_000);
        assertEquals(1, factory.sources.size()); // segments 7 and 8

        thirdChunk(source, manifest, factory, 6_000_000); // back to the start: 5 and 6 with the second chunk, as the speed is known by now

        assertEquals(3, factory.sources.size());
        assertEquals(4 * SEGMENT_MS, playerTimeMs(factory, 1));
        assertEquals(6 * SEGMENT_MS, playerTimeMs(factory, 2)); // again
    }

    @Test
    public void theEndOfThePlaybackDropsWhatsAskedForAhead() throws Exception {
        RecordingFactory factory = new RecordingFactory(new byte[] {1, 2, 3});
        SabrManifest manifest = manifest();
        DefaultSabrChunkSource source = source(manifest, factory, 3);
        MediaChunk third = thirdChunk(source, manifest, factory, 6_000_000);
        receive(manifest.getSabrStream(C.TRACK_TYPE_VIDEO), 5, 6);
        load(loadingDataSource(third));

        source.release();

        MediaChunk next = nextChunk(source, 0, 6 * SEGMENT_MS * 1_000L, Collections.singletonList(third));
        assertFalse(loadingDataSource(next) instanceof SabrVodPrefetcher.PrefetchedDataSource);
    }

    /**
     * Loads two responses after a start, two segments each: the speed is known then
     */
    private static MediaChunk thirdChunk(DefaultSabrChunkSource source, SabrManifest manifest, RecordingFactory factory,
                                         long playbackPositionUs) throws Exception {
        SabrStream stream = manifest.getSabrStream(C.TRACK_TYPE_VIDEO);
        MediaChunk first = nextChunk(source, playbackPositionUs, 0, Collections.emptyList());
        load(loadingDataSource(first)); // before its header: the start asks for nothing ahead, however slow it is
        receive(stream, 1, 2);
        MediaChunk second = nextChunk(source, playbackPositionUs, 2 * SEGMENT_MS * 1_000L, Collections.singletonList(first));
        factory.awaitClosed(); // what's asked for ahead by now would else load at the same time, or not
        receive(stream, 3, 4);
        load(loadingDataSource(second));

        return nextChunk(source, playbackPositionUs, 4 * SEGMENT_MS * 1_000L, Arrays.asList(first, second));
    }

    /**
     * Responses that load at the same time, for 4 s
     *
     * @param mbits each one's speed
     */
    private static void load(SabrVodPrefetcher.Speed speed, int mbits, int count) {
        for (int i = 0; i < count; i++) {
            speed.onStart();
        }
        for (int ms = 0; ms < 4_000; ms += 100) {
            advance(100);
            for (int i = 0; i < count; i++) {
                speed.onRead(mbits * 100_000 / 8);
            }
        }
        for (int i = 0; i < count; i++) {
            speed.onEnd();
        }
    }

    /**
     * The first response after a start loads for 4 s, alone or with the next one
     *
     * @param nextMbits the next one's speed, 0 for none
     */
    private static void loadStart(SabrVodPrefetcher.Speed speed, int mbits, int nextMbits) {
        Object source = new Object();
        speed.onStartBegan(source);
        speed.onStart();
        if (nextMbits > 0) {
            speed.onStart();
        }
        for (int ms = 0; ms < 4_000; ms += 100) {
            advance(100);
            speed.onRead((mbits + nextMbits) * 100_000 / 8);
        }
        speed.onEnd();
        speed.onStartEnded(source);
        if (nextMbits > 0) {
            speed.onEnd();
        }
    }

    /**
     * Two responses load at the same time
     *
     * @param mbits each one's speed
     * @return what's told at the end, while both still load
     */
    private static boolean isShared(SabrVodPrefetcher.Speed speed, int mbits, int durationMs) {
        speed.onStart();
        speed.onStart();
        for (int ms = 0; ms < durationMs; ms += 100) {
            advance(100);
            speed.onRead(2 * mbits * 100_000 / 8);
        }
        boolean isShared = speed.isShared();
        speed.onEnd();
        speed.onEnd();
        return isShared;
    }

    private static void load(DataSource dataSource) {
        try {
            dataSource.open(spec());
            byte[] buffer = new byte[MB / 2];
            while (dataSource.read(buffer, 0, buffer.length) != C.RESULT_END_OF_INPUT) {
                // its media
            }
            dataSource.close();
        } catch (IOException e) {
            throw new AssertionError(e);
        }
    }

    private static DefaultAllocator allocator() {
        return new DefaultAllocator(true, 65_536);
    }

    private static void awaitWaiting(Thread thread) throws Exception {
        for (int i = 0; i < 500 && thread.getState() != Thread.State.TIMED_WAITING; i++) {
            Thread.sleep(10);
        }
        assertEquals(Thread.State.TIMED_WAITING, thread.getState());
    }

    private static void advance(long ms) {
        SystemClock.setCurrentTimeMillis(SystemClock.elapsedRealtime() + ms);
    }

    private static ChunkIndex index(int segments, int segmentMs, int bytes) {
        int[] sizes = new int[segments];
        long[] offsets = new long[segments];
        long[] durationsUs = new long[segments];
        long[] timesUs = new long[segments];
        for (int i = 0; i < segments; i++) {
            sizes[i] = bytes;
            offsets[i] = (long) i * bytes;
            durationsUs[i] = segmentMs * 1_000L;
            timesUs[i] = i * segmentMs * 1_000L;
        }
        return new ChunkIndex(sizes, offsets, durationsUs, timesUs);
    }

    private static long playerTimeMs(RecordingFactory factory, int i) throws Exception {
        RecordingDataSource source = factory.sources.get(i);
        for (int k = 0; k < 200 && source.dataSpec == null; k++) { // opened on the prefetch's thread
            Thread.sleep(10);
        }
        return VideoPlaybackAbrRequest.parseFrom(source.dataSpec.httpBody).getClientAbrState().getPlayerTimeMs();
    }

    private static long playerTimeMs(Chunk chunk) throws Exception {
        return VideoPlaybackAbrRequest.parseFrom(chunk.dataSpec.httpBody).getClientAbrState().getPlayerTimeMs();
    }

    /**
     * What the chunk loads from
     */
    private static DataSource loadingDataSource(Chunk chunk) throws Exception {
        Field field = Chunk.class.getDeclaredField("dataSource");
        field.setAccessible(true);
        Object dataSource = field.get(chunk);
        // Within the chunk's StatsDataSource
        Field upstream = dataSource.getClass().getDeclaredField("dataSource");
        upstream.setAccessible(true);
        return (DataSource) upstream.get(dataSource);
    }

    private static MediaChunk nextChunk(DefaultSabrChunkSource source, long playbackPositionUs, long loadPositionUs,
                                        List<MediaChunk> queue) {
        ChunkHolder out = new ChunkHolder();
        source.getNextChunk(playbackPositionUs, loadPositionUs, queue, out);
        return (MediaChunk) out.chunk;
    }

    /**
     * The stream receives a response with these segments
     *
     * @return the last one the player read
     */
    private static int receive(SabrStream sabrStream, int... sequences) throws Exception {
        receive(sabrStream, true, sequences);

        return sabrStream.getInitializedFormat(ITAG).getSequenceNumber();
    }

    /**
     * The segment's header came, and some of its media
     */
    private static void receiveBeginning(SabrStream sabrStream, int sequence) throws Exception {
        receive(sabrStream, false, sequence);
    }

    private static void receive(SabrStream sabrStream, boolean isWhole, int... sequences) throws Exception {
        FormatId formatId = FormatId.newBuilder().setItag(ITAG).build();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        part(out, UMPPartId.NEXT_REQUEST_POLICY, NextRequestPolicy.newBuilder().setBackoffTimeMs(0).build().toByteArray());
        part(out, UMPPartId.FORMAT_INITIALIZATION_METADATA, FormatInitializationMetadata.newBuilder()
                .setFormatId(formatId).setMimeType("video/webm; codecs=\"vp9\"").build().toByteArray());
        for (int i = 0; i < sequences.length; i++) {
            part(out, UMPPartId.MEDIA_HEADER, MediaHeader.newBuilder().setHeaderId(i).setItag(ITAG).setFormatId(formatId)
                    .setSequenceNumber(sequences[i]).setStartMs((sequences[i] - 1) * SEGMENT_MS).setDurationMs(SEGMENT_MS)
                    .build().toByteArray());
            part(out, UMPPartId.MEDIA, new byte[] {(byte) i, 7, 7});
            if (isWhole) {
                part(out, UMPPartId.MEDIA_END, new byte[] {(byte) i});
            }
        }

        SabrExtractorInput input = new SabrExtractorInput(sabrStream);
        input.init(new FakeExtractorInput.Builder().setData(out.toByteArray()).build());
        byte[] buffer = new byte[16];
        while (input.read(buffer, 0, buffer.length) != C.RESULT_END_OF_INPUT) {
            // the segments' media
        }
    }

    private static void part(ByteArrayOutputStream out, int partId, byte[] payload) throws Exception {
        out.write(partId);
        out.write(payload.length);
        out.write(payload);
    }

    private static SabrManifest manifest() {
        return manifest("test");
    }

    private static SabrManifest manifest(String videoId) {
        Format video = Format.createVideoContainerFormat(String.valueOf(ITAG), null, MimeTypes.VIDEO_WEBM, MimeTypes.VIDEO_VP9, null,
                null, 4_000_000, 3_840, 2_160, 60, null, 0, 0, C.TIME_UNSET);
        Representation representation = Representation.newInstance(video, SABR_URL,
                new SegmentTemplate(null, 1, 0, 0, C.INDEX_UNSET, 5_000_000L, null, null, null));
        Period period = new Period("test", 0,
                Collections.singletonList(new AdaptationSet(0, C.TRACK_TYPE_VIDEO, Collections.singletonList(representation))));
        return new SabrManifest(
                C.TIME_UNSET, 100L * SEGMENT_MS, 1_500, false,
                C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET, C.TIME_UNSET,
                Collections.singletonList(period), SABR_URL, "", null, videoId,
                ClientInfo.getDefaultInstance(), null, -1);
    }

    /**
     * @param mbits how fast the player's own requests are answered: two segments each
     */
    private static DefaultSabrChunkSource source(SabrManifest manifest, RecordingFactory factory, int mbits) {
        return source(manifest, factory, mbits, SEGMENT_BYTES);
    }

    private static DefaultSabrChunkSource source(SabrManifest manifest, RecordingFactory factory, int mbits, int segmentBytes) {
        AdaptationSet adaptationSet = manifest.getPeriod(0).adaptationSets.get(0);
        DefaultSabrChunkSource source = new DefaultSabrChunkSource(
                new LoaderErrorThrower.Dummy(), manifest, 0, new int[] {0},
                new FixedTrackSelection(new TrackGroup(adaptationSet.representations.get(0).format), 0), C.TRACK_TYPE_VIDEO,
                new PacedDataSource(2 * SEGMENT_BYTES, mbits), 0, 1, false, Collections.emptyList(), null);
        source.enableVodPrefetch(factory, null);
        source.representationHolders[0].extractorWrapper.seekMap(index(100, SEGMENT_MS, segmentBytes)); // the init segment came
        return source;
    }

    private static DataSpec spec() {
        return new DataSpec(Uri.parse(SABR_URL));
    }

    /**
     * Its sources answer with the response, or fail for none
     */
    private static final class RecordingFactory implements DataSource.Factory {
        @Nullable private final byte[] response;
        final List<RecordingDataSource> sources = Collections.synchronizedList(new ArrayList<>());

        RecordingFactory(@Nullable byte[] response) {
            this.response = response;
        }

        @Override
        public DataSource createDataSource() {
            RecordingDataSource source = new RecordingDataSource(response);
            sources.add(source);
            return source;
        }

        void awaitClosed() throws Exception {
            for (RecordingDataSource source : new ArrayList<>(sources)) {
                for (int i = 0; i < 500 && !source.isClosed; i++) {
                    Thread.sleep(10);
                }
                assertTrue(source.isClosed);
            }
        }
    }

    private static class RecordingDataSource implements DataSource {
        @Nullable private final byte[] response;
        volatile int opened;
        volatile boolean isClosed;
        @Nullable volatile DataSpec dataSpec;
        volatile int position;

        RecordingDataSource(@Nullable byte[] response) {
            this.response = response;
        }

        @Override
        public void addTransferListener(TransferListener transferListener) {
        }

        @Override
        public long open(DataSpec dataSpec) throws IOException {
            this.dataSpec = dataSpec;
            opened++;
            if (response == null) {
                throw new IOException("test");
            }
            position = 0;
            return response.length;
        }

        @Override
        public int read(byte[] buffer, int offset, int readLength) {
            if (response == null || position >= response.length) {
                return C.RESULT_END_OF_INPUT;
            }
            int length = Math.min(readLength, response.length - position);
            System.arraycopy(response, position, buffer, offset, length);
            position += length;
            return length;
        }

        @Nullable
        @Override
        public Uri getUri() {
            DataSpec dataSpec = this.dataSpec;
            return dataSpec != null ? dataSpec.uri : null;
        }

        @Override
        public void close() {
            isClosed = true;
        }
    }

    /**
     * Its response takes its time
     */
    private static final class PacedDataSource extends RecordingDataSource {
        private final int mbits;

        PacedDataSource(int bytes, int mbits) {
            super(new byte[bytes]);
            this.mbits = mbits;
        }

        @Override
        public int read(byte[] buffer, int offset, int readLength) {
            int read = super.read(buffer, offset, readLength);
            if (read > 0) {
                advance(read * 8L / (mbits * 1_000L));
            }
            return read;
        }
    }
}
